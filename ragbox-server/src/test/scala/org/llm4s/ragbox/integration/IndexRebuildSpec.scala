package org.llm4s.ragbox.integration

import cats.effect.{FiberIO, IO}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.config.{ApiKeysConfig, AppConfig, ChunkingSettings, DatabaseConfig, EmbeddingConfig}
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.model.IndexStatus
import org.llm4s.ragbox.registry.IndexRecord
import org.llm4s.ragbox.routes.CollectionPermissionRoutes
import org.llm4s.ragbox.service.{AnswerEvent, ConflictError, InvalidRequestError, NotFoundError, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, FakeLLM, LogCapture, PgVectorFixture, TestAuth}
import org.llm4s.ragbox.testkit.FakeEmbeddings.{Model, LongModel2 => LongModel, OtherModel2 => OtherModel}
import org.llm4s.ragbox.testkit.TestAuth.*
import org.http4s.{Method, Request, Status, Uri}
import org.llm4s.security.Secret
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.Connection
import java.util.concurrent.CountDownLatch
import scala.concurrent.duration._
import scala.util.Using

/** An index is rebuilt next to the one that is searched, and the servers switch to it (issue #183). */
class IndexRebuildSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val texts = Map(
    "bread" -> "Sourdough bread needs flour, water, salt and a lively starter.",
    "chess" -> "The queen moves along ranks, files and diagonals.",
    "ocean" -> "Tides are caused by the gravity of the moon and the sun."
  )
  private val question = "sourdough bread with flour"

  // ------------------------------------------------------------ helpers

  private def execute(conn: Connection, sql: String): IO[Unit] = IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void
  private def execute(db: DatabaseConfig, sql: String): IO[Unit] = connect(db).use(execute(_, sql))
  private def rows(conn: Connection, sql: String): IO[List[String]] = IO.blocking(Using.resource(conn.createStatement()) { stmt =>
    val rs = stmt.executeQuery(sql)
    Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
  })
  private def rows(db: DatabaseConfig, sql: String): IO[List[String]] = connect(db).use(rows(_, sql))

  // Searches by meaning only, so that keywords do not hide a question embedded with another model
  private def model(name: String)(config: AppConfig): AppConfig =
    config.copy(embedding = EmbeddingConfig("openai", name, None), rag = config.rag.copy(search = config.rag.search.copy(fusionStrategy = "vector_only")))

  private def server[A](db: DatabaseConfig, configure: AppConfig => AppConfig = model(Model), embeddings: FakeEmbeddings = FakeEmbeddings())(use: RAGService => IO[A]): IO[A] =
    ragService(db, embeddings, Some(FakeLLM()), configure).use(use)

  private def ingest(service: RAGService): IO[Unit] = texts.toList.traverse_ { case (id, text) => service.ingestDocument(text, id) }

  private def indexes(service: RAGService): IO[Seq[IndexStatus]] = service.indexes.flatMap(_.list)
  private def states(service: RAGService): IO[Seq[(Int, String)]] = indexes(service).map(_.map(i => i.id -> i.state))
  private def index(service: RAGService, id: Int): IO[IndexStatus] = indexes(service).map(_.find(_.id == id).get)
  private def start(service: RAGService, acceptMissing: Boolean = false): IO[Int] = service.indexes.flatMap(_.start(acceptMissing)).map(_.id)
  private def activate(service: RAGService, id: Int, evenIfIncomplete: Boolean = false) = service.indexes.flatMap(_.activate(id, evenIfIncomplete))
  private def remove(service: RAGService, id: Int) = service.indexes.flatMap(_.remove(id))

  private def working[A](service: RAGService)(during: IO[A]): IO[A] = service.indexWaiting(poll = 50.millis, pause = 50.millis).background.surround(during)
  private def until(condition: IO[Boolean]): IO[Unit] = (IO.sleep(20.millis) *> condition).iterateUntil(identity).timeout(60.seconds).void

  /** Whoever stopped, or failed, tries again now. */
  private def timePasses(db: DatabaseConfig): IO[Unit] =
    execute(db, "UPDATE index_documents SET next_attempt_at = now() WHERE waiting_since IS NOT NULL AND next_attempt_at <> 'infinity'")
  private def minutePasses(db: DatabaseConfig): IO[Unit] = execute(db, "UPDATE search_indexes SET state_since = state_since - interval '61 seconds'")

  private def finishRebuild(db: DatabaseConfig, service: RAGService, id: Int): IO[Unit] =
    timePasses(db) *> working(service)(until(states(service).map(_.contains(id -> IndexRecord.Active))))

  private def settle(db: DatabaseConfig, service: RAGService): IO[Unit] =
    timePasses(db) *> working(service)(until(indexes(service).map(_.forall(_.waiting == 0))))

  /** Each index has exactly the stored documents, in their collection and with their readers, as vectors of its model and as chunks. */
  private def expectConsistent(db: DatabaseConfig): IO[Assertion] = for {
    documents <- rows(db, "SELECT concat_ws('|', document_id, COALESCE(collection, 'default'), readable_by::text, full_text) FROM document_registry")
    all <- rows(db, s"SELECT concat_ws('|', id, COALESCE(table_name, '${db.tableName}'), embedding_model) FROM search_indexes ORDER BY id").map(_.map(_.split('|')))
    _ <- all.traverse_ { case Array(id, table, model) =>
      for {
        vectors <- rows(db, s"SELECT concat_ws('|', v.metadata->>'docId', c.path, v.readable_by::text, v.content) FROM $table v JOIN llm4s_collections c ON c.id = v.collection_id")
        embedded <- rows(db, s"SELECT content || '|' || embedding::text FROM $table")
        chunks <- rows(db, s"SELECT concat_ws('|', document_id, content) FROM index_chunks WHERE index_id = $id")
        left <- rows(db, s"SELECT document_id FROM index_documents WHERE index_id = $id AND (waiting_since IS NOT NULL OR document_id NOT IN (SELECT document_id FROM document_registry))")
        _ <- IO(withClue(s"index $id: ") {
          vectors should contain theSameElementsAs documents
          chunks should contain theSameElementsAs documents.map(d => d.split('|').head + "|" + d.split('|').last)
          left shouldBe Nil
          embedded.foreach { row =>
            val (content, vector) = row.splitAt(row.lastIndexOf('|'))
            val expected = FakeEmbeddings.vectorFor(content, model)
            val actual = vector.drop(1).stripPrefix("[").stripSuffix("]").split(',').map(_.toDouble).toSeq
            actual.size shouldBe expected.size
            actual.zip(expected).foreach { case (a, e) => a shouldBe e +- 1e-4 }
          }
        })
      } yield ()
    }
  } yield succeed

  private def score(model: String): Double = FakeEmbeddings.vectorFor(question, model).zip(FakeEmbeddings.vectorFor(texts("bread"), model)).map(_ * _).sum

  /** The model whose vectors a search used, for the question and for the documents. */
  private def modelOfSearch(service: RAGService): IO[String] = service.search(question, Some(3)).map { found =>
    found.keywordOnly shouldBe false
    found.results.head.content shouldBe texts("bread")
    val used = Seq(Model, OtherModel, LongModel).filter(m => math.abs(score(m) - found.results.head.score) < 1e-4)
    withClue(s"score ${found.results.head.score}: ")(used should have size 1)
    used.head
  }

  /** Run `work` until its statement `event` is done, and nothing after it, as if the server had died. */
  private def stoppedAfter(db: DatabaseConfig, event: String)(work: IO[Any]): IO[Unit] =
    heldAfter(db, event)(work)(server => server.cancel.start <* IO.sleep(100.millis)).flatMap(_.joinWithNever).void

  /** Run `work`, and `during` while it is held up after its statement `event`. */
  private def heldAfter[A](db: DatabaseConfig, event: String)(work: IO[Any])(during: FiberIO[Any] => IO[A]): IO[A] = connect(db).use { conn =>
    for {
      _ <- execute(conn,
        s"""CREATE FUNCTION wait_here() RETURNS trigger LANGUAGE plpgsql SET lock_timeout = 0 AS
           |  $$$$ BEGIN PERFORM pg_advisory_lock(42); PERFORM pg_advisory_unlock(42); RETURN NULL; END $$$$;
           |CREATE TRIGGER wait_here AFTER $event FOR EACH STATEMENT EXECUTE FUNCTION wait_here();
           |SELECT pg_advisory_lock(42)""".stripMargin)
      server <- work.start
      _ <- until(rows(conn, "SELECT 'waits' FROM pg_locks WHERE locktype = 'advisory' AND NOT granted AND objid = 42").map(_.nonEmpty))
      result <- during(server).guarantee(execute(conn, "SELECT pg_advisory_unlock(42)"))
      _ <- server.join
      _ <- execute(conn, "DROP FUNCTION wait_here() CASCADE")
    } yield result
  }

  private def user(service: RAGService, name: String): IO[PrincipalId] =
    IO.blocking(service.principals.getOrCreate(ExternalPrincipal.User(name)).fold(e => fail(e.message), identity))

  // ------------------------------------------------------------ the issue's acceptance tests

  for (other <- Seq(OtherModel, LongModel))
    s"Changing the embedding model (to $other)" should "fail no search, chat or stream on two servers, and mix no results" in withContainers { pg =>
      val db = freshDatabase(pg)
      (server(db)(ingest(_)) *>
        (server(db, model(other))(_ => IO.unit)) *>
        ragService(db, llm = Some(FakeLLM()), configure = model(other)).both(ragService(db, llm = Some(FakeLLM()), configure = model(Model))).use { case (one, two) =>
          def ask(service: RAGService): IO[String] =
            service.chatAs(TestAuth.Admin, question, Nil, "*").map(_.contexts.head.content shouldBe texts("bread")) *>
              service.answerStream(TestAuth.Admin, question, "*", None).compile.toList.map(_.collectFirst { case AnswerEvent.Completed(a) => a.contexts.head.content } shouldBe Some(texts("bread"))) *>
              modelOfSearch(service)
          (for {
            // More documents, so that it takes a while
            _ <- (1 to 60).toList.traverse_(n => one.ingestDocument(s"Dam number $n gives electricity.", s"dam-$n"))
            stop <- IO.ref(false)
            asking <- List(one, two, one, two).parTraverse(service => (ask(service).product(stop.get)).iterateUntil(_._2).start)
            seen <- IO.ref(Set.empty[String])
            recording <- (modelOfSearch(one).flatMap(m => seen.update(_ + m)) *> stop.get).iterateUntil(identity).start
            _ <- working(one)(working(two)(for {
              id <- start(one)
              _ <- one.ingestDocument("Rye bread rises slowly.", "rye") *> two.deleteDocument("dam-7")
              _ <- until(states(two).map(_.contains(id -> IndexRecord.Active)))
              _ <- IO.sleep(500.millis)
            } yield ()))
            _ <- stop.set(true)
            last <- asking.traverse(_.joinWithNever)
            _ <- recording.joinWithNever
            models <- seen.get
            _ <- IO((last.map(_._1).toSet, models) shouldBe (Set(other), Set(Model, other)))
            _ <- settle(db, one)
            _ <- expectConsistent(db)
          } yield succeed)
        }).unsafeRunSync()
    }

  "A document deleted during a rebuild" should "be in neither index afterwards" in withContainers { pg =>
    val db = freshDatabase(pg)
    (server(db)(ingest(_)) *> server(db, model(OtherModel)) { service =>
      for {
        id <- start(service)
        // Before it is in the new index, and after
        _ <- service.deleteDocument("bread")
        _ <- service.indexes.flatMap(_.pause(id, paused = true))
        _ <- finishOne(db, service, id)
        _ <- service.deleteDocument("chess")
        _ <- finishRebuild(db, service, id) *> settle(db, service) *> expectConsistent(db)
        documents <- rows(db, "SELECT document_id FROM document_registry")
      } yield documents shouldBe List("ocean")
    }).unsafeRunSync()
  }

  /** Fill the index `id`, but do not switch to it: a document is refused. */
  private def finishOne(db: DatabaseConfig, service: RAGService, id: Int): IO[Unit] =
    service.indexes.flatMap(_.pause(id, paused = false)) *> execute(db,
      s"""INSERT INTO index_documents (index_id, document_id, waiting_since, next_attempt_at) VALUES ($id, 'no such document', now(), now() + interval '1 hour')
         |ON CONFLICT (index_id, document_id) DO NOTHING""".stripMargin) *>
      working(service)(until(index(service, id).map(_.waiting == 1)))

  // ------------------------------------------------------------ servers that stop

  private val newText = "Offshore wind turbines give electricity."
  private val writes = Seq[(String, RAGService => IO[Any])](
    "a new document" -> (_.ingestDocument(newText, "new")),
    "a changed document" -> (_.upsertWithPermissions("default", "bread", newText)),
    "a moved document" -> (_.upsertWithPermissions("team", "bread", texts("bread"))),
    "withdrawn readers" -> (s => user(s, "alice").flatMap(alice => s.upsertWithPermissions("default", "bread", texts("bread"), readableBy = Set(alice)))),
    "a deleted document" -> (_.deleteDocument("bread")),
    "a document deleted and written again" -> (s => s.deleteDocument("bread") *> s.ingestDocument(newText, "bread"))
  )

  for ((name, write) <- writes)
    s"A server that stops anywhere while a rebuild catches up with $name" should "leave nothing wrong after a restart" in withContainers { pg =>
      val catchingUp = if (name == "a deleted document") Seq("DELETE ON index_chunks", "DELETE ON vectors_N", "DELETE ON index_documents")
        else Seq("INSERT ON vectors_N", "INSERT ON index_chunks")
      (Seq("the write", "UPDATE ON index_documents", "UPDATE ON search_indexes") ++ catchingUp).toList.traverse_ { stop =>
        val db = freshDatabase(pg)
        (for {
          _ <- server(db)(service => createPublic(service, "team") *> ingest(service))
          id <- server(db, model(OtherModel)) { service =>
            for {
              id <- start(service)
              _ <- finishOne(db, service, id)
              _ <- if (stop == "the write") stoppedAfter(db, "INSERT ON index_documents")(write(service)) else write(service)
              _ <- IO.unlessA(stop == "the write")(
                IO.whenA(stop == "UPDATE ON search_indexes")(timePasses(db)) *>
                  stoppedAfter(db, stop.replace("vectors_N", s"${db.tableName}_$id"))(service.indexWaiting(50.millis, 50.millis)))
            } yield id
          }
          _ <- server(db, model(OtherModel))(service => finishRebuild(db, service, id) *> settle(db, service) *> modelOfAnySearch(service))
          _ <- IO(info(s"$name, stopped after $stop"))
          _ <- expectConsistent(db)
        } yield ()).handleErrorWith(e => IO.raiseError(new RuntimeException(s"stopped after $stop: ${e.getMessage}", e)))
      }.unsafeRunSync()
    }

  private def modelOfAnySearch(service: RAGService): IO[Unit] = service.search("moon tides sun", Some(3)).map(_.results.head.content shouldBe texts("ocean")).void

  // ------------------------------------------------------------ providers that are down

  "An outage of the new provider" should "hold up neither writes nor what waits in the active index, and the other way round" in withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    (server(db)(ingest(_)) *> server(db, model(OtherModel), embeddings) { service =>
      def waits(id: String) = service.getDocumentRegistry.get(id).map(_.exists(_.waitingSince.isDefined))
      for {
        id <- start(service)
        _ <- IO { embeddings.failingModel = _ == OtherModel }
        _ <- working(service)(for {
          _ <- until(index(service, id).map(_.failed > 0))
          added <- service.ingestDocument("Rye bread rises slowly.", "rye")
          _ <- IO(added.indexed shouldBe true)
          // Written while its provider is down for a moment
          _ <- IO { embeddings.failingModel = _ => true }
          late <- service.ingestDocument("Rice grows in water.", "rice")
          _ <- IO(late.indexed shouldBe false)
          _ <- IO { embeddings.failingModel = _ == OtherModel }
          _ <- timePasses(db) *> until(waits("rice").map(!_))
          shown <- index(service, id)
          _ <- IO {
            shown.failures.map(_.error).toSet shouldBe Set("EmbeddingError")
            shown.waiting shouldBe 5
          }
          // The other way round: the old one is down, and the new index is filled all the same, but for the switch
          _ <- IO { embeddings.failingModel = _ == Model }
          late <- service.ingestDocument("Oats are eaten for breakfast.", "oats")
          _ <- IO(late.indexed shouldBe false)
          _ <- timePasses(db) *> until(states(service).map(_.contains(id -> IndexRecord.Active)))
          // Now the retired one is the one that is down
          again <- service.ingestDocument("Maize was first grown in Mexico.", "maize")
          _ <- IO(again.indexed shouldBe true)
          _ <- waits("oats").map(_ shouldBe false)
          _ <- until(index(service, 1).map(_.waiting == 2))
          _ <- IO { embeddings.failingModel = _ => false }
        } yield ())
        _ <- settle(db, service) *> expectConsistent(db)
      } yield succeed
    }).unsafeRunSync()
  }

  // ------------------------------------------------------------ what administrators do

  "A rebuild" should "be paused, resumed after a restart, and cancelled" in withContainers { pg =>
    val db = freshDatabase(pg)
    def tables = rows(db, s"SELECT tablename FROM pg_tables WHERE tablename LIKE '${db.tableName}%' ORDER BY 1")
    (for {
      _ <- server(db)(ingest(_))
      id <- server(db, model(OtherModel)) { service =>
        for {
          id <- start(service)
          paused <- service.indexes.flatMap(_.pause(id, paused = true))
          _ <- IO(paused.paused shouldBe true)
          _ <- working(service)(IO.sleep(500.millis) *> service.ingestDocument("Rye bread rises slowly.", "rye"))
          _ <- index(service, id).map(i => (i.state, i.paused, i.done, i.waiting) shouldBe (IndexRecord.Building, true, 0, 4))
        } yield id
      }
      second <- server(db, model(OtherModel)) { service =>
        for {
          _ <- index(service, id).map(_.paused shouldBe true)
          _ <- finishOne(db, service, id)
          _ <- index(service, id).map(i => (i.done, i.waiting) shouldBe (4, 1))
          _ <- tables.map(_ shouldBe List(db.tableName, s"${db.tableName}_$id"))
          _ <- remove(service, id)
          _ <- tables.map(_ shouldBe List(db.tableName))
          left <- rows(db, s"SELECT 'left' FROM index_documents WHERE index_id = $id UNION ALL SELECT 'left' FROM index_chunks WHERE index_id = $id")
          _ <- IO(left shouldBe Nil)
          missing <- remove(service, id).attempt
          _ <- IO(missing.left.map(_.getClass) shouldBe Left(classOf[NotFoundError]))
          _ <- modelOfSearch(service).map(_ shouldBe Model)
          second <- start(service)
          _ <- finishRebuild(db, service, second) *> settle(db, service) *> expectConsistent(db)
          _ <- modelOfSearch(service).map(_ shouldBe OtherModel)
        } yield second
      }
    } yield second should be > id).unsafeRunSync()
  }

  it should "be cancelled while it is being filled" in withContainers { pg =>
    val db = freshDatabase(pg)
    server(db) { service =>
      (1 to 40).toList.traverse_(n => service.ingestDocument(s"Dam number $n gives electricity.", s"dam-$n")) *>
        working(service)((1 to 5).toList.traverse_ { _ =>
          for {
            id <- start(service)
            _ <- until(index(service, id).map(_.done > 0)) *> remove(service, id)
            _ <- states(service).map(_ shouldBe Seq(1 -> IndexRecord.Active))
            added <- service.ingestDocument("Rye bread rises slowly.", "rye")
            _ <- IO(added.indexed shouldBe true)
          } yield ()
        }) *> settle(db, service) *> expectConsistent(db)
    }.unsafeRunSync()
  }

  it should "report a document that the new provider refuses, and switch without it only if told to" in withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    (server(db)(ingest(_)) *> server(db, model(OtherModel), embeddings) { service =>
      for {
        _ <- IO { embeddings.failingStatus = Some("400"); embeddings.failingOn = _.contains("queen") }
        id <- start(service)
        _ <- working(service)(until(index(service, id).map(i => i.done == 2 && i.failed == 1)) *> IO.sleep(300.millis))
        shown <- index(service, id)
        _ <- IO {
          (shown.state, shown.waiting) shouldBe (IndexRecord.Building, 1)
          shown.failures.map(_.documentId) shouldBe Seq("chess")
          shown.failures.head.error should include("400")
        }
        scraped <- { val metrics = new AppMetrics; metrics.refresh(service) *> metrics.scrape }
        _ <- IO(scraped should (include("ragbox_index_documents{state=\"building\",status=\"failed\"} 1.0") and
          include("ragbox_index_documents{state=\"building\",status=\"done\"} 2.0") and include("ragbox_index_documents{state=\"active\",status=\"done\"} 3.0")))
        refused <- activate(service, id).attempt
        _ <- IO(refused.left.map(_.getMessage).swap.toOption.get should (include("1 documents") and include("chess") and include("evenIfIncomplete")))
        switched <- activate(service, id, evenIfIncomplete = true)
        _ <- IO((switched.state, switched.waiting) shouldBe (IndexRecord.Active, 1))
        _ <- modelOfSearch(service).map(_ shouldBe OtherModel)
        _ <- states(service).map(_ shouldBe Seq(1 -> IndexRecord.Retired, id -> IndexRecord.Active))
        waiting <- service.getDocumentRegistry.get("chess")
        _ <- IO((waiting.get.waitingSince.isDefined, waiting.get.chunkCount) shouldBe (true, 0))
        // Back, and there again
        _ <- activate(service, 1) *> modelOfSearch(service).map(_ shouldBe Model)
        _ <- IO { embeddings.failingOn = _ => false }
        _ <- settle(db, service) *> activate(service, id) *> expectConsistent(db)
        counts <- rows(db, "SELECT DISTINCT chunk_count FROM document_registry")
      } yield counts shouldBe List("1")
    }).unsafeRunSync()
  }

  it should "need to be told to go on without documents that have no stored text, and name them" in withContainers { pg =>
    val db = freshDatabase(pg)
    (server(db)(ingest(_)) *> execute(db, "UPDATE document_registry SET full_text = NULL, text_hash = NULL WHERE document_id IN ('chess', 'ocean')") *>
      server(db, model(OtherModel)) { service =>
        for {
          estimate <- service.indexes.flatMap(_.estimate)
          _ <- IO((estimate.documents, estimate.documentsWithoutText, estimate.withoutTextExamples) shouldBe (1, 2, Seq("chess", "ocean")))
          refused <- start(service).attempt
          _ <- IO(refused.left.map(_.getMessage).swap.toOption.get should (include("2 documents") and include("chess, ocean") and include("acceptMissingDocuments")))
          _ <- states(service).map(_ should have size 1)
          id <- start(service, acceptMissing = true)
          _ <- finishRebuild(db, service, id)
          _ <- index(service, id).map(i => (i.done, i.waiting, i.withoutText) shouldBe (1, 0, 2))
          found <- service.search("queen moves", Some(3))
          _ <- IO(found.results.map(_.content) shouldBe Seq(texts("bread")))
          // Sent again, they are in both
          _ <- service.upsertWithPermissions("default", "chess", texts("chess")) *> service.upsertWithPermissions("default", "ocean", texts("ocean"))
          _ <- settle(db, service) *> expectConsistent(db)
          _ <- index(service, id).map(i => (i.done, i.withoutText) shouldBe (3, 0))
        } yield succeed
      }).unsafeRunSync()
  }

  it should "leave the old index up to date until it is removed, for a way back" in withContainers { pg =>
    val db = freshDatabase(pg)
    val everyWrite = (s: RAGService) => writes.traverse_ { case (_, write) => write(s) *> s.upsertWithPermissions("default", "bread", texts("bread")) }
    (server(db)(s => createPublic(s, "team") *> ingest(s)) *> server(db, model(LongModel)) { service =>
      for {
        id <- start(service)
        _ <- finishRebuild(db, service, id)
        _ <- everyWrite(service) *> settle(db, service) *> expectConsistent(db)
        _ <- modelOfSearch(service).map(_ shouldBe LongModel)
        back <- activate(service, 1)
        _ <- IO(back.index.warnings.mkString should include("POST /api/v1/index/rebuild"))
        _ <- modelOfSearch(service).map(_ shouldBe Model)
        _ <- everyWrite(service) *> settle(db, service) *> expectConsistent(db)
        _ <- activate(service, id) *> modelOfSearch(service).map(_ shouldBe LongModel)
        // Another server may still search it
        tooEarly <- List(remove(service, 1), remove(service, id)).traverse(_.attempt)
        _ <- IO(tooEarly.map(_.left.map(_.getClass)) shouldBe List.fill(2)(Left(classOf[ConflictError])))
        _ <- minutePasses(db) *> remove(service, 1) *> remove(service, id).attempt.map(_.isLeft shouldBe true)
        _ <- everyWrite(service) *> service.deleteDocument("ocean") *> settle(db, service) *> expectConsistent(db)
      } yield id
    }.flatMap(id => server(db, model(LongModel)) { service =>
      // The first index is gone, and the server starts with the other
      for {
        _ <- states(service).map(_ shouldBe Seq(id -> IndexRecord.Active))
        _ <- modelOfSearch(service).map(_ shouldBe LongModel)
        _ <- service.ingestDocument(texts("ocean"), "ocean")
        next <- start(service)
        _ <- finishRebuild(db, service, next) *> settle(db, service) *> expectConsistent(db)
        _ <- rows(db, s"SELECT table_name FROM search_indexes WHERE id = $next").map(_ shouldBe List(s"${db.tableName}_$next"))
      } yield succeed
    })).unsafeRunSync()
  }

  it should "not hold up searches while the rows of the old index are deleted" in withContainers { pg =>
    val db = freshDatabase(pg)
    (server(db)(ingest(_)) *> server(db, model(OtherModel)) { service =>
      for {
        id <- start(service)
        _ <- finishRebuild(db, service, id)
        _ <- List("index_chunks", "search_indexes").traverse_ { table =>
          minutePasses(db) *> heldAfter(db, s"DELETE ON $table")(remove(service, 1).attempt)(_ =>
            modelOfSearch(service).start.flatMap(_.joinWithNever.timeout(10.seconds)).map(_ shouldBe OtherModel) <*
              // The first time it is refused, so that nothing is removed
              IO.whenA(table == "index_chunks")(execute(db, "UPDATE search_indexes SET state_since = now() WHERE id = 1"))
          ) *> states(service).map(_ shouldBe (if (table == "index_chunks") Seq(1 -> IndexRecord.Retired, id -> IndexRecord.Active) else Seq(id -> IndexRecord.Active))) *>
            settle(db, service) *> expectConsistent(db)
        }
        left <- rows(db, "SELECT 'left' FROM index_documents WHERE index_id = 1 UNION ALL SELECT 'left' FROM index_chunks WHERE index_id = 1")
      } yield left shouldBe Nil
    }).unsafeRunSync()
  }

  it should "go on while requests write to the active index" in withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    val slow = new CountDownLatch(1)
    embeddings.failingOn = text => { if (text.contains("Rye")) slow.await(); false }
    (server(db)(ingest(_)) *> server(db, model(OtherModel), embeddings) { service =>
      for {
        id <- start(service)
        writing <- service.ingestDocument("Rye bread rises slowly.", "slow").start // An id that shares no queue of DocumentLock with the others
        _ <- (until(service.getDocumentRegistry.contains("slow")) *> working(service)(until(index(service, id).map(_.done == 3)) *> IO(slow.countDown()))).guarantee(IO(slow.countDown()))
        added <- writing.joinWithNever
        _ <- IO(added.indexed shouldBe true)
        _ <- finishRebuild(db, service, id) *> settle(db, service) *> expectConsistent(db)
      } yield succeed
    }).unsafeRunSync()
  }

  it should "work when only the chunking changed, and count the new chunks after the switch" in withContainers { pg =>
    val db = freshDatabase(pg)
    val long = "Rye bread with flour and sourdough. " * 30
    def chunking(size: Int)(config: AppConfig) = config.copy(rag = config.rag.copy(chunking = ChunkingSettings("simple", size, 0)))
    (server(db, chunking(500))(_.ingestDocument(long, "long")) *> server(db, chunking(200)) { service =>
      for {
        estimate <- service.indexes.flatMap(_.estimate)
        _ <- IO((estimate.chunks, estimate.characters, estimate.embeddingCalls, estimate.address) shouldBe (6, long.length, 1, FakeEmbeddings.DefaultUrl))
        id <- start(service)
        count = service.getDocumentRegistry.get("long").map(_.get.chunkCount)
        _ <- count.map(_ shouldBe 3)
        _ <- finishRebuild(db, service, id)
        _ <- count.map(_ shouldBe 6)
        stats <- service.getStats
        chunks <- service.getDocumentChunks("long")
        _ <- IO((stats.chunkCount, stats.vectorCount, chunks.get.chunks.size) shouldBe (6, 6, 6))
        _ <- service.indexInfo.map(_.get.warnings shouldBe Nil)
      } yield succeed
    }).unsafeRunSync()
  }

  it should "be started once by two servers at the same time" in withContainers { pg =>
    val db = freshDatabase(pg)
    server(db)(ingest(_)).flatMap(_ => ragService(db).both(ragService(db)).use { case (one, two) =>
      for {
        started <- List(one, two, one, two).parTraverse(start(_).attempt)
        _ <- IO((started.count(_.isRight), started.flatMap(_.left.toOption).map(_.getClass).toSet) shouldBe (1, Set(classOf[ConflictError])))
        tables <- rows(db, s"SELECT tablename FROM pg_tables WHERE tablename LIKE '${db.tableName}%'")
        _ <- IO(tables should have size 2)
        id = started.collectFirst { case Right(id) => id }.get
        _ <- working(two)(finishRebuild(db, one, id)) *> settle(db, one) *> expectConsistent(db)
      } yield succeed
    }).unsafeRunSync()
  }

  it should "not start if the configured provider cannot be used" in withContainers { pg =>
    val db = freshDatabase(pg)
    (server(db)(ingest(_)) *> server(db, config => config.copy(embedding = EmbeddingConfig("keyed", OtherModel, None))) { service =>
      (start(service).attempt, service.indexes.flatMap(_.estimate).attempt).mapN { (started, estimated) =>
        Seq(started, estimated).foreach(_.left.map(_.getClass) shouldBe Left(classOf[InvalidRequestError]))
      } *> states(service).map(_ should have size 1)
    }).unsafeRunSync()
  }

  it should "not start if the documents would go elsewhere than the estimate said" in withContainers { pg =>
    val db = freshDatabase(pg)
    val url = "https://user:s3cret@gateway.internal/v1?key=s3cret"
    (server(db)(ingest(_)) *> server(db, model(OtherModel) andThen (c => c.copy(embedding = c.embedding.copy(baseUrl = Some(url))))) { service =>
      service.indexes.flatMap { indexes =>
        for {
          said <- indexes.estimate
          (provider, address, name) = (Some(said.embeddingProvider), Some(said.address), Some(said.embeddingModel))
          refused <- List(
            (Some("other"), address, name), (provider, Some("https://user:hidden@other.internal"), name), (provider, address, Some(Model)), (None, None, Some(Model))
          ).traverse { case (p, a, m) => indexes.start(false, p, a, m).attempt }
          _ <- states(service).map(_ should have size 1)
          _ <- indexes.start(false, provider, address, name)
          _ <- states(service).map(_ should have size 2)
        } yield refused.foreach { answer =>
          val error = answer.left.toOption.get
          error shouldBe a[ConflictError]
          error.getMessage should include(s"to ${said.embeddingProvider} at https://gateway.internal, for the model $OtherModel")
          error.getMessage should not include "s3cret"
          error.getMessage should not include "other.internal"
        }
      }
    }).unsafeRunSync()
  }

  it should "tell apart URLs that are shown alike, without revealing them" in withContainers { pg =>
    val db = freshDatabase(pg)
    def at(secret: String): AppConfig => AppConfig = model(OtherModel) andThen (c =>
      c.copy(embedding = c.embedding.copy(baseUrl = Some(s"https://gateway.internal/v1?key=$secret"))))
    def estimate(secret: String) = server(db, at(secret))(_.indexes.flatMap(_.estimate))
    LogCapture.of("org.llm4s.ragbox").use(log => for {
      _ <- server(db)(ingest(_))
      first <- estimate("first-secret")
      second <- estimate("second-secret")
      again <- estimate("first-secret")
      _ <- IO {
        second.address shouldBe first.address
        second.destination should not be first.destination
        again.destination shouldBe first.destination
        first.toString should not include "first-secret"
      }
      _ <- server(db, at("second-secret")) { service =>
        service.indexes.flatMap(_.start(false, destination = Some(first.destination)).attempt).flatMap { refused =>
          states(service).map { now =>
            now should have size 1
            val error = refused.left.toOption.get
            error shouldBe a[ConflictError]
            error.getMessage should not include "-secret"
          }
        }
      }
      _ <- server(db, at("first-secret"))(service =>
        service.indexes.flatMap(_.start(false, destination = Some(first.destination))) *> states(service).map(_ should have size 2))
      messages <- log.messages
      _ <- IO(messages.filter(m => m.contains("first-secret") || m.contains("second-secret")) shouldBe Nil)
    } yield ()).unsafeRunSync()
  }

  "The estimate" should "name the address without what can be secret in it" in withContainers { pg =>
    val db = freshDatabase(pg)
    Seq(
      "https://user:s3cret@gateway.internal:8443/v1?key=s3cret" -> "https://gateway.internal:8443", "https://user:s3cret/x@gateway.internal/v1" -> "an unknown address",
      "https://gateway.internal/v1" -> "https://gateway.internal/v1"
    ).toList.traverse_ { case (url, shown) =>
      server(db, config => config.copy(embedding = config.embedding.copy(baseUrl = Some(url))))(_.indexes.flatMap(_.estimate).map(_.address shouldBe shown))
    }.unsafeRunSync()
  }

  "A rebuilt index" should "say while the old index stays which provider gets every text besides the configured one" in withContainers { pg =>
    val db = freshDatabase(pg)
    def withKey(config: AppConfig) = config.copy(apiKeys = ApiKeysConfig.of("keyed" -> Some(Secret("very-secret"))))
    val old = (config: AppConfig) => withKey(config.copy(embedding = EmbeddingConfig("keyed", Model, None)))
    (server(db, old)(ingest(_)) *> server(db, model(OtherModel) andThen withKey) { service =>
      for {
        id <- start(service)
        _ <- finishRebuild(db, service, id)
        _ <- service.indexInfo.map(_.get.warnings.mkString should (include("STILL SENT to keyed at") and include("DELETE /api/v1/index/1")))
        _ <- minutePasses(db) *> remove(service, 1)
        _ <- service.indexInfo.map(_.get.warnings shouldBe Nil)
      } yield succeed
    }).unsafeRunSync()
  }

  "A collection, and everything," should "be deleted while there are two indexes" in withContainers { pg =>
    val db = freshDatabase(pg)
    (server(db)(service => createPublic(service, "team") *> ingest(service) *>
      service.upsertWithPermissions("team", "moved", "Barley is brewed.") *> service.upsertWithPermissions("team", "deleted", "Hops are bitter.")) *>
      server(db, model(OtherModel)) { service =>
        val routes = CollectionPermissionRoutes.routes(
          service.collections, service.principals, service.getDocumentRegistry.countByCollection, service.clearLeftovers).asPrincipal(TestAuth.Admin).orNotFound
        def delete = routes.run(Request[IO](Method.DELETE, Uri.unsafeFromString("/api/v1/collections/team"))).map(_.status)
        for {
          id <- start(service)
          _ <- finishOne(db, service, id)
          refused <- delete
          _ <- IO(refused shouldBe Status.BadRequest)
          // No server has caught up yet
          _ <- service.upsertWithPermissions("default", "moved", "Barley is brewed.") *> service.deleteDocument("deleted")
          deleted <- delete
          _ <- IO(deleted shouldBe Status.NoContent)
          _ <- execute(db, s"DELETE FROM index_documents WHERE document_id = 'no such document'")
          _ <- finishRebuild(db, service, id) *> settle(db, service) *> expectConsistent(db)
          _ <- service.clearAll *> expectConsistent(db)
          _ <- rows(db, "SELECT document_id FROM index_documents UNION ALL SELECT document_id FROM index_chunks").map(_ shouldBe Nil)
          _ <- ingest(service) *> settle(db, service) *> expectConsistent(db)
        } yield succeed
      }).unsafeRunSync()
  }

  // ------------------------------------------------------------ servers of the version before

  "A server of an earlier version" should "do no harm during a rebuild and after the switch: the others notice what it writes" in withContainers { pg =>
    val db = freshDatabase(pg)
    // As in PgDocumentRegistry at 2e823a6 and 844fea5, with values for the parameters
    def store(id: String, text: String, columns: String, value: String, conflict: String) =
      s"""WITH stored AS (INSERT INTO document_registry (document_id, content_hash, chunk_count, metadata, full_text, text_hash, revision)
         |VALUES ('$id', '$text', 0, '{}', '$text', '$text', nextval('document_revision_seq'))
         |ON CONFLICT (document_id) DO UPDATE SET content_hash = EXCLUDED.content_hash, full_text = EXCLUDED.full_text, text_hash = EXCLUDED.text_hash, revision = EXCLUDED.revision
         |RETURNING document_id, revision)
         |INSERT INTO document_index AS i (${columns}document_id, indexed_revision, waiting_since, next_attempt_at)
         |SELECT ${value}document_id, (SELECT 0 FROM document_registry r WHERE r.document_id = stored.document_id), now(), now() FROM stored
         |ON CONFLICT ($conflict) DO UPDATE SET indexed_revision = i.indexed_revision, waiting_since = COALESCE(i.waiting_since, now()),
         |    next_attempt_at = EXCLUDED.next_attempt_at, attempts = 0, last_error = NULL""".stripMargin
    def remove(id: String) =
      s"""WITH deleted AS (DELETE FROM document_registry WHERE document_id = '$id' RETURNING document_id)
         |INSERT INTO document_index AS i (document_id, waiting_since, next_attempt_at) VALUES ('$id', now(), now())
         |ON CONFLICT (document_id) DO UPDATE SET indexed_revision = NULL, waiting_since = COALESCE(i.waiting_since, now()), next_attempt_at = now(), last_error = NULL""".stripMargin
    val chunk = "INSERT INTO chunk_registry (document_id, chunk_index, content, content_length) VALUES ('bread', 0, 'x', 1)"
    def olderWrites(n: Int) =
      execute(db, store("bread", s"First $n", "", "", "document_id")) *> execute(db, store("bread", s"Second $n", "index_id, ", "1, ", "index_id, document_id")) *>
        execute(db, store(s"added-$n", s"Added $n", "index_id, ", "1, ", "index_id, document_id")) *> execute(db, remove("chess")) *>
        execute(db, s"DELETE FROM chunk_registry WHERE document_id = 'bread'; $chunk")
    (server(db)(ingest(_)) *> server(db, model(OtherModel)) { service =>
      for {
        id <- start(service)
        _ <- finishOne(db, service, id) *> olderWrites(1)
        _ <- index(service, id).map(_.waiting shouldBe 4)
        _ <- finishRebuild(db, service, id) *> settle(db, service) *> expectConsistent(db)
        _ <- service.ingestDocument(texts("chess"), "chess") *> olderWrites(2)
        waiting <- service.getDocumentRegistry.backlog()
        _ <- IO(waiting.waiting shouldBe 3)
        _ <- settle(db, service) *> expectConsistent(db)
      } yield succeed
    }).unsafeRunSync()
  }
}
