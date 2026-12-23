package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.model.DocumentUpsertResponse
import org.llm4s.ragbox.registry.DocumentEntry
import org.llm4s.ragbox.service.{InvalidRequestError, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Using

/**
 * An update that is stored but cannot be indexed is accepted, and a retry always ends with the
 * stores and the registry agreeing (issues #76, #182). [[IndexLaterSpec]] has what happens without a retry.
 */
class SafeUpsertSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val oldText = "Photovoltaic solar panels convert sunlight into electricity for rooftops."
  private val newText = "Offshore wind turbines harvest strong coastal breezes."
  private val longText = (1 to 400).map(i => s"Sentence number $i describes hydroelectric dam $i in detail.").mkString(" ")

  private final case class Fixture(service: RAGService, embeddings: FakeEmbeddings, db: DatabaseConfig) {

    def write(text: String): DocumentUpsertResponse =
      service.upsertWithPermissions(RAGService.DefaultCollection, "doc", text, Map("filename" -> "doc.txt")).unsafeRunSync()

    def upsert(text: String): String = {
      val response = write(text)
      response.indexed shouldBe true
      response.action
    }

    /** Write `text`, which is stored but cannot be indexed. */
    def onlyStored(text: String): Unit = {
      val response = write(text)
      (response.indexed, response.chunks) shouldBe (false, 0)
      response.message should include("not searchable yet")
      registeredAs(text)
      entry.flatMap(_.waitingSince) should not be empty
      ()
    }

    def registeredAs(text: String): Unit = {
      entry.map(_.contentHash) shouldBe Some(org.llm4s.ragbox.service.DocumentIngestion.contentHash(text))
      ()
    }

    def failingToEmbed[A](f: => A): A = {
      embeddings.failing = true
      try f
      finally embeddings.failing = false
    }

    /** What a search returns, over every collection by default. */
    def found(query: String, pattern: String = "*"): Seq[String] =
      service.searchWithPermissions(query, UserAuthorization.Anonymous, pattern, Some(50)).unsafeRunSync().results.map(_.content).distinct

    def entry: Option[DocumentEntry] = service.getDocumentEntries(Seq("doc")).unsafeRunSync().headOption

    def chunks: Seq[String] = service.getDocumentChunks("doc").unsafeRunSync().toSeq.flatMap(_.chunks.map(_.content))

    def vectorRows: Seq[String] = strings(s"SELECT content FROM ${db.tableName} WHERE metadata->>'docId' = 'doc'")

    def strings(sql: String): Seq[String] =
      connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
        val rs = stmt.executeQuery(sql)
        Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toVector
      })).unsafeRunSync()

    def execute(sql: String): Unit =
      connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql)))).void.unsafeRunSync()

    /** Search, vectors, chunk store and registry all hold exactly `text`. */
    def holdsOnly(text: String): Unit = {
      found(text) shouldBe Seq(text)
      vectorRows shouldBe Seq(text)
      chunks shouldBe Seq(text)
      registeredAs(text)
      entry.map(e => (e.waitingSince, e.indexingError)) shouldBe Some((None, None))
      ()
    }
  }

  private def createCollection(service: RAGService, path: String): Unit =
    service.collections.create(CollectionConfig(CollectionPath.unsafe(path))).fold(e => fail(e.message), _ => ())


  private def withFixture(db: DatabaseConfig)(test: Fixture => Any): Unit = {
    val embeddings = FakeEmbeddings()
    ragService(db, embeddings).use(s => IO(test(Fixture(s, embeddings, db)))).void.unsafeRunSync()
  }

  "An upsert" should "store the new version when embedding fails, and find the old one until it is indexed" in withContainers { pg =>
    withFixture(freshDatabase(pg)) { f =>
      f.upsert(oldText) shouldBe "created"

      f.failingToEmbed(f.onlyStored(newText))
      f.found(oldText) shouldBe Seq(oldText)
      f.failingToEmbed(f.onlyStored(newText))

      f.upsert(newText) shouldBe "unchanged"
      f.holdsOnly(newText)
    }
  }

  it should "go back to the old version after a failed embedding" in withContainers { pg =>
    withFixture(freshDatabase(pg)) { f =>
      f.upsert(oldText)
      f.failingToEmbed(f.onlyStored(newText))

      f.upsert(oldText) shouldBe "updated"
      f.holdsOnly(oldText)
    }
  }

  it should "repair a document whose update stopped after its vectors were written" in withContainers { pg =>
    for ((retry, action) <- Seq(oldText -> "updated", newText -> "unchanged")) withFixture(freshDatabase(pg)) { f =>
      f.upsert(oldText)

      // The vectors are written, then the chunk store fails
      f.execute("ALTER TABLE chunk_registry RENAME TO chunk_registry_gone")
      f.onlyStored(newText)
      f.execute("ALTER TABLE chunk_registry_gone RENAME TO chunk_registry")
      f.vectorRows shouldBe Seq(newText)

      f.upsert(retry) shouldBe action
      f.holdsOnly(retry)
    }
  }

  it should "find the old version, and accept it again, when writing the vectors fails" in withContainers { pg =>
    withFixture(freshDatabase(pg)) { f =>
      f.upsert(oldText)

      f.execute(s"ALTER TABLE ${f.db.tableName} ADD CONSTRAINT no_wind CHECK (content NOT LIKE '%wind%')")
      f.onlyStored(newText)
      f.execute(s"ALTER TABLE ${f.db.tableName} DROP CONSTRAINT no_wind")

      f.found(oldText) shouldBe Seq(oldText)
      f.chunks shouldBe Seq(oldText)
      f.upsert(oldText) shouldBe "updated"
      f.holdsOnly(oldText)
    }
  }

  for ((name, delete) <- Seq[(String, RAGService => IO[Unit])]("a delete" -> (_.deleteDocument("doc")), "deleting every document" -> (_.clearAll)))
    it should s"index the same text again after $name left its vectors" in withContainers { pg =>
      withFixture(freshDatabase(pg)) { f =>
        f.upsert(oldText)

        f.execute("ALTER TABLE chunk_registry RENAME TO chunk_registry_gone")
        delete(f.service).unsafeRunSync()
        f.execute("ALTER TABLE chunk_registry_gone RENAME TO chunk_registry")
        f.vectorRows shouldBe Seq(oldText)
        (f.entry, f.found(oldText), f.chunks) shouldBe (None, Nil, Nil)

        f.upsert(oldText) shouldBe "created"
        f.holdsOnly(oldText)
        delete(f.service).unsafeRunSync()
        (f.entry, f.vectorRows) shouldBe (None, Nil)
      }
    }

  it should "leave no chunks of a longer old version" in withContainers { pg =>
    withFixture(freshDatabase(pg)) { f =>
      f.upsert(longText)
      f.vectorRows.size should be > 2
      f.found("hydroelectric dam") should not be empty

      f.upsert(newText) shouldBe "updated"
      f.holdsOnly(newText)
      f.found("hydroelectric dam") shouldBe Seq(newText)
    }
  }

  "A move to another collection" should "take effect also when indexing fails, and leave one copy when it succeeds" in withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    ragService(db, embeddings).use { service =>
      IO {
        val f = Fixture(service, embeddings, db)
        createCollection(service, "old")
        createCollection(service, "new")
        def moveTo(collection: String) = service.upsertWithPermissions(collection, "doc", oldText).unsafeRunSync().action
        moveTo("old") shouldBe "created"
        val before = f.entry
        an[InvalidRequestError] should be thrownBy moveTo("missing")
        f.entry shouldBe before
        f.found(oldText, "old") shouldBe Seq(oldText)

        f.failingToEmbed(moveTo("new")) shouldBe "updated"
        f.found(oldText) shouldBe empty
        (f.vectorRows, f.chunks, f.entry.map(_.chunkCount)) shouldBe (Nil, Nil, Some(0))

        moveTo("new") shouldBe "unchanged"
        f.found(oldText, "old") shouldBe empty
        f.found(oldText, "new") shouldBe Seq(oldText)
        f.holdsOnly(oldText)
        f.entry.flatMap(_.collection) shouldBe Some("new")

        // An ingest that is not an upsert replaces the document as well
        service.ingestWithPermissions("old", "doc", newText).unsafeRunSync()
        f.found(newText, "new") shouldBe empty
        f.holdsOnly(newText)
      }
    }.unsafeRunSync()
  }

  "A refused write" should "change nothing, and register no document" in withContainers { pg =>
    withFixture(freshDatabase(pg)) { f =>
      f.upsert(oldText)
      val before = f.entry
      createCollection(f.service, "parent")
      createCollection(f.service, "parent/child")
      for (id <- Seq("doc", "new-doc"); collection <- Seq("missing", "parent", "bad path!"))
        an[InvalidRequestError] should be thrownBy f.service.upsertWithPermissions(collection, id, newText).unsafeRunSync()
      f.entry shouldBe before
      f.service.getDocumentRegistry.listEntries().unsafeRunSync().map(_.documentId) shouldBe Seq("doc")
      f.holdsOnly(oldText)
    }
  }
}
