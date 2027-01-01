package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.implicits._
import org.http4s.multipart.{Multiparts, Part}
import org.llm4s.error.RateLimitError
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.auth.{Principal, TokenScope}
import org.llm4s.ragbox.config.{AppConfig, DatabaseConfig, DocumentsConfig}
import org.llm4s.ragbox.ingestion.{DirectorySourceConfig, IngestionConfig, IngestionService}
import org.llm4s.ragbox.registry.{DocumentEntry, DocumentRegistry}
import org.llm4s.ragbox.routes.{DocumentRoutes, IndexRoutes, IngestionRoutes}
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

/** Sources, and clients that ask for it, only store their documents; the servers index them in the background, several at once (issue #175). */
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

    def documents(principal: Principal, method: Method, path: String, fields: (String, Json)*): IO[(Status, Json)] =
      answer(DocumentRoutes.routes(service), principal, method, s"/api/v1/documents$path", Option.when(fields.nonEmpty)(Json.obj(fields*)))

    def upload(principal: Principal, query: String, text: String, fields: (String, String)*): IO[(Status, Json)] =
      Multiparts.forSync[IO].flatMap(_.multipart(
        Part.fileData[IO]("file", "file.txt", fs2.Stream.emits(text.getBytes("UTF-8"))) +: fields.map((name, value) => Part.formData[IO](name, value)).toVector
      )).flatMap(m => answer(DocumentRoutes.routes(service), principal,
        Request[IO](Method.POST, Uri.unsafeFromString(s"/api/v1/documents/upload$query")).withEntity(m).withHeaders(m.headers)))
  }

  private def answer(routes: AuthedRoutes[Principal, IO], principal: Principal, method: Method, path: String, body: Option[Json] = None): IO[(Status, Json)] = {
    val request = Request[IO](method, Uri.unsafeFromString(path))
    answer(routes, principal, body.fold(request)(request.withEntity(_)))
  }

  private def answer(routes: AuthedRoutes[Principal, IO], principal: Principal, request: Request[IO]): IO[(Status, Json)] =
    routes.asPrincipal(principal).orNotFound.run(request)
      .flatMap(r => r.as[String].map(text => r.status -> io.circe.parser.parse(text).getOrElse(Json.Null)))

  private def withFixture(concurrent: Int = 4, maxTextMb: Int = DocumentsConfig.DefaultMaxTextMb)(test: Fixture => IO[Any]): Unit = withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    def configure(config: AppConfig) = config.copy(documents = config.documents.copy(maxTextMb = maxTextMb, maxConcurrentIndexing = concurrent))
    ragService(db, embeddings, configure = configure)
      .use(service => createPublic(service, "team", "other") *> test(Fixture(service, embeddings, db)))
      .void.timeoutAndForget(2.minutes).unsafeRunSync()
  }

  private def working[A](service: RAGService, pause: FiniteDuration = 50.millis, extendEvery: FiniteDuration = DocumentRegistry.ClaimedFor / 5)(during: IO[A]): IO[A] =
    service.indexWaiting(poll = 50.millis, pause = pause, extendEvery = extendEvery).background.surround(during)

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

  "An upload with indexLater" should "not wait for synchronous embedding on the same lock stripe" in withFixture() { f =>
    def upsert(id: String, text: String, later: Boolean = false) =
      f.service.upsertWithPermissions("default", id, text, indexLater = later)

    def check(id: String, prepare: IO[Unit], upload: IO[Boolean]): IO[Unit] = {
      // Different advisory lock keys, but one of the 256 local queues is shared.
      val other = Iterator.from(0).map(n => s"other-$id-$n").find(n =>
        n.hashCode != id.hashCode && Math.floorMod(n.hashCode, 256) == Math.floorMod(id.hashCode, 256)).get
      val gate = Gate(f.embeddings, _.startsWith("Dam"))
      prepare *> Resource.make(upload.start)(fiber => gate.open *> fiber.cancel).use { fiber =>
        for {
          _ <- until(IO(gate.held == 1))
          deferred <- upsert(other, "Wind gives electricity.", later = true).timeout(10.seconds)
          _ <- IO(deferred.indexed shouldBe false)
          _ <- IO(gate.held shouldBe 1)
          _ <- f.rows("SELECT 'lock' FROM pg_locks WHERE locktype = 'advisory'").map(_ shouldBe Nil)
          _ <- gate.open
          indexed <- fiber.joinWithNever
          _ <- IO(indexed shouldBe true)
        } yield ()
      }
    }

    for {
      _ <- check("new", IO.unit, f.service.ingestDocument("Dam gives electricity.", "new").map(_.indexed))
      _ <- check("updated", upsert("updated", "Wind gives electricity.").void,
        upsert("updated", "Dam gives electricity.").map(_.indexed))
      _ <- check("waiting", upsert("waiting", "Dam gives electricity.", later = true).void,
        upsert("waiting", "Dam gives electricity.").map(_.indexed))
    } yield ()
  }

  "A synchronous upload that is superseded while embedding" should "not write or retry the older revision" in withFixture() { f =>
    val (embedding, goOn) = (new CountDownLatch(1), new CountDownLatch(1))
    f.embeddings.failingOn = text => text.startsWith("Dam") && {
      embedding.countDown()
      goOn.await()
      true
    }
    val old = f.service.upsertWithPermissions("default", "dam", "Dam gives electricity.")
    Resource.make(old.start)(fiber => IO(goOn.countDown()) *> fiber.cancel).use { fiber =>
      for {
        _ <- IO.interruptible(embedding.await()).timeout(10.seconds)
        updated <- f.service.upsertWithPermissions("team", "dam", "Wind gives electricity.").timeout(10.seconds)
        _ <- IO(updated.indexed shouldBe true)
        _ <- IO(goOn.countDown())
        previous <- fiber.joinWithNever
        _ <- IO(previous.indexed shouldBe false)
        entry <- f.entry("dam")
        _ <- IO(entry.map(e => (e.collection, e.waitingSince, e.indexingError)) shouldBe Some((Some("team"), None, None)))
        _ <- f.rows(s"SELECT content FROM ${f.db.tableName}").map(_ shouldBe List("Wind gives electricity."))
        _ <- f.rows("SELECT document_id FROM document_index WHERE attempts > 0").map(_ shouldBe Nil)
      } yield ()
    }
  }

  "A synchronous embedding overtaken by a delete" should "not recreate the document" in withFixture() { f =>
    val gate = Gate(f.embeddings, _.startsWith("Dam"))
    val request = f.service.ingestDocument("Dam gives electricity.", "dam")
    Resource.make(request.start)(fiber => gate.open *> fiber.cancel).use { fiber =>
      for {
        _ <- until(IO(gate.held == 1))
        _ <- f.service.deleteDocument("dam").timeout(10.seconds)
        _ <- gate.open
        result <- fiber.joinWithNever
        _ <- IO(result.indexed shouldBe false)
        _ <- f.entry("dam").map(_ shouldBe None)
        _ <- f.rows(s"SELECT content FROM ${f.db.tableName}").map(_ shouldBe Nil)
      } yield ()
    }
  }

  "A cancelled synchronous upload" should "release its claim for another server" in withFixture() { f =>
    val gate = Gate(f.embeddings, _.startsWith("Dam"))
    val request = f.service.ingestDocument("Dam gives electricity.", "dam")
    Resource.make(request.start)(fiber => gate.open *> fiber.cancel).use { fiber =>
      for {
        _ <- until(IO(gate.held == 1))
        _ <- fiber.cancel.timeout(10.seconds)
        _ <- gate.open
        due <- f.service.getDocumentRegistry.due(1, 10)
        _ <- IO(due should contain("dam"))
        _ <- working(f.service)(until(f.waiting.map(_ == 0)))
        _ <- f.found().map(_ shouldBe Set("Dam gives electricity."))
      } yield ()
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
      _ <- working(f.service, extendEvery = 200.millis)(for {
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

  // ------------------------------------------------------------ requests that ask for it

  private val (alice, bob) = (TestAuth.user("alice"), TestAuth.user("bob"))

  private def state(answer: (Status, Json)): (Status, Option[String], Option[Boolean], Option[Int]) = {
    val body = answer._2.hcursor
    (answer._1, body.get[String]("action").toOption, body.get[Boolean]("indexed").toOption, body.get[Int]("chunks").toOption)
  }

  "A request with indexLater" should "be answered once the document is stored, at every endpoint, and others only once it is indexed" in withFixture() { f =>
    val gate = Gate(f.embeddings, _.contains("gives"))
    /** The three endpoints that write documents. */
    def write(query: String, name: String): IO[List[(Status, Json)]] = List(
      f.documents(alice, Method.POST, query, "content" -> s"Dam $name gives electricity.".asJson),
      f.documents(alice, Method.PUT, s"/$name$query", "content" -> s"Wind $name gives electricity.".asJson),
      f.upload(alice, query, s"Sun $name gives electricity.")
    ).sequence
    for {
      // Whoever embeds is held up
      answers <- write("?indexLater=true", "a").timeout(20.seconds)
      _ <- IO(answers.map(state) shouldBe List(None, Some("created"), None).map((Status.Accepted, _, Some(false), Some(0))))
      _ <- IO(answers.flatMap(_._2.hcursor.get[String]("message").toOption).toSet shouldBe Set(DocumentIngestion.IndexedLater))
      _ <- IO(gate.seen shouldBe Nil)
      _ <- gate.open
      indexed <- List("", "?indexLater=false").zip(List("b", "c")).flatTraverse(write(_, _))
      _ <- IO(indexed.map(state) shouldBe List.fill(2)(List(None, Some("created"), None)).flatten.map((Status.Created, _, Some(true), Some(1))))
      _ <- f.waiting.map(_ shouldBe 3)
      ids = answers.flatMap(_._2.hcursor.get[String]("documentId").toOption)
      _ <- working(f.service)(ids.traverse_(id => until(f.documents(alice, Method.GET, s"/$id").map(_._2.hcursor.get[Boolean]("indexed") == Right(true)))))
      found <- f.found()
    } yield found should have size 9
  }

  it should "be refused at once, and store nothing, for whatever others are refused" in withFixture(maxTextMb = 1) { f =>
    val text = "content" -> "Dam gives electricity.".asJson
    val tooLong = "a" * (1024 * 1024 + 1)
    val reader = TestAuth.token(Set(TokenScope.DocumentsRead))
    val restricted = TestAuth.token(Set(TokenScope.DocumentsWrite), Some(Set("team")))
    def refused(query: String): IO[List[Status]] = List(
      f.documents(alice, Method.POST, query, "content" -> "".asJson),
      f.documents(alice, Method.POST, query, "content" -> tooLong.asJson),
      f.documents(alice, Method.PUT, s"/new$query", "content" -> tooLong.asJson),
      f.upload(alice, query, tooLong),
      f.documents(TestAuth.Admin, Method.POST, query, text, "collection" -> "none".asJson),
      f.documents(TestAuth.Admin, Method.PUT, s"/new$query", text, "collection" -> "none".asJson),
      f.upload(TestAuth.Admin, query, "Dam", "collection" -> "none"),
      f.documents(reader, Method.POST, query, text),
      f.documents(reader, Method.PUT, s"/new$query", text),
      f.upload(reader, query, "Dam"),
      f.documents(restricted, Method.POST, query, text, "collection" -> "other".asJson),
      f.documents(restricted, Method.PUT, s"/new$query", text, "collection" -> "other".asJson),
      f.upload(restricted, query, "Dam", "collection" -> "other"),
      // Exists, and bob may not read it
      f.documents(bob, Method.PUT, s"/hers$query", text)
    ).traverse(_.map(_._1))
    for {
      _ <- f.documents(alice, Method.PUT, "/hers", text, "readableBy" -> Seq("user:alice").asJson)
      later <- refused("?indexLater=true")
      _ <- IO(later shouldBe List.fill(7)(Status.BadRequest) ++ List.fill(7)(Status.Forbidden))
      _ <- refused("").map(_ shouldBe later)
      unclear <- List(f.documents(alice, Method.POST, "?indexLater=maybe", text), f.documents(alice, Method.PUT, "/new?indexLater=maybe", text),
        f.upload(alice, "?indexLater=maybe", "Dam")).sequence
      _ <- IO(unclear.map(_._1).toSet shouldBe Set(Status.BadRequest))
      ids <- f.service.getDocumentRegistry.listIds()
    } yield ids shouldBe List("hers")
  }

  it should "take access away at once, before the document is indexed" in withFixture() { f =>
    def finds(who: Principal, pattern: String = "*") = f.service.searchAs(who, question, pattern, None).map(_.results.map(_.content).toSet)
    def put(text: String, collection: String, readers: String*) =
      f.documents(TestAuth.Admin, Method.PUT, "/doc?indexLater=true", "content" -> text.asJson, "collection" -> collection.asJson, "readableBy" -> readers.asJson)
        .map(state(_)._1 shouldBe Status.Accepted)
    val vectors = f.rows(s"SELECT content FROM ${f.db.tableName}")
    for {
      _ <- put("Dam gives electricity.", "team", "user:alice", "user:bob") *> finishWaiting(f.service)
      _ <- (finds(alice), finds(bob)).tupled.map(_ shouldBe (Set("Dam gives electricity."), Set("Dam gives electricity.")))
      // From here on nothing is indexed until the end
      _ <- put("Wind gives electricity.", "team", "user:alice")
      _ <- (finds(bob), vectors, f.documents(bob, Method.GET, "/doc").map(_._1)).tupled.map(_ shouldBe (Set(), Nil, Status.NotFound))
      _ <- finishWaiting(f.service) *> finds(alice, "team").map(_ shouldBe Set("Wind gives electricity."))
      _ <- put("Wind gives electricity.", "other", "user:alice")
      _ <- (finds(alice, "team"), vectors).tupled.map(_ shouldBe (Set(), Nil))
      _ <- finishWaiting(f.service)
      moved <- finds(alice, "other")
    } yield moved shouldBe Set("Wind gives electricity.")
  }

  it should "let whoever may read the document see whether it is indexed, and nobody else that it exists" in withFixture() { f =>
    def shown(who: Principal) = f.documents(who, Method.GET, "/doc").map { case (status, body) =>
      val fields = body.hcursor
      (status, fields.get[Boolean]("indexed").toOption, fields.get[String]("waitingSince").isRight, fields.get[String]("indexingError").toOption)
    }
    for {
      sent <- f.documents(alice, Method.PUT, "/doc?indexLater=true", "content" -> "Dam gives electricity.".asJson, "readableBy" -> Seq("user:alice").asJson)
      _ <- IO(sent._1 shouldBe Status.Accepted)
      _ <- shown(alice).map(_ shouldBe (Status.Ok, Some(false), true, None))
      _ <- IO { f.embeddings.failing = true }
      _ <- working(f.service)(until(shown(TestAuth.Admin).map(_._4.contains("EmbeddingError"))))
      _ <- shown(alice).map(_ shouldBe (Status.Ok, Some(false), true, None))
      hidden <- f.documents(bob, Method.GET, "/doc")
      missing <- f.documents(bob, Method.GET, "/none")
      _ <- IO(hidden._2.noSpaces.replace("doc ", "none ") shouldBe missing._2.noSpaces)
      _ <- IO((hidden._1, missing._1) shouldBe (Status.NotFound, Status.NotFound))
      _ <- IO { f.embeddings.failing = false }
      _ <- f.execute("UPDATE document_index SET next_attempt_at = now()") *> finishWaiting(f.service)
      done <- shown(alice)
    } yield done shouldBe (Status.Ok, Some(true), false, None)
  }

  it should "never index the document itself if it is sent again, but have it tried at once" in withFixture() { f =>
    val gate = Gate(f.embeddings, _.startsWith("Dam"))
    def put(query: String) = f.documents(alice, Method.PUT, s"/doc$query", "content" -> "Dam gives electricity.".asJson).timeout(20.seconds).map(state)
    val waits = (Status.Accepted, Some("unchanged"), Some(false), Some(0))
    val due = f.service.getDocumentRegistry.due(1, 10)
    for {
      _ <- put("?indexLater=true").map(_ shouldBe waits.copy(_2 = Some("created")))
      _ <- put("?indexLater=true").map(_ shouldBe waits)
      _ <- IO(gate.seen shouldBe Nil)
      // As after a failure
      _ <- f.execute("UPDATE document_index SET next_attempt_at = now() + interval '1 hour'")
      _ <- due.map(_ shouldBe Nil)
      _ <- put("?indexLater=true").map(_ shouldBe waits)
      _ <- due.map(_ shouldBe List("doc"))
      _ <- working(f.service)(for {
        _ <- until(IO(gate.held == 1))
        _ <- put("?indexLater=true").map(_ shouldBe waits)
        _ <- gate.open *> until(f.waiting.map(_ == 0))
      } yield ())
      _ <- List("?indexLater=true", "").traverse_(put(_).map(_ shouldBe (Status.Ok, Some("unchanged"), Some(true), Some(1))))
    } yield gate.seen should have size 1
  }

  it should "come before documents of a source's run, also for one that a run stored" in withFixture(concurrent = 1) { f =>
    val order = new ConcurrentLinkedQueue[String]
    def put(id: String, text: String) = f.documents(TestAuth.Admin, Method.PUT, s"/$id?indexLater=true", "content" -> text.asJson).map(state(_)._1 shouldBe Status.Accepted)
    for {
      _ <- f.dams(9)
      _ <- put("wind-1", "Wind 1 gives electricity.") *> put("dam-9", "Dam 9 gives electricity.") *> put("wind-2", "Wind 2 gives electricity.")
      _ <- IO { f.embeddings.failingOn = text => { order.add(text.stripSuffix(" gives electricity.")); false } }
      _ <- finishWaiting(f.service)
    } yield order.asScala.toList.take(5) shouldBe List("Wind 1", "Dam 9", "Wind 2", "Dam 1", "Dam 2")
  }

  "A request that cannot index what a run stored" should "take it out of the queue of the runs" in withFixture(concurrent = 1) { f =>
    for {
      _ <- f.dams(3)
      _ <- IO { f.embeddings.failing = true }
      _ <- f.documents(TestAuth.Admin, Method.PUT, "/dam-3", "content" -> "Dam 3 gives electricity.".asJson)
        .map(state(_) shouldBe (Status.Accepted, Some("unchanged"), Some(false), Some(0)))
      _ <- f.execute("UPDATE document_index SET next_attempt_at = now() WHERE attempts > 0")
      due <- f.service.getDocumentRegistry.due(1, 10, changesFirst = true)
    } yield due shouldBe List("dam-3", "dam-1", "dam-2")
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
