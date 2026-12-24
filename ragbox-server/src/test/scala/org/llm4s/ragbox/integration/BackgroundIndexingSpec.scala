package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.implicits._
import org.llm4s.error.RateLimitError
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.config.{AppConfig, DatabaseConfig}
import org.llm4s.ragbox.ingestion.{DirectorySourceConfig, IngestionConfig, IngestionService}
import org.llm4s.ragbox.registry.DocumentEntry
import org.llm4s.ragbox.routes.{IndexRoutes, IngestionRoutes}
import org.llm4s.ragbox.service.{DocumentIngestion, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, PgVectorFixture, TestAuth}
import org.llm4s.ragbox.testkit.TestAuth.*
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using

/** Sources only store their documents; the servers index them in the background, several at once (issue #175). */
class BackgroundIndexingSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val question = "electricity"

  /** Holds up the embedding of the texts it matches, and records them in the order in which they come. */
  private final class Gate(embeddings: FakeEmbeddings, holds: String => Boolean) {
    private val opened = new CountDownLatch(1)
    private val now = new AtomicInteger
    private val most = new AtomicInteger
    private val texts = new ConcurrentLinkedQueue[String]
    embeddings.failingOn = text => {
      if (holds(text)) {
        texts.add(text)
        most.accumulateAndGet(now.incrementAndGet(), math.max(_, _))
        try opened.await() finally now.decrementAndGet()
      }
      false
    }
    def held: Int = now.get
    def mostHeld: Int = most.get
    def seen: List[String] = texts.asScala.toList
    def open: IO[Unit] = IO(opened.countDown())
  }

  private final case class Fixture(service: RAGService, embeddings: FakeEmbeddings, db: DatabaseConfig) {
    def execute(sql: String): IO[Unit] = connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void)

    def rows(sql: String): IO[List[String]] = connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      val rs = stmt.executeQuery(sql)
      Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
    }))

    /** As a source's run does. */
    def store(id: String, text: String, metadata: (String, String)*): IO[Unit] =
      service.upsertSourceDocument("source", id, text, metadata.toMap).map(_.indexed shouldBe false).void

    def dams(count: Int): IO[Unit] = (1 to count).toList.traverse_(n => store(s"dam-$n", s"Dam $n gives electricity."))

    def entry(id: String): IO[Option[DocumentEntry]] = service.getDocumentRegistry.get(id)

    def waiting: IO[Int] = service.getDocumentRegistry.backlog().map(_.waiting)

    def found(pattern: String = "*"): IO[Set[String]] =
      service.searchWithPermissions(question, UserAuthorization.Anonymous, pattern, Some(100)).map(_.results.map(_.content).toSet)

    def call(principal: Principal, method: Method, path: String, body: Option[Json] = None): IO[(Status, Json)] =
      answer(IndexRoutes.routes(service), principal, method, path, body)
  }

  private def answer(routes: AuthedRoutes[Principal, IO], principal: Principal, method: Method, path: String, body: Option[Json] = None): IO[(Status, Json)] = {
    val request = Request[IO](method, Uri.unsafeFromString(path))
    routes.asPrincipal(principal).orNotFound.run(body.fold(request)(request.withEntity(_)))
      .flatMap(r => r.as[String].map(text => r.status -> io.circe.parser.parse(text).getOrElse(Json.Null)))
  }

  private def withFixture(concurrent: Int = 4)(test: Fixture => IO[Any]): Unit = withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    def configure(config: AppConfig) = config.copy(documents = config.documents.copy(maxConcurrentIndexing = concurrent))
    ragService(db, embeddings, configure = configure)
      .use(service => createPublic(service, "team", "other") *> test(Fixture(service, embeddings, db)))
      .void.timeoutAndForget(2.minutes).unsafeRunSync()
  }

  private def working[A](service: RAGService, pause: FiniteDuration = 50.millis)(during: IO[A]): IO[A] =
    service.indexWaiting(poll = 50.millis, pause = pause).background.surround(during)

  private def until(condition: IO[Boolean]): IO[Unit] = (IO.sleep(20.millis) *> condition).iterateUntil(identity).timeout(60.seconds).void

  // ------------------------------------------------------------ several at once

  "A server" should "index several documents at once, up to the limit, while searches and changes through the API go on" in withFixture(concurrent = 3) { f =>
    val gate = Gate(f.embeddings, _.startsWith("Dam"))
    for {
      _ <- f.dams(8)
      _ <- working(f.service)(for {
        _ <- until(IO(gate.held == 3))
        direct <- f.service.ingestDocument("Wind gives electricity.", "wind")
        _ <- IO(direct.indexed shouldBe true)
        _ <- f.found().map(_ shouldBe Set("Wind gives electricity."))
        // Not even their own locks are held meanwhile
        locks <- f.rows("SELECT 'lock' FROM pg_locks WHERE locktype = 'advisory'")
        _ <- IO(locks shouldBe Nil)
        _ <- IO(gate.held shouldBe 3)
        _ <- gate.open *> until(f.waiting.map(_ == 0))
      } yield ())
      found <- f.found()
    } yield {
      found should have size 9
      gate.mostHeld shouldBe 3
      gate.seen should have size 8
    }
  }

  "Two servers" should "never embed the same document at the same time, nor one that a request is indexing" in withFixture() { f =>
    val gate = Gate(f.embeddings, _.startsWith("Dam"))
    ragService(f.db, f.embeddings).use { other =>
      for {
        request <- f.service.ingestDocument("Dam 0 gives electricity.", "dam-0").start
        _ <- until(IO(gate.held == 1))
        _ <- f.dams(5)
        _ <- working(f.service)(working(other)(for {
          _ <- until(IO(gate.held == 6))
          // The same text again, while a server embeds it
          again <- f.service.upsertWithPermissions("default", "dam-1", "Dam 1 gives electricity.")
          _ <- IO((again.action, again.indexed, again.message) shouldBe ("unchanged", false, DocumentIngestion.IndexedLater))
          // Time for a server to take what it should not
          _ <- IO.sleep(500.millis)
          _ <- gate.open *> until(f.waiting.map(_ == 0)) *> request.joinWithNever
        } yield ()))
      } yield gate.seen.sorted shouldBe (0 to 5).map(n => s"Dam $n gives electricity.")
    }
  }

  "A server that works on a document for long" should "keep others from taking it" in withFixture() { f =>
    val gate = Gate(f.embeddings, _.startsWith("Dam"))
    val claimedFor = f.rows("SELECT extract(epoch FROM next_attempt_at - now()) FROM document_index").map(_.head.toDouble)
    for {
      _ <- f.dams(1)
      _ <- working(f.service)(for {
        _ <- until(IO(gate.held == 1))
        first <- f.rows("SELECT next_attempt_at::text FROM document_index")
        _ <- until(f.rows("SELECT next_attempt_at::text FROM document_index").map(_ != first))
        _ <- claimedFor.map(_ should be > 100.0)
        _ <- gate.open *> until(f.waiting.map(_ == 0))
      } yield ())
    } yield gate.seen should have size 1
  }

  // ------------------------------------------------------------ changes meanwhile

  "A change or delete while an older version is embedded" should "not wait for it, and win" in withFixture() { f =>
    val gate = Gate(f.embeddings, _.startsWith("Dam"))
    for {
      _ <- f.dams(3)
      _ <- working(f.service)(for {
        _ <- until(IO(gate.held == 3))
        changed <- f.service.upsertWithPermissions("default", "dam-1", "Wind gives electricity.").timeout(10.seconds)
        _ <- IO((changed.action, changed.indexed) shouldBe ("updated", true))
        _ <- f.service.deleteDocument("dam-2").timeout(10.seconds)
        _ <- gate.open *> until(IO(gate.held == 0)) *> until(f.waiting.map(_ == 0))
      } yield ())
      ids <- f.service.getDocumentRegistry.listIds()
      vectors <- f.rows(s"SELECT content FROM ${f.db.tableName}")
      failed <- f.rows("SELECT document_id FROM document_index WHERE attempts > 0")
    } yield {
      ids.toSet shouldBe Set("dam-1", "dam-3")
      vectors.toSet shouldBe Set("Wind gives electricity.", "Dam 3 gives electricity.")
      gate.seen should have size 3
      failed shouldBe Nil
    }
  }

  "A failure to embed an older version" should "say nothing about the newer one" in withFixture() { f =>
    val (embedding, goOn) = (new CountDownLatch(1), new CountDownLatch(1))
    val newer = new AtomicInteger
    f.embeddings.failingOn = text => {
      if (text.startsWith("Wind")) newer.incrementAndGet()
      text.startsWith("Dam") && { embedding.countDown(); goOn.await(); true }
    }
    for {
      _ <- f.dams(1)
      _ <- working(f.service)(for {
        _ <- IO.blocking(embedding.await())
        _ <- f.service.upsertWithPermissions("default", "dam-1", "Wind gives electricity.")
        _ <- IO(goOn.countDown())
        // The work goes on after a pause
        _ <- f.store("sun", "Sun gives electricity.") *> until(f.waiting.map(_ == 0))
      } yield ())
      now <- f.entry("dam-1")
      found <- f.found()
    } yield {
      now.map(e => (e.waitingSince, e.indexingError)) shouldBe Some((None, None))
      // Nor is it indexed again
      newer.get shouldBe 1
      found shouldBe Set("Wind gives electricity.", "Sun gives electricity.")
    }
  }

  "A document that is embedded while its empty index gets another model" should "be embedded again with that" in withFixture() { f =>
    val gate = Gate(f.embeddings, _.startsWith("Dam"))
    val other = FakeEmbeddings()
    def model = f.rows("SELECT embedding_model FROM search_indexes")
    for {
      _ <- f.dams(1)
      _ <- model.map(_ shouldBe List(FakeEmbeddings.Model))
      _ <- working(f.service)(for {
        _ <- until(IO(gate.held == 1))
        _ <- ragService(f.db, other, configure = c => c.copy(embedding = c.embedding.copy(model = FakeEmbeddings.OtherModel)))
          .use(_.ingestDocument("Wind gives electricity.", "wind"))
        _ <- model.map(_ shouldBe List(FakeEmbeddings.OtherModel))
        _ <- gate.open *> until(IO(gate.held == 0)) *> until(f.rows("SELECT 'failed' FROM document_index WHERE attempts > 0").map(_.nonEmpty))
        _ <- f.execute("UPDATE document_index SET next_attempt_at = now() WHERE waiting_since IS NOT NULL")
        _ <- until(f.waiting.map(_ == 0))
      } yield ())
      vectors <- f.rows(s"SELECT content || '|' || embedding::text FROM ${f.db.tableName}")
    } yield {
      vectors should have size 2
      vectors.foreach { row =>
        val Array(content, vector) = row.split('|')
        val expected = FakeEmbeddings.vectorFor(content, FakeEmbeddings.OtherModel)
        vector.stripPrefix("[").stripSuffix("]").split(',').map(_.toDouble).toSeq.zip(expected).foreach { case (a, e) => a shouldBe e +- 1e-4 }
      }
    }
  }

  // ------------------------------------------------------------ a source's run

  private def directory(texts: (String, String)*): Path = {
    val dir = Files.createTempDirectory("ragbox-background")
    texts.foreach { case (name, text) => Files.writeString(dir.resolve(name), text) }
    dir
  }

  private def ingestion(f: Fixture, dir: Path, metadata: Map[String, String] = Map.empty): IngestionService =
    IngestionService(f.service, IngestionConfig(enabled = true, sources = Seq(DirectorySourceConfig("files", dir.toString, Set("*.txt"), metadata = metadata))))

  "A source's run" should "end once everything is stored, and take documents and access away at once" in withFixture() { f =>
    val dir = directory("a.txt" -> "Dam A gives electricity.", "b.txt" -> "Dam B gives electricity.", "c.txt" -> "Dam C gives electricity.")
    def run(metadata: Map[String, String]) = ingestion(f, dir, metadata).runAll()
      .map(_.map(r => (r.documentsAdded, r.documentsUpdated, r.documentsUnchanged, r.documentsDeleted, r.documentsFailed)))
    val team = Map("collection" -> "team")
    for {
      first <- run(team)
      _ <- IO(first shouldBe Seq((3, 0, 0, 0, 0)))
      nothingYet <- f.found()
      _ <- IO((nothingYet, f.embeddings.embeddedCount) shouldBe (Set(), 1)) // the question
      _ <- finishWaiting(f.service)
      _ <- f.found("team").map(_ should have size 3)

      // From here on nothing is indexed: the old text is found until the new one is, the deleted one is not
      _ <- IO { Files.delete(dir.resolve("a.txt")); Files.writeString(dir.resolve("b.txt"), "Wind B gives electricity.") }
      second <- run(team)
      _ <- IO(second shouldBe Seq((0, 1, 1, 1, 0)))
      _ <- f.found("team").map(_ shouldBe Set("Dam B gives electricity.", "Dam C gives electricity."))

      // Who may read "team" may not read these any more, and not even their vectors are left
      third <- run(Map("collection" -> "other"))
      _ <- IO(third shouldBe Seq((0, 2, 0, 0, 0)))
      _ <- f.found().map(_ shouldBe Set())
      _ <- f.rows(s"SELECT content FROM ${f.db.tableName}").map(_ shouldBe Nil)
      _ <- finishWaiting(f.service)
      moved <- f.found("other")
    } yield moved shouldBe Set("Wind B gives electricity.", "Dam C gives electricity.")
  }

  it should "say how many of its documents wait and failed, and let administrators try these again" in withFixture() { f =>
    val dir = directory("a.txt" -> "Dam A gives electricity.", "b.txt" -> "Dam B gives electricity.", "c.txt" -> "Wind gives electricity.")
    val service = ingestion(f, dir)
    def source: IO[(Int, Int)] = answer(IngestionRoutes.routes(service), TestAuth.Admin, Method.GET, "/api/v1/ingest/sources").map { case (_, body) =>
      val source = body.hcursor.downN(0)
      (source.get[Int]("documentsWaiting"), source.get[Int]("documentsFailed")).mapN((_, _)).fold(throw _, identity)
    }
    def failures(body: Json) = body.hcursor.downField("failures").as[List[Json]].fold(throw _, identity).map(_.hcursor)
    def retry(body: Json, as: Principal = TestAuth.Admin, index: Int = 1) = f.call(as, Method.POST, s"/api/v1/index/$index/retry", Some(body))
    for {
      _ <- service.runAll()
      _ <- source.map(_ shouldBe (3, 0))
      _ <- IO { f.embeddings.failingStatus = Some("400"); f.embeddings.failingOn = _.startsWith("Dam") }
      _ <- working(f.service)(until(source.map(_ == (2, 2))))

      shown <- f.call(TestAuth.Admin, Method.GET, "/api/v1/index").map(r => failures(r._2.hcursor.downField("indexes").downN(0).focus.get))
      ids = shown.map(_.get[String]("documentId").toOption.get)
      _ <- IO((ids.size, shown.map(_.get[String]("error")).toSet) shouldBe (2, Set(Right("EmbeddingError (400)"))))
      refused <- List(f.call(TestAuth.user("bob"), Method.GET, "/api/v1/index"), retry(Json.obj(), as = TestAuth.user("bob"))).sequence
      _ <- IO(refused.map(_._1).toSet shouldBe Set(Status.Forbidden))
      _ <- IO(refused.map(_._2.noSpaces).foreach(text => ids.foreach(text should not include _)))
      wrong <- List(retry(Json.obj("documentId" -> "wind".asJson)), retry(Json.obj(), index = 99)).sequence
      _ <- IO(wrong.map(_._1) shouldBe List(Status.Conflict, Status.NotFound))

      // Hours early, one and then all
      _ <- IO { f.embeddings.failingOn = _ => false }
      one <- retry(Json.obj("documentId" -> ids.head.asJson))
      _ <- IO((one._1, one._2.hcursor.get[Int]("waiting"), one._2.hcursor.get[Int]("failed")) shouldBe (Status.Ok, Right(2), Right(1)))
      _ <- working(f.service)(until(source.map(_ == (1, 1))))
      all <- retry(Json.obj())
      _ <- IO((all._1, failures(all._2)) shouldBe (Status.Ok, Nil))
      _ <- working(f.service)(until(source.map(_ == (0, 0))))
      found <- f.found()
    } yield found should have size 3
  }

  "Changes through the API that wait" should "come before those of a source's run, which are not held up for good" in withFixture(concurrent = 1) { f =>
    val order = new ConcurrentLinkedQueue[String]
    for {
      _ <- f.dams(20)
      _ <- IO { f.embeddings.failing = true }
      _ <- (1 to 8).toList.traverse_(n => f.service.ingestDocument(s"Wind $n gives electricity.", s"wind-$n"))
      _ <- IO { f.embeddings.failing = false; f.embeddings.failingOn = text => { order.add(text.takeWhile(_ != ' ')); false } }
      _ <- f.execute("UPDATE document_index SET next_attempt_at = now() WHERE attempts > 0")
      _ <- finishWaiting(f.service)
    } yield order.asScala.toList.take(12) shouldBe List("Wind", "Wind", "Wind", "Dam", "Wind", "Wind", "Wind", "Dam", "Wind", "Wind", "Dam", "Dam")
  }

  // ------------------------------------------------------------ rate limits

  "A rate limit" should "delay the work, and count as no failure of a document" in withFixture() { f =>
    def attempts = f.rows("SELECT attempts || ' ' || COALESCE(last_error, '-') FROM document_index").map(_.toSet)
    val calls = new AtomicInteger
    for {
      _ <- f.dams(10)
      _ <- IO { f.embeddings.failingStatus = Some("429"); f.embeddings.failingOn = _ => { calls.incrementAndGet(); true } }
      direct <- f.service.ingestDocument("Wind gives electricity.", "wind")
      _ <- IO(direct.indexed shouldBe false)
      _ <- working(f.service)(until(IO(calls.get >= 8)))
      _ <- attempts.map(_ shouldBe Set("0 -"))
      later <- f.rows("SELECT document_id FROM document_index WHERE next_attempt_at > now() + interval '20 seconds'")
      _ <- IO(later should contain("wind"))
      _ <- IO { f.embeddings.failingOn = _ => false }
      _ <- f.execute("UPDATE document_index SET next_attempt_at = now()")
      _ <- finishWaiting(f.service)
      found <- f.found()
    } yield found should have size 11
  }

  it should "last as long as the provider asks for" in withFixture(concurrent = 2) { f =>
    val calls = new AtomicInteger
    f.embeddings.failingWith = Some(RateLimitError(ProviderId("fake"), 2.seconds))
    f.embeddings.failingOn = _ => { calls.incrementAndGet(); true }
    for {
      _ <- f.dams(10)
      _ <- working(f.service, pause = 1.milli)(until(IO(calls.get >= 1)) *> IO.sleep(1.second) *> IO(calls.get should be <= 2) *>
        // A single one tries whether it is over
        until(IO(calls.get >= 3)))
    } yield calls.get shouldBe 3
  }

  // ------------------------------------------------------------ servers that stop

  "A server that shuts down" should "not wait for the provider, and leave its documents to others at once" in withFixture() { f =>
    val gate = Gate(f.embeddings, _.startsWith("Dam"))
    for {
      _ <- f.dams(6)
      server <- f.service.indexWaiting(poll = 50.millis, pause = 50.millis).start
      _ <- until(IO(gate.held == 4))
      _ <- server.cancel.timeout(10.seconds)
      due <- f.service.getDocumentRegistry.due(1, 10)
      _ <- IO((gate.held, due.size) shouldBe (0, 6))
      _ <- gate.open
      _ <- ragService(f.db, f.embeddings).use(finishWaiting)
      found <- f.found()
    } yield found should have size 6
  }

  "The documents of a killed server" should "be indexed by another one after a while" in withFixture() { f =>
    val registry = f.service.getDocumentRegistry
    for {
      _ <- f.dams(2)
      _ <- registry.claim(1, "dam-1").map(_.isDefined shouldBe true)
      _ <- registry.claim(1, "dam-1").map(_ shouldBe None)
      _ <- working(f.service)(for {
        _ <- until(f.waiting.map(_ == 1))
        _ <- f.entry("dam-1").map(_.flatMap(_.waitingSince).isDefined shouldBe true)
        _ <- f.execute("UPDATE document_index SET next_attempt_at = next_attempt_at - interval '2 minutes', claimed_until = claimed_until - interval '2 minutes' WHERE waiting_since IS NOT NULL")
        _ <- until(f.waiting.map(_ == 0))
      } yield ())
    } yield succeed
  }
}
