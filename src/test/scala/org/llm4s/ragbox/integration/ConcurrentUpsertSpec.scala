package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.db.AdvisoryLock
import org.llm4s.ragbox.ingestion.IngestionLock
import org.llm4s.ragbox.service.{DocumentCheck, DocumentIngestion, DocumentLock, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._
import scala.util.Using

/**
 * Writes of one document never interleave (issue #119): after simultaneous upserts with different
 * collections and readers, the vectors, the chunk store and the registry describe the same version.
 */
class ConcurrentUpsertSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val Collections = Seq("one", "two", "three")

  private def createCollection(service: RAGService, path: String): Unit =
    service.collections.get.create(CollectionConfig(CollectionPath.unsafe(path))).fold(e => fail(e.message), _ => ())

  /** What the vector table holds for a document: each row's collection, readers and content. */
  private def vectorRows(db: DatabaseConfig, documentId: String): Seq[(String, Set[Int], String)] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      val rs = stmt.executeQuery(
        s"""SELECT c.path, array_to_string(e.readable_by, ','), e.content
           |FROM ${db.tableName} e JOIN llm4s_collections c ON c.id = e.collection_id
           |WHERE e.metadata->>'docId' = '$documentId'""".stripMargin
      )
      Iterator.continually(rs).takeWhile(_.next()).map { r =>
        val readers = Option(r.getString(2)).filter(_.nonEmpty).toSet.flatMap((s: String) => s.split(',').map(_.toInt).toSet)
        (r.getString(1), readers, r.getString(3))
      }.toVector
    })).unsafeRunSync()

  private def execute(db: DatabaseConfig, statements: String*): IO[Unit] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      statements.foreach(sql => stmt.execute(sql))
    }))

  "Simultaneous upserts of one document" should "leave the vectors, chunks and registry agreeing" in withContainers { pg =>
    val db = freshDatabase(pg)
    permissionService(db, FakeEmbeddings()).use { service =>
      IO {
        Collections.foreach(createCollection(service, _))
        def user(name: String): PrincipalId =
          service.principals.get.getOrCreate(ExternalPrincipal.User(name)).fold(e => fail(e.message), identity)
        def write(id: String, collection: String, text: String, reader: PrincipalId) =
          service.upsertWithPermissions(collection, id, text, Map("title" -> text), Set(reader))
        val (alice, bob) = (user("alice"), user("bob"))
        val slow = "The slow writer describes apples only."
        val fast = "The fast writer describes pears only."

        write("warm-up", "one", "Warm up.", alice).unsafeRunSync()
        // Delay the slow writer's final entry: without the lock the other write happens inside the delay
        execute(
          db,
          "CREATE FUNCTION delay_entry() RETURNS trigger AS 'BEGIN PERFORM pg_sleep(0.4); RETURN NEW; END' LANGUAGE plpgsql",
          s"CREATE TRIGGER delay_entry BEFORE INSERT ON document_registry FOR EACH ROW " +
            s"WHEN (NEW.content_hash = '${DocumentIngestion.contentHash(slow)}') EXECUTE FUNCTION delay_entry()"
        ).unsafeRunSync()
        (for {
          first <- write("doc", "one", slow, alice).start
          _ <- IO.sleep(200.millis)
          _ <- write("doc", "two", fast, bob)
          _ <- first.joinWithNever
        } yield ()).unsafeRunSync()

        val entry = service.getDocumentEntries(Seq("doc")).unsafeRunSync().headOption.getOrElse(fail("doc is not registered"))
        val rows = vectorRows(db, "doc")
        rows.size shouldBe 1
        val (path, readable, content) = rows.head
        entry.collection.getOrElse(RAGService.DefaultCollection) shouldBe path
        entry.readableBy shouldBe readable
        entry.contentHash shouldBe DocumentIngestion.contentHash(content)
        service.getDocumentChunks("doc").unsafeRunSync().toSeq.flatMap(_.chunks.map(_.content)) shouldBe Seq(content)
      }
    }.unsafeRunSync()
  }

  "A write that waited for the lock" should "check the document as it is by then" in withContainers { pg =>
    val db = freshDatabase(pg)
    permissionService(db, FakeEmbeddings()).use { service =>
      val otherServer = IngestionLock.dedicatedConnections(db)
      val text = "Solar panels convert sunlight."

      /** Start `write` while another server holds the document, which then changes its owner. */
      def afterOwnerChanges[A](write: IO[A]): IO[Either[Throwable, A]] =
        AdvisoryLock.waitFor(otherServer, DocumentLock.key("doc"), 10.millis).use { _ =>
          write.attempt.start.flatTap(_ =>
            IO.sleep(1.second) *> execute(db, "UPDATE document_registry SET source_id = 'second' WHERE document_id = 'doc'"))
        }.flatMap(_.joinWithNever)

      def upsert(check: DocumentCheck = DocumentCheck.none) =
        service.upsertWithPermissions(
          RAGService.DefaultCollection, "doc", text, sourceId = Some("first"), check = check
        )

      for {
        _ <- upsert()
        pruned <- afterOwnerChanges(service.pruneDocuments(Set.empty[String]))
        _ <- IO(pruned shouldBe Right(0))
        _ <- execute(db, "UPDATE document_registry SET source_id = 'first' WHERE document_id = 'doc'")
        deleted <- afterOwnerChanges(service.deleteDocument("doc", DocumentCheck.ownedBy("first")))
        _ <- IO(deleted.isLeft shouldBe true)
        _ <- execute(db, "UPDATE document_registry SET source_id = 'first' WHERE document_id = 'doc'")
        written <- afterOwnerChanges(upsert(DocumentCheck.ownedBy("first")))
        _ <- IO(written.isLeft shouldBe true)
        entries <- service.getDocumentEntries(Seq("doc"))
        _ <- IO(entries.map(_.sourceId) shouldBe Seq(Some("second")))
      } yield ()
    }.unsafeRunSync()
  }

  "A write of a document another server is writing" should "wait for it, while other documents are written" in withContainers { pg =>
    val db = freshDatabase(pg)
    permissionService(db, FakeEmbeddings()).use { service =>
      // Another server holding the document's lock: a session of its own on the same database
      val otherServer = IngestionLock.dedicatedConnections(db)
      def held(documentId: String) = AdvisoryLock.waitFor(otherServer, DocumentLock.key(documentId), 10.millis)

      /** `write` does not finish while the lock is held elsewhere, and does once it is released. */
      def waitsForLock[A](documentId: String)(write: IO[A]): IO[A] =
        for {
          fiber <- held(documentId).use { _ =>
            for {
              fiber <- write.start
              finished <- fiber.join.as(true).timeoutTo(1.second, IO.pure(false))
              _ <- IO(finished shouldBe false)
            } yield fiber
          }
          result <- fiber.joinWithNever
        } yield result

      for {
        created <- waitsForLock("doc")(service.upsertWithPermissions(RAGService.DefaultCollection, "doc", "Solar panels convert sunlight."))
        _ <- IO(created.action shouldBe "created")
        unchanged <- waitsForLock("doc")(service.upsertWithPermissions(RAGService.DefaultCollection, "doc", "Solar panels convert sunlight."))
        _ <- IO(unchanged.action shouldBe "unchanged")
        _ <- waitsForLock("doc")(service.deleteDocument("doc"))
        entries <- service.getDocumentEntries(Seq("doc"))
        _ <- IO(entries shouldBe empty)
        // A write of another document does not wait for it
        other <- held("doc").use(_ =>
          service.upsertWithPermissions(RAGService.DefaultCollection, "other-doc", "Wind turbines harvest breezes.").timeout(10.seconds)
        )
        _ <- IO(other.action shouldBe "created")
      } yield ()
    }.unsafeRunSync()
  }
}
