package org.llm4s.ragbox.integration

import cats.effect.{IO, Ref, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.db.AdvisoryLock
import org.llm4s.ragbox.ingestion.IngestionLock
import org.llm4s.ragbox.registry.CollectionScope
import org.llm4s.ragbox.service.{DocumentCheck, DocumentIngestion, DocumentLock, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.ResultSet
import scala.concurrent.duration._
import scala.util.Using

/**
 * Writes of one document never interleave (issue #119): after simultaneous upserts with different
 * collections and readers, the vectors, the chunk store and the registry describe the same version.
 */
class ConcurrentUpsertSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val Collections = Seq("one", "two", "three")

  private def createCollection(service: RAGService, path: String): Unit =
    service.collections.create(CollectionConfig(CollectionPath.unsafe(path))).fold(e => fail(e.message), _ => ())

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

  private def query[A](db: DatabaseConfig, sql: String)(read: ResultSet => A): IO[Vector[A]] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      val rs = stmt.executeQuery(sql)
      Iterator.continually(rs).takeWhile(_.next()).map(read).toVector
    }))

  /** The ids of the documents that the vectors, the chunk store and the registry hold. */
  private def storedIds(db: DatabaseConfig): IO[List[Set[String]]] =
    List(
      s"SELECT metadata->>'docId' FROM ${db.tableName}",
      "SELECT document_id FROM chunk_registry",
      "SELECT document_id FROM document_registry"
    ).traverse(query(db, _)(_.getString(1)).map(_.toSet))

  /** Wait until some session of `db` is as `condition` on `pg_stat_activity` says. */
  private def awaitSession(db: DatabaseConfig, condition: String): IO[Unit] =
    query(db, s"SELECT 1 FROM pg_stat_activity WHERE datname = current_database() AND $condition")(_ => ())
      .flatMap(found => IO.sleep(20.millis).whenA(found.isEmpty).as(found.nonEmpty))
      .iterateUntil(identity).void.timeout(30.seconds)

  /** Delay the record that `content` is indexed, the last thing a write of it does. */
  private def delayEntry(db: DatabaseConfig, content: String, seconds: Double): IO[Unit] =
    execute(
      db,
      s"CREATE FUNCTION delay_entry() RETURNS trigger AS 'BEGIN PERFORM pg_sleep($seconds); RETURN NEW; END' LANGUAGE plpgsql",
      s"CREATE TRIGGER delay_entry BEFORE UPDATE OF chunk_count ON document_registry FOR EACH ROW " +
        s"WHEN (NEW.content_hash = '${DocumentIngestion.contentHash(content)}') EXECUTE FUNCTION delay_entry()"
    )

  "Simultaneous upserts of one document" should "leave the vectors, chunks and registry agreeing" in withContainers { pg =>
    val db = freshDatabase(pg)
    ragService(db, FakeEmbeddings()).use { service =>
      IO {
        Collections.foreach(createCollection(service, _))
        def user(name: String): PrincipalId =
          service.principals.getOrCreate(ExternalPrincipal.User(name)).fold(e => fail(e.message), identity)
        def write(id: String, collection: String, text: String, reader: PrincipalId) =
          service.upsertWithPermissions(collection, id, text, Map("title" -> text), Set(reader))
        val (alice, bob) = (user("alice"), user("bob"))
        val slow = "The slow writer describes apples only."
        val fast = "The fast writer describes pears only."

        write("warm-up", "one", "Warm up.", alice).unsafeRunSync()
        // Delay the slow writer's last step: without the lock the other write happens inside the delay
        delayEntry(db, slow, 0.4).unsafeRunSync()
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
        query(db, "SELECT full_text FROM document_registry WHERE document_id = 'doc' AND text_hash = content_hash")(_.getString(1))
          .unsafeRunSync() shouldBe Seq(content)
      }
    }.unsafeRunSync()
  }

  "A write that waited for the lock" should "check the document as it is by then" in withContainers { pg =>
    val db = freshDatabase(pg)
    ragService(db, FakeEmbeddings()).use { service =>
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
        pruned <- afterOwnerChanges(service.findOrphanedDocuments(Set.empty, CollectionScope.All, None).flatMap(service.pruneDocuments))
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
    ragService(db, FakeEmbeddings()).use { service =>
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

  "Deleting every document" should "wait for a write in progress and leave nothing of it" in withContainers { pg =>
    val db = freshDatabase(pg)
    val text = "Solar panels convert sunlight."
    ragService(db).use { service =>
      for {
        _ <- service.upsertWithPermissions(RAGService.DefaultCollection, "old", "Wind turbines harvest breezes.")
        _ <- delayEntry(db, text, 1)
        write <- service.upsertWithPermissions(RAGService.DefaultCollection, "new", text).start
        // Everything of the document is written but that it is indexed
        _ <- awaitSession(db, "wait_event = 'PgSleep'")
        _ <- service.clearAll
        _ <- write.joinWithNever
        stored <- storedIds(db)
        _ <- IO(stored shouldBe List(Set.empty, Set.empty, Set.empty))
        again <- service.upsertWithPermissions(RAGService.DefaultCollection, "new", text)
        _ <- IO(again.action shouldBe "created")
        stored <- storedIds(db)
        _ <- IO(stored shouldBe List(Set("new"), Set("new"), Set("new")))
      } yield ()
    }.unsafeRunSync()
  }

  /** Document locks of a server of its own over `db`. */
  private def lockOf(db: DatabaseConfig, poolSize: Int): Resource[IO, DocumentLock] =
    Resource.make(DocumentLock.forDatabase(db.copy(poolSize = poolSize)))(_.close())

  "Locking all documents" should "get its turn between constant writes on several servers, which then carry on" in withContainers { pg =>
    val db = freshDatabase(pg)
    (lockOf(db, 1), lockOf(db, 4)).tupled.use { case (one, two) =>
      for {
        writing <- Ref[IO].of(0)
        clearing <- Ref[IO].of(0)
        written <- Ref[IO].of(0)
        // Each write overlaps the next, so there is no moment without one
        write = (lock: DocumentLock, id: String) => lock.withLock(id)(
          clearing.get.flatMap(n => IO(n shouldBe 0)) *>
            writing.update(_ + 1) *> IO.sleep(300.millis) *> writing.update(_ - 1) *> written.update(_ + 1))
        clear = (lock: DocumentLock) => lock.withAllLocked(
          clearing.updateAndGet(_ + 1).flatMap(n => IO(n shouldBe 1)) *>
            IO.sleep(100.millis) *> writing.get.flatMap(n => IO(n shouldBe 0)) *> clearing.update(_ - 1))
        writers = (one, "a") :: List("b", "c", "d", "e").map(two -> _)
        _ <- writers.zipWithIndex.parTraverse_ { case ((lock, id), i) => IO.sleep((i * 60).millis) *> write(lock, id).foreverM }
          .background.use { stopped =>
            for {
              _ <- IO.sleep(1.second)
              _ <- List(one, two, one, two).parTraverse_(clear).timeout(30.seconds)
              before <- written.get
              _ <- (IO.sleep(20.millis) *> written.get).iterateUntil(_ >= before + 10).timeout(30.seconds)
              // A failed check would have ended the writers
              ended <- stopped.as(true).timeoutTo(1.milli, IO.pure(false))
              _ <- IO(ended shouldBe false)
            } yield ()
          }
      } yield ()
    }.unsafeRunSync()
  }

  it should "leave no lock behind when it is cancelled, fails or loses its connection" in withContainers { pg =>
    val db = freshDatabase(pg)
    val held = query(db, "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory'")(_.getInt(1)).map(_.head)
    (lockOf(db, 2), lockOf(db, 1)).tupled.use { case (one, two) =>
      val write = two.withLock("other")(IO.unit).timeout(10.seconds)
      for {
        // Cancelled while it waits for a write: later writes no longer wait for it
        writer <- one.withLock("doc")(IO.never[Unit]).start
        _ <- (IO.sleep(20.millis) *> held).iterateUntil(_ == 2).timeout(10.seconds)
        waiting <- one.withAllLocked(IO.unit).start
        _ <- (IO.sleep(20.millis) *> held).iterateUntil(_ == 3).timeout(10.seconds)
        blocked <- two.withLock("other")(IO.unit).as(false).timeoutTo(500.millis, IO.pure(true))
        _ <- IO(blocked shouldBe true)
        _ <- waiting.cancel
        _ <- write
        _ <- writer.cancel
        failed <- one.withAllLocked(IO.raiseError[Unit](new RuntimeException("failed"))).attempt
        _ <- IO(failed.isLeft shouldBe true)
        _ <- write
        dropped <- one.withAllLocked(
          query(db, "SELECT pg_terminate_backend(pid) FROM pg_locks WHERE locktype = 'advisory'")(_ => ()) *> write
        ).attempt
        _ <- IO(dropped shouldBe Right(()))
        _ <- one.withAllLocked(IO.unit).timeout(10.seconds)
        left <- held
        _ <- IO(left shouldBe 0)
      } yield ()
    }.unsafeRunSync()
  }
}
