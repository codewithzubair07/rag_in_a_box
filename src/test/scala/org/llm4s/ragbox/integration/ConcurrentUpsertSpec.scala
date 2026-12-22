package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.db.AdvisoryLock
import org.llm4s.ragbox.ingestion.IngestionLock
import org.llm4s.ragbox.service.{DocumentIngestion, DocumentLock, RAGService}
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

  "Simultaneous upserts of one document" should "leave the vectors, chunks and registry agreeing, whoever wins" in withContainers { pg =>
    val db = freshDatabase(pg)
    permissionService(db, FakeEmbeddings()).use { service =>
      IO {
        Collections.foreach(createCollection(service, _))
        def user(name: String): PrincipalId =
          service.principals.get.getOrCreate(ExternalPrincipal.User(name)).fold(e => fail(e.message), identity)
        val readers = Seq(Set(user("alice")), Set(user("bob")), Set(user("alice"), user("bob")), Set.empty[PrincipalId])
        val requests = for {
          (collection, i) <- Collections.zipWithIndex
          (readableBy, j) <- readers.zipWithIndex
        } yield (collection, readableBy, s"Version ${i * readers.size + j} describes topic${i * readers.size + j} only.")

        // The race is a matter of timing, so repeat it on a new document each round
        for (round <- 1 to 5) {
          val id = s"doc-$round"
          val results = requests.toList.parTraverse { case (collection, readableBy, text) =>
            service.upsertWithPermissions(collection, id, text, Map("title" -> text), readableBy).attempt
          }.unsafeRunSync()
          results.collect { case Left(e) => e } shouldBe empty

          val entry = service.getDocumentEntries(Seq(id)).unsafeRunSync().headOption.getOrElse(fail(s"$id is not registered"))
          val rows = vectorRows(db, id)
          rows.size shouldBe 1
          val (path, readable, content) = rows.head
          entry.collection.getOrElse(RAGService.DefaultCollection) shouldBe path
          entry.readableBy shouldBe readable
          entry.contentHash shouldBe DocumentIngestion.contentHash(content)
          service.getDocumentChunks(id).unsafeRunSync().toSeq.flatMap(_.chunks.map(_.content)) shouldBe Seq(content)
        }
      }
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
