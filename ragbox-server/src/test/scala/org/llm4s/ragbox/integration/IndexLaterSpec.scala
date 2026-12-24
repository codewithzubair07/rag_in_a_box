package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.implicits._
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.registry.DocumentEntry
import org.llm4s.ragbox.routes.{CollectionPermissionRoutes, DocumentRoutes, VisibilityRoutes}
import org.llm4s.ragbox.service.{DocumentIngestion, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, FakeLLM, PgVectorFixture, TestAuth}
import org.llm4s.ragbox.testkit.TestAuth.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.Connection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.util.Using

/**
 * A document is stored first and indexed from what is stored: whatever stops or fails after that, the server
 * finishes it, and nobody finds in the meantime what the stored version does not let them (issue #182).
 */
class IndexLaterSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val oldText = "Photovoltaic solar panels convert sunlight into electricity for rooftops."
  private val newText = "Offshore wind turbines give electricity from strong coastal breezes."
  private val question = "electricity"

  private def execute(conn: Connection, sql: String): IO[Unit] = IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void

  private def execute(db: DatabaseConfig, sql: String): IO[Unit] = connect(db).use(execute(_, sql))

  private def strings(conn: Connection, sql: String): IO[List[String]] = IO.blocking(Using.resource(conn.createStatement()) { stmt =>
    val rs = stmt.executeQuery(sql)
    Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
  })

  private def strings(db: DatabaseConfig, sql: String): IO[List[String]] = connect(db).use(strings(_, sql))

  /** What is stored of `doc`, apart from the registry: collection, readers and text of its vectors, and the texts of its chunks. */
  private def indexed(db: DatabaseConfig): IO[(List[String], List[String])] = (
    strings(db, s"""SELECT c.path || ' ' || v.readable_by::text || ' ' || v.content FROM ${db.tableName} v
                   |JOIN llm4s_collections c ON c.id = v.collection_id WHERE v.metadata->>'docId' = 'doc'""".stripMargin),
    strings(db, "SELECT content FROM chunk_registry WHERE document_id = 'doc'")
  ).tupled

  private def entry(service: RAGService): IO[Option[DocumentEntry]] = service.getDocumentRegistry.get("doc")

  private def user(service: RAGService, name: String): IO[PrincipalId] =
    IO.blocking(service.principals.getOrCreate(ExternalPrincipal.User(name)).fold(e => fail(e.message), identity))

  private def timePasses(db: DatabaseConfig): IO[Unit] = execute(db, "UPDATE document_index SET next_attempt_at = now() WHERE waiting_since IS NOT NULL")

  /** Run `work` until its statement `event` (such as `INSERT ON vectors`) is done, and nothing after it, as if the server had died. */
  private def stoppedAfter(db: DatabaseConfig, event: String)(work: IO[Any]): IO[Unit] = connect(db).use { conn =>
    for {
      _ <- execute(conn,
        s"""CREATE FUNCTION wait_here() RETURNS trigger LANGUAGE plpgsql AS
           |  $$$$ BEGIN PERFORM pg_advisory_lock(42); PERFORM pg_advisory_unlock(42); RETURN NULL; END $$$$;
           |CREATE TRIGGER wait_here AFTER $event FOR EACH STATEMENT EXECUTE FUNCTION wait_here();
           |SELECT pg_advisory_lock(42)""".stripMargin)
      server <- work.start
      _ <- (IO.sleep(10.millis) *> strings(conn, "SELECT 'waits' FROM pg_locks WHERE locktype = 'advisory' AND NOT granted"))
        .iterateUntil(_.nonEmpty).timeout(30.seconds)
      stopping <- server.cancel.start
      _ <- IO.sleep(100.millis)
      _ <- execute(conn, "SELECT pg_advisory_unlock(42)")
      _ <- stopping.joinWithNever
      _ <- execute(conn, "DROP FUNCTION wait_here() CASCADE")
    } yield ()
  }

  // ------------------------------------------------------------ a server that stops

  /** An update of `doc` from `before` (None: a new document) to `after`, each a collection and its readers. */
  private final case class Change(name: String, before: Option[(String, Set[String])], after: (String, Set[String]))

  private val changes = Seq(
    Change("dropping a reader", Some("old" -> Set("alice", "bob")), "old" -> Set("alice")),
    Change("adding a reader", Some("old" -> Set("alice")), "old" -> Set("alice", "bob")),
    Change("opening to the collection", Some("old" -> Set("alice")), "old" -> Set()),
    Change("closing to one reader", Some("old" -> Set()), "old" -> Set("alice")),
    Change("replacing every reader", Some("old" -> Set("alice")), "old" -> Set("bob")),
    Change("changing only the content", Some("old" -> Set("alice")), "old" -> Set("alice")),
    Change("moving", Some("old" -> Set()), "new" -> Set()),
    Change("moving from the default collection", Some("default" -> Set()), "new" -> Set("bob")),
    Change("moving to the default collection", Some("old" -> Set("alice")), "default" -> Set()),
    Change("a new document", None, "new" -> Set("alice"))
  )

  private val stops = Seq("INSERT ON index_documents" -> "it is stored", "INSERT ON vectors" -> "its vectors are written", "INSERT ON index_chunks" -> "its chunks are written")

  for (change <- changes; (event, after) <- stops)
    s"A server that stops after $after" should s"leave access to those of both versions, and finish after a restart: ${change.name}" in withContainers { pg =>
      val db = freshDatabase(pg)
      def ids(service: RAGService, names: Set[String]): IO[Set[PrincipalId]] = names.toList.traverse(user(service, _)).map(_.toSet)
      def upsert(service: RAGService, to: (String, Set[String]), text: String) =
        ids(service, to._2).flatMap(service.upsertWithPermissions(to._1, "doc", text, Map("title" -> text), _))
      /** Who finds which text. */
      def finders(service: RAGService): IO[Set[(String, String)]] = List("alice", "bob").flatTraverse { name =>
        user(service, name).flatMap(id => service.searchWithPermissions(question, UserAuthorization.forUser(id), "*", None))
          .map(_.results.map(name -> _.content).toList)
      }.map(_.toSet)
      def admits(readers: Set[String])(name: String) = readers.isEmpty || readers(name)
      val vectorsWritten = event != stops.head._1
      val users = Set("alice", "bob")

      ragService(db).use { service =>
        for {
          _ <- createPublic(service, "old", "new")
          _ <- change.before.traverse_(upsert(service, _, oldText))
          _ <- stoppedAfter(db, event)(upsert(service, change.after, newText))
          found <- finders(service)
          _ <- IO(found shouldBe (
            // A new document is not found before all of it is written
            if (vectorsWritten && change.before.isDefined) users.filter(admits(change.after._2)).map(_ -> newText)
            else change.before.filter(_._1 == change.after._1).toSet
              .flatMap(before => users.filter(name => admits(before._2)(name) && admits(change.after._2)(name)).map(_ -> oldText))
          ))
        } yield ()
      }.unsafeRunSync()

      ragService(db).use { service =>
        for {
          readers <- ids(service, change.after._2).map(_.map(_.value))
          collection = Option.when(change.after._1 != RAGService.DefaultCollection)(change.after._1)
          restarted <- entry(service)
          _ <- IO(restarted.map(e => (e.contentHash, e.collection, e.readableBy, e.metadata.get("title"), e.waitingSince.isDefined)) shouldBe
            Some((DocumentIngestion.contentHash(newText), collection, readers, Some(newText), true)))
          _ <- finishWaiting(service)
          finished <- entry(service)
          _ <- IO(finished shouldBe restarted.map(_.copy(chunkCount = 1, waitingSince = None)))
          stored <- indexed(db)
          _ <- IO(stored shouldBe (List(s"${change.after._1} ${readers.toList.sorted.mkString("{", ",", "}")} $newText"), List(newText)))
          found <- finders(service)
          _ <- IO(found shouldBe users.filter(admits(change.after._2)).map(_ -> newText))
          again <- upsert(service, change.after, newText)
        } yield (again.action, again.indexed) shouldBe ("unchanged", true)
      }.unsafeRunSync()
    }

  for (event <- Seq("DELETE ON document_registry", "DELETE ON index_chunks", "DELETE ON vectors"))
    s"A delete that stops after its $event" should "have deleted the document, and be finished after a restart" in withContainers { pg =>
      val db = freshDatabase(pg)
      ragService(db).use(service =>
        service.ingestDocument(oldText, "doc") *> stoppedAfter(db, event)(service.deleteDocument("doc")) *> check(service)
      ).unsafeRunSync()
      ragService(db).use { service =>
        check(service) *> finishWaiting(service) *> check(service) *>
          (indexed(db), strings(db, "SELECT document_id FROM document_index")).mapN((left, rows) => (left, rows) shouldBe ((Nil, Nil), Nil))
      }.unsafeRunSync()

      def check(service: RAGService): IO[Unit] =
        (entry(service), service.search(question, None), service.getDocumentChunks("doc"), service.getChunk("doc", 0), service.listChunks(1, 10))
          .mapN((entry, found, chunks, chunk, all) => (entry, found.results, chunks, chunk, all.total, all.chunks) shouldBe (None, Nil, None, None, 0, Nil)).void
    }

  // ------------------------------------------------------------ a provider that is down

  private final case class Fixture(service: RAGService, embeddings: FakeEmbeddings, db: DatabaseConfig) {
    private def json(principal: Principal, request: Request[IO], routes: AuthedRoutes[Principal, IO]): IO[(Status, Json)] =
      routes.asPrincipal(principal).orNotFound.run(request).flatMap(r => r.as[String].map(body => r.status -> io.circe.parser.parse(body).getOrElse(Json.Null)))

    def put(content: String, fields: (String, Json)*): IO[(Status, Json)] =
      json(TestAuth.Admin, Request[IO](Method.PUT, uri"/api/v1/documents/doc").withEntity(Json.obj(("content" -> content.asJson) +: fields*)), DocumentRoutes.routes(service))

    def post(content: String): IO[(Status, Json)] =
      json(TestAuth.Admin, Request[IO](Method.POST, uri"/api/v1/documents").withEntity(Json.obj("content" -> content.asJson)), DocumentRoutes.routes(service))

    def delete: IO[Status] = json(TestAuth.Admin, Request[IO](Method.DELETE, uri"/api/v1/documents/doc"), DocumentRoutes.routes(service)).map(_._1)

    def get(principal: Principal): IO[(Status, Json)] = json(principal, Request[IO](Method.GET, uri"/api/v1/documents/doc"), DocumentRoutes.routes(service))

    def list(principal: Principal): IO[Json] = json(principal, Request[IO](Method.GET, uri"/api/v1/documents"), DocumentRoutes.routes(service)).map(_._2)

    def chunks: IO[Status] = json(TestAuth.Admin, Request[IO](Method.GET, uri"/api/v1/visibility/chunks/doc"), VisibilityRoutes.routes(service)).map(_._1)

    def collections(request: Request[IO]): IO[Status] =
      json(TestAuth.Admin, request, CollectionPermissionRoutes.routes(service.collections, service.principals, service.getDocumentRegistry.countByCollection)).map(_._1)

    /** What `principal` finds in `pattern` by a search and a chat, and whether the document endpoints show `doc`. */
    def sees(principal: Principal, pattern: String = "*"): IO[(Set[String], Set[String], Boolean, Boolean)] = (
      service.searchAs(principal, question, pattern, None).map(_.results.map(_.content).toSet),
      service.chatAs(principal, question, Nil, pattern).map(_.contexts.map(_.content).toSet),
      get(principal).map(_._1 == Status.Ok), list(principal).map(_.hcursor.get[Int]("total").contains(1))
    ).tupled
  }

  private def withFixture(test: Fixture => IO[Any]): Unit = withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    ragService(db, embeddings, Some(FakeLLM())).use(service => createPublic(service, "team", "other") *> test(Fixture(service, embeddings, db))).void.unsafeRunSync()
  }

  private val (alice, bob) = (TestAuth.user("alice"), TestAuth.user("bob"))
  private val nothing = (Set.empty[String], Set.empty[String], false, false)

  "A document the provider cannot embed now" should "be accepted, shown as not indexed, and become searchable without its client" in withFixture { f =>
    for {
      _ <- IO { f.embeddings.failing = true }
      posted <- f.post(oldText)
      created <- f.put(oldText)
      updated <- f.put(newText)
      again <- f.put(newText)
      _ <- IO(Seq(posted, created, updated, again).foreach { case (status, body) =>
        (status, body.hcursor.get[Boolean]("indexed"), body.hcursor.get[Int]("chunks")) shouldBe (Status.Accepted, Right(false), Right(0))
      })
      _ <- IO(Seq(created, updated, again).map(_._2.hcursor.get[String]("action")) shouldBe Seq("created", "updated", "unchanged").map(Right(_)))
      admin <- f.get(TestAuth.Admin).map(_._2.hcursor)
      _ <- IO {
        admin.get[Boolean]("indexed") shouldBe Right(false)
        admin.get[String]("indexingError") shouldBe Right("EmbeddingError")
      }
      reader <- f.get(alice).map(_._2.hcursor)
      _ <- IO((reader.get[Boolean]("indexed"), reader.get[Option[String]]("indexingError"), reader.get[String]("waitingSince").isRight) shouldBe (Right(false), Right(None), true))
      backlog <- f.service.getDocumentRegistry.backlog()
      _ <- IO((backlog.waiting, backlog.since.isDefined, backlog.withoutText) shouldBe (2, true, 0))
      _ <- IO { f.embeddings.failing = false }
      _ <- timePasses(f.db) *> finishWaiting(f.service)
      shown <- f.get(TestAuth.Admin).map(_._2.hcursor)
      seen <- f.sees(TestAuth.Admin)
      normal <- f.put(oldText)
    } yield {
      (shown.get[Boolean]("indexed"), shown.get[Option[String]]("indexingError"), shown.get[Option[String]]("waitingSince")) shouldBe (Right(true), Right(None), Right(None))
      seen._1 shouldBe Set(oldText, newText)
      (normal._1, normal._2.hcursor.get[Boolean]("indexed")) shouldBe (Status.Ok, Right(true))
    }
  }

  "Withdrawn readers, a move and a delete" should "take effect at once while the provider is down" in withFixture { f =>
    val both = Seq("collection" -> "team".asJson, "readableBy" -> Seq("user:alice", "user:bob").asJson)
    val visible = (Set(oldText), Set(oldText), true, true)
    for {
      _ <- f.put(oldText, both*)
      before <- (f.sees(alice), f.sees(bob)).tupled
      _ <- IO(before shouldBe (visible, visible))
      _ <- IO { f.embeddings.failing = true }

      // The text changes and nobody is withdrawn: both still find the old one
      changed <- f.put(newText, both*) *> (f.sees(alice), f.sees(bob)).tupled
      _ <- IO(changed shouldBe (visible, visible))

      withdrawn <- f.put(newText, "collection" -> "team".asJson, "readableBy" -> Seq("user:alice").asJson)
      _ <- IO(withdrawn._1 shouldBe Status.Accepted)
      afterwards <- (f.sees(alice), f.sees(bob), indexed(f.db)).tupled
      _ <- IO(afterwards shouldBe ((Set(), Set(), true, true), nothing, (Nil, Nil)))

      _ <- IO { f.embeddings.failing = false }
      _ <- f.put(oldText, both*)
      _ <- IO { f.embeddings.failing = true }
      moved <- f.put(oldText, "collection" -> "other".asJson)
      _ <- IO(moved._1 shouldBe Status.Accepted)
      afterMove <- (f.sees(bob, "team"), indexed(f.db)).tupled
      _ <- IO(afterMove shouldBe ((Set(), Set(), true, true), (Nil, Nil)))

      _ <- IO { f.embeddings.failing = false }
      _ <- f.put(oldText)
      // The vectors cannot be deleted either
      _ <- execute(f.db,
        """CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'refused'; END $$;
          |CREATE TRIGGER refuse BEFORE DELETE ON vectors FOR EACH ROW EXECUTE FUNCTION refuse()""".stripMargin)
      _ <- IO { f.embeddings.failing = true }
      deleted <- f.delete
      _ <- IO(deleted shouldBe Status.NoContent)
      afterDelete <- (f.sees(TestAuth.Admin), f.sees(alice), f.chunks, indexed(f.db).map(_._1.size), f.service.getDocumentRegistry.count()).tupled
      _ <- IO(afterDelete shouldBe (nothing, nothing, Status.NotFound, 1, 0))
      _ <- execute(f.db, "DROP FUNCTION refuse() CASCADE") *> timePasses(f.db) *> finishWaiting(f.service)
      left <- indexed(f.db)
    } yield left shouldBe (Nil, Nil)
  }

  "A document with the id of a deleted one" should "never show the deleted text, even if its vectors were left" in withFixture { f =>
    for {
      _ <- f.put(oldText)
      _ <- f.service.getDocumentRegistry.remove("doc") // as if the server had stopped
      created <- stoppedAfter(f.db, "INSERT ON index_documents")(f.put(newText)) *> f.sees(alice)
      _ <- IO(created shouldBe ((Set(), Set(), true, true)))
      _ <- IO { f.embeddings.failing = true }
      again <- f.put(newText)
      _ <- IO(again._1 shouldBe Status.Accepted)
      left <- (f.sees(alice), indexed(f.db)).tupled
      _ <- IO(left shouldBe ((Set(), Set(), true, true), (Nil, Nil)))
      _ <- IO { f.embeddings.failing = false }
      _ <- f.put(newText)
      seen <- f.sees(alice)
    } yield seen._1 shouldBe Set(newText)
  }

  "Waiting documents" should "each be embedded once by two servers, whose searches go on" in withFixture { f =>
    val count = 30
    ragService(f.db, f.embeddings).use { other =>
      for {
        _ <- IO { f.embeddings.failing = true }
        _ <- (1 to count).toList.traverse(n => f.service.ingestDocument(s"Dam $n gives electricity.", s"dam-$n"))
        _ <- IO { f.embeddings.failing = false }
        _ <- timePasses(f.db)
        _ <- (finishWaiting(f.service), finishWaiting(other)).parTupled
        found <- f.service.search(question, Some(100))
      } yield {
        f.embeddings.embeddedCount shouldBe count + 1 // the question
        found.results.size shouldBe count
      }
    }
  }

  they should "cause few calls while the provider is down, and more than one try" in withFixture { f =>
    val calls = new AtomicInteger
    for {
      _ <- IO { f.embeddings.failing = true }
      _ <- (1 to 30).toList.traverse(n => f.service.ingestDocument(s"Dam $n gives electricity.", s"dam-$n"))
      _ <- timePasses(f.db)
      _ <- IO { f.embeddings.failing = false; f.embeddings.failingOn = _ => { calls.incrementAndGet(); true } }
      // Pauses of 0.2, 0.4, 0.8, ... seconds
      _ <- f.service.indexWaiting(poll = 10.millis, pause = 200.millis).background.surround(IO.sleep(3.seconds))
      // Several at once at first, and then one after each pause
    } yield calls.get should (be >= 5 and be <= 8)
  }

  they should "not be held up by one that the provider refuses" in withFixture { f =>
    for {
      _ <- IO { f.embeddings.failing = true }
      _ <- f.put(s"$newText refused")
      _ <- (1 to 3).toList.traverse(n => f.service.ingestDocument(s"Dam $n gives electricity.", s"dam-$n"))
      _ <- IO { f.embeddings.failing = false; f.embeddings.failingStatus = Some("400"); f.embeddings.failingOn = _.contains("refused") }
      _ <- timePasses(f.db)
      _ <- f.service.indexWaiting(poll = 50.millis, pause = 1.hour).background.surround(
        (IO.sleep(20.millis) *> f.service.getDocumentRegistry.backlog()).iterateUntil(_.waiting == 1).timeout(30.seconds)
      )
      refused <- entry(f.service)
    } yield refused.flatMap(_.indexingError) shouldBe Some("EmbeddingError (400)")
  }

  "A hash the client gives" should "count as unchanged once it is stored, also before it is indexed" in withFixture { f =>
    val hash = "contentHash" -> "v1".asJson
    for {
      _ <- IO { f.embeddings.failing = true }
      _ <- f.put(oldText, hash)
      _ <- IO { f.embeddings.failing = false }
      now <- f.put(oldText, hash)
      embedded <- IO(f.embeddings.embeddedCount)
      again <- f.put(oldText, hash)
    } yield {
      Seq(now, again).map { case (status, body) => (status, body.hcursor.get[String]("action")) }.toSet shouldBe Set((Status.Ok, Right("unchanged")))
      (embedded, f.embeddings.embeddedCount) shouldBe (1, 1)
    }
  }

  "A collection" should "not be deleted or get sub-collections while a document waits to be indexed in it" in withFixture { f =>
    val delete = f.collections(Request[IO](Method.DELETE, uri"/api/v1/collections/team"))
    val create = f.collections(Request[IO](Method.POST, uri"/api/v1/collections").withEntity(Json.obj("path" -> "team/a".asJson)))
    for {
      _ <- IO { f.embeddings.failing = true }
      _ <- f.put(oldText, "collection" -> "team".asJson)
      refused <- (delete, create).tupled
      _ <- f.delete
      accepted <- (create, f.collections(Request[IO](Method.DELETE, uri"/api/v1/collections/other"))).tupled
    } yield (refused, accepted) shouldBe ((Status.BadRequest, Status.BadRequest), (Status.Created, Status.NoContent))
  }

  // ------------------------------------------------------------ what earlier versions left

  "Documents of an earlier version" should "stay as they are, or be repaired from their vectors, and be indexed when they are written again" in withFixture { f =>
    val ids = List("fine", "updating", "moving", "deleting", "started")
    for {
      _ <- ids.traverse_(f.service.upsertWithPermissions("team", _, oldText))
      _ <- execute(f.db,
        """DELETE FROM document_index;
          |UPDATE document_registry SET full_text = NULL, text_hash = NULL, revision = NULL WHERE document_id IN ('fine', 'deleting', 'started');
          |UPDATE document_registry SET content_hash = 'incomplete', readable_by = '{0}' WHERE document_id = 'updating';
          |UPDATE document_registry SET content_hash = 'incomplete', collection = '(moving)' WHERE document_id = 'moving';
          |UPDATE document_registry SET content_hash = 'incomplete' WHERE document_id = 'deleting';
          |UPDATE document_registry SET content_hash = 'incomplete', chunk_count = 0 WHERE document_id = 'started';
          |DELETE FROM vectors WHERE metadata->>'docId' = 'started'""".stripMargin)
      _ <- ragService(f.db, f.embeddings).use { service =>
        for {
          entries <- service.getDocumentRegistry.listEntries()
          _ <- IO(entries.map(e => e.documentId -> (e.collection, e.readableBy, e.contentHash == "incomplete", e.waitingSince)).toMap shouldBe
            Map("fine" -> false, "updating" -> true, "moving" -> true, "deleting" -> true).view.mapValues((Some("team"), Set.empty, _, None)).toMap)
          backlog <- service.getDocumentRegistry.backlog()
          _ <- IO((backlog.waiting, backlog.withoutText) shouldBe (0, 4))
          found <- service.search(question, Some(50))
          _ <- IO(found.results.flatMap(_.documentId).toSet shouldBe entries.map(_.documentId).toSet)
          again <- List("fine", "updating", "moving").traverse(service.upsertWithPermissions("team", _, oldText))
          _ <- IO(again.map(r => (r.action, r.indexed)) shouldBe List(("unchanged", true), ("updated", true), ("updated", true)))
          backlog <- service.getDocumentRegistry.backlog()
          _ <- IO((backlog.waiting, backlog.withoutText) shouldBe (0, 1))
          // The version that was indexed is found until the first update is
          _ <- IO { f.embeddings.failing = true }
          _ <- execute(f.db, "DELETE FROM document_index")
          updated <- service.upsertWithPermissions("team", "fine", newText)
          found <- service.search(question, Some(50))
          _ <- IO { f.embeddings.failing = false }
          _ <- IO((updated.indexed, found.results.filter(_.documentId.contains("fine")).map(_.content)) shouldBe (false, Seq(oldText)))
        } yield ()
      }
    } yield ()
  }

  /** What a server at 0c8cfdb leaves of `doc` with `text` and `readers`: it knows neither the text columns nor `document_index`. */
  private def writtenAt0c8cfdb(f: Fixture, text: String, readers: String = "{}"): IO[Unit] = {
    def register(hash: String) =
      s"""INSERT INTO document_registry (document_id, content_hash, chunk_count, metadata, collection, indexed_at, updated_at, readable_by, source_id)
         |VALUES ('doc', '$hash', 1, '{}', NULL, now(), now(), '$readers', NULL)
         |ON CONFLICT (document_id) DO UPDATE SET content_hash = EXCLUDED.content_hash, chunk_count = EXCLUDED.chunk_count, metadata = EXCLUDED.metadata,
         |  collection = EXCLUDED.collection, updated_at = EXCLUDED.updated_at, readable_by = EXCLUDED.readable_by, source_id = EXCLUDED.source_id;""".stripMargin
    execute(f.db,
      s"""${register(DocumentIngestion.IncompleteHash)}
         |DELETE FROM vectors WHERE metadata->>'docId' = 'doc';
         |INSERT INTO vectors (id, embedding, embedding_dim, content, metadata, collection_id, readable_by)
         |SELECT 'coll-' || id || '-doc-chunk-0', '${FakeEmbeddings.vectorFor(text).mkString("[", ",", "]")}', ${FakeEmbeddings.Dimensions}, '$text',
         |  '{"docId": "doc", "chunkIndex": "0"}', id, '$readers' FROM llm4s_collections WHERE path = 'default';
         |DELETE FROM chunk_registry WHERE document_id = 'doc';
         |INSERT INTO chunk_registry (document_id, chunk_index, content, content_length) VALUES ('doc', 0, '$text', ${text.length});
         |${register(DocumentIngestion.contentHash(text))}""".stripMargin)
  }

  "A document that an earlier version wrote while it waited" should "be found by those who may read it, after the next upgrade and beside new servers" in withFixture { f =>
    val found = (Set(newText), Set(newText), true, true)
    def shown(service: RAGService) = {
      val on = f.copy(service = service)
      List(TestAuth.Admin, alice, bob).traverse(on.sees(_)).map(_ shouldBe List(found, found, nothing)) *>
        (entry(service), service.getDocumentRegistry.backlog()).mapN((e, backlog) => (e.flatMap(_.waitingSince), backlog.waiting, backlog.withoutText) shouldBe (None, 0, 1))
    }
    for {
      reader <- user(f.service, "alice")
      _ <- user(f.service, "bob")
      _ <- IO { f.embeddings.failing = true }
      _ <- f.put(oldText).map(_._1 shouldBe Status.Accepted)
      _ <- writtenAt0c8cfdb(f, newText, s"{${reader.value}}")
      // Nothing is due yet
      _ <- ragService(f.db, f.embeddings, Some(FakeLLM())).use(shown)
      _ <- f.put(oldText).map(_._1 shouldBe Status.Accepted)
      _ <- writtenAt0c8cfdb(f, newText, s"{${reader.value}}")
      _ <- timePasses(f.db) *> finishWaiting(f.service)
      _ <- shown(f.service)
      left <- indexed(f.db)
      _ <- IO(left shouldBe (List(s"default {${reader.value}} $newText"), List(newText)))
      _ <- IO { f.embeddings.failing = false }
      // It gets its text with its next write, like any other of an earlier version
      again <- f.put(newText, "readableBy" -> Seq("user:alice").asJson)
      stored <- f.service.getDocumentRegistry.stored("doc")
    } yield (again._2.hcursor.get[String]("action"), stored.map(_.text)) shouldBe (Right("unchanged"), Some(newText))
  }

  "A document that an earlier version writes while a new server embeds its text" should "stay as the earlier version wrote it" in withFixture { f =>
    val (embedding, goOn) = (new CountDownLatch(1), new CountDownLatch(1))
    for {
      _ <- IO { f.embeddings.failingOn = text => { if (text == oldText) { embedding.countDown(); goOn.await() }; false } }
      _ <- f.service.upsertSourceDocument("source", "doc", oldText, Map.empty)
      _ <- f.service.indexWaiting(poll = 50.millis, pause = 50.millis).background.surround(for {
        _ <- IO.interruptible(embedding.await())
        _ <- writtenAt0c8cfdb(f, newText)
        _ <- IO(goOn.countDown())
        _ <- (IO.sleep(20.millis) *> f.service.getDocumentRegistry.backlog()).iterateUntil(_.waiting == 0).timeout(30.seconds)
      } yield ())
      left <- indexed(f.db)
      found <- f.service.search(question, Some(50))
    } yield (left, found.results.map(_.content)) shouldBe ((List(s"default {} $newText"), List(newText)), Seq(newText))
  }

  "A write of a deleted document by an earlier version that stopped" should "not bring the document back" in withFixture { f =>
    for {
      _ <- f.put(oldText)
      _ <- f.service.getDocumentRegistry.remove("doc")
      _ <- execute(f.db, "INSERT INTO document_registry (document_id, content_hash) VALUES ('doc', 'incomplete')")
      _ <- finishWaiting(f.service)
      left <- (entry(f.service), indexed(f.db)).tupled
    } yield left shouldBe (None, (Nil, Nil))
  }

  "An update by an earlier version that stopped" should "stay restricted while the document waits, and ask to be sent again" in withFixture { f =>
    for {
      _ <- IO { f.embeddings.failing = true }
      _ <- f.put(newText)
      _ <- execute(f.db, "UPDATE document_registry SET content_hash = 'incomplete', readable_by = '{0}'")
      _ <- IO { f.embeddings.failing = false }
      _ <- timePasses(f.db)
      _ <- f.service.indexWaiting(poll = 50.millis, pause = 50.millis).background.surround(
        (IO.sleep(20.millis) *> entry(f.service)).iterateUntil(_.flatMap(_.indexingError).exists(_.contains("send the document again"))).timeout(30.seconds)
      )
      _ <- ragService(f.db, f.embeddings).use(entry).map(_.map(_.readableBy) shouldBe Some(Set(0)))
      again <- f.put(newText)
    } yield (again._1, again._2.hcursor.get[String]("action")) shouldBe (Status.Ok, Right("updated"))
  }
}
