package org.llm4s.ragbox.ingestion

import org.llm4s.ragbox.service.DocumentCheck
import org.llm4s.ragbox.testkit.TestAuth.*

import cats.effect.{Deferred, IO}
import cats.effect.unsafe.implicits.global
import ch.qos.logback.classic.{Logger => LogbackLogger}
import ch.qos.logback.classic.spi.{ILoggingEvent, ThrowableProxyUtil}
import ch.qos.logback.core.read.ListAppender
import org.http4s._
import org.http4s.implicits._
import org.llm4s.error.NetworkError
import org.llm4s.rag.loader.{Document, DocumentLoader, LoadResult, SourceBackedLoader, WebCrawlerLoader}
import org.llm4s.rag.loader.s3.S3DocumentSource
import org.llm4s.ragbox.model.{DocumentUpsertResponse, IngestionFailure}
import org.llm4s.ragbox.routes.IngestionRoutes
import org.llm4s.ragbox.testkit.{LogCapture, MockRAGService}
import org.llm4s.security.Secret
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.{Logger, LoggerFactory}

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import scala.concurrent.duration._

class IngestionServiceSpec extends AnyFlatSpec with Matchers {

  /** A RAGService whose source upserts wait until `release` completes. */
  private class GatedRAGService(release: Deferred[IO, Unit]) extends MockRAGService() {
    override def upsertSourceDocument(
      sourceId: String,
      documentId: String,
      content: String,
      metadata: Map[String, String],
      outdated: Map[String, String] => Boolean,
      check: DocumentCheck
    ): IO[DocumentUpsertResponse] =
      release.get.as(DocumentUpsertResponse(documentId, 1, "created", "ok"))

    override def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = IO.pure(Seq.empty)
  }

  private def oneFileSource(): IngestionConfig = {
    val dir = Files.createTempDirectory("ragbox-ingest")
    Files.writeString(dir.resolve("doc.txt"), "some content")
    IngestionConfig(
      enabled = true,
      sources = Seq(DirectorySourceConfig(name = "docs", path = dir.toString, patterns = Set("*.txt")))
    )
  }

  private def waitUntilRunning(service: IngestionService): IO[Unit] =
    service.getStatus.flatMap(s => if (s.running) IO.unit else IO.sleep(10.millis) *> waitUntilRunning(service))

  "IngestionService" should "refuse an overlapping run, with 409 from the routes, and clear the flag after" in {
    val test = for {
      release <- Deferred[IO, Unit]
      service = IngestionService(new GatedRAGService(release), oneFileSource())
      routes = IngestionRoutes.routes(service).asAdmin.orNotFound
      first <- service.runAll().start
      _ <- waitUntilRunning(service).timeout(10.seconds)

      second <- service.runAll().attempt
      single <- service.runSource("docs").attempt
      runAllResp <- routes.run(Request[IO](Method.POST, uri"/api/v1/ingest/run"))
      runOneResp <- routes.run(Request[IO](Method.POST, uri"/api/v1/ingest/run/docs"))

      _ <- release.complete(())
      results <- first.joinWithNever
      after <- service.getStatus
      third <- service.runAll()
    } yield {
      second.left.toOption.get shouldBe a[IngestionAlreadyRunning]
      single.left.toOption.get shouldBe a[IngestionAlreadyRunning]
      runAllResp.status shouldBe Status.Conflict
      runOneResp.status shouldBe Status.Conflict
      results.map(_.documentsAdded) shouldBe Seq(1)
      after.running shouldBe false
      after.lastResults shouldBe results
      third.map(_.documentsAdded) shouldBe Seq(1)
    }
    test.unsafeRunSync()
  }

  it should "clear the running flag when a run is cancelled" in {
    val test = for {
      release <- Deferred[IO, Unit] // never completed
      service = IngestionService(new GatedRAGService(release), oneFileSource())
      run <- service.runAll().start
      _ <- waitUntilRunning(service).timeout(10.seconds)
      _ <- run.cancel
      after <- service.getStatus
    } yield after.running shouldBe false
    test.unsafeRunSync()
  }

  it should "clear the running flag when a source fails" in {
    val failing = IngestionConfig(
      enabled = true,
      sources = Seq(DatabaseSourceConfig(
        name = "db", url = "jdbc:postgresql://127.0.0.1:1/none", user = "u", password = "p", query = "SELECT 1"
      ))
    )
    val service = IngestionService(new MockRAGService(), failing)
    val results = service.runAll().unsafeRunSync()
    results.map(_.error.isDefined) shouldBe Seq(true)
    service.getStatus.unsafeRunSync().running shouldBe false
  }

  it should "publish start and finish events for each source run" in {
    val failing = IngestionConfig(
      enabled = true,
      sources = Seq(DatabaseSourceConfig(
        name = "db", url = "jdbc:postgresql://127.0.0.1:1/none", user = "u", password = "p", query = "SELECT 1"
      ))
    )
    val events = new java.util.concurrent.ConcurrentLinkedQueue[IngestionEvent]()
    val service = IngestionService(new MockRAGService(), failing, e => IO(events.add(e)).void)
    service.runAll().unsafeRunSync()

    import scala.jdk.CollectionConverters._
    events.asScala.toList.map(e => (e.source, e.status)) shouldBe List("db" -> "running", "db" -> "failed")
  }

  it should "publish start and failure events for a refused directory" in {
    import scala.jdk.CollectionConverters._
    val events = new java.util.concurrent.ConcurrentLinkedQueue[IngestionEvent]()
    val service = IngestionService(new MockRAGService(), oneFileSource(), e => IO(events.add(e)).void)
    val path = "docs/../other"
    val error = service.ingestDirectory(path).attempt.unsafeRunSync().left.toOption.get

    error shouldBe a[IngestionRequestRejected]
    events.asScala.toList shouldBe List(
      IngestionEvent.started(path),
      IngestionEvent(path, "failed", 1.0, Some(error.getMessage))
    )
  }

  it should "not fail ingestion when the event listener fails" in {
    val failing = IngestionConfig(
      enabled = true,
      sources = Seq(DatabaseSourceConfig(
        name = "db", url = "jdbc:postgresql://127.0.0.1:1/none", user = "u", password = "p", query = "SELECT 1"
      ))
    )
    val service = IngestionService(new MockRAGService(), failing, _ => IO.raiseError(new RuntimeException("boom")))
    service.runAll().unsafeRunSync().map(_.sourceName) shouldBe Seq("db")
  }

  it should "keep the passwords in a malformed database URL out of the result, status, events and log" in {
    import scala.jdk.CollectionConverters._
    // Each URL, with the error it should give; every password contains "vk9" and ends in "9kv", which no suite running in parallel logs
    val failures = Seq(
      "jdbc:postgresql://db:notaport/kb?user=me&password=vk99kv&sslmode=require" ->
        "Unable to parse URL jdbc:postgresql://db:notaport/kb?user=me&password=****&sslmode=require",
      "jdbc:postgresql://db:/kb?sslpassword=vk9@x:y;%zz 9kv" ->
        "Unable to parse URL jdbc:postgresql://db:/kb?sslpassword=****",
      "jdbc:postgresql:/db/kb?password=vk99kv" -> "Unable to parse URL jdbc:postgresql:/db/kb?password=****",
      "jdbc:postgresql://me:vk99kv@db/kb" -> "Unable to parse URL jdbc:postgresql://me:****@db/kb",
      "jdbc:postgresql://me:vk9/9kv@db/kb" -> "Unable to parse URL jdbc:postgresql://me:****@db/kb",
      "jdbc:postgresql://me:vk9@x:9kv@db/kb" -> "Unable to parse URL jdbc:postgresql://me:****@db/kb",
      "postgres://me:vk99kv@db/kb" -> "No suitable driver found for postgres://me:****@db/kb",
      "jdbc:postgres://db/kb?password=vk99kv" -> "No suitable driver found for jdbc:postgres://db/kb?password=****",
      "jdbc:postgresql://127.0.0.1:1/kb?password=vk99kv&sslmode=bogus" -> "Invalid sslmode value: bogus"
    )
    // One at a time: the order of the events matters below
    val config = IngestionConfig(enabled = true, maxConcurrentRuns = 1, sources = failures.zipWithIndex.map { case ((url, _), i) =>
      DatabaseSourceConfig(name = s"db-$i", url = url, user = "u", password = "p", query = "SELECT 1")
    })
    val expected = failures.map(_._2)

    val events = new java.util.concurrent.ConcurrentLinkedQueue[IngestionEvent]()
    val service = IngestionService(new MockRAGService(), config, e => IO(events.add(e)).void)
    val routes = IngestionRoutes.routes(service).asAdmin.orNotFound
    def body(method: Method, path: String): String =
      routes.run(Request[IO](method, Uri.unsafeFromString(s"/api/v1/ingest/$path"))).flatMap(_.as[String]).unsafeRunSync()

    // The application logs through logback; the PostgreSQL driver through java.util.logging
    val appLog = new ListAppender[ILoggingEvent]()
    val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
    val driverLog = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val driverLogger = java.util.logging.Logger.getLogger("org.postgresql")
    val driverHandler = new java.util.logging.Handler {
      def publish(record: java.util.logging.LogRecord): Unit =
        driverLog.add(new java.util.logging.SimpleFormatter().format(record))
      def flush(): Unit = ()
      def close(): Unit = ()
    }
    appLog.start()
    rootLogger.addAppender(appLog)
    driverLogger.addHandler(driverHandler)
    val responses =
      try {
        IngestionScheduler.runLogged("startup", service.runAll()).unsafeRunSync()
        Seq(body(Method.POST, "run"), body(Method.GET, "status")) ++
          config.sources.map(s => body(Method.POST, s"run/${s.name}"))
      } finally {
        driverLogger.removeHandler(driverHandler)
        rootLogger.detachAppender(appLog)
      }

    service.getStatus.unsafeRunSync().lastResults.flatMap(_.error) shouldBe expected
    events.asScala.toSeq.filter(_.status == "failed").flatMap(_.message).take(expected.size) shouldBe expected
    val logged = appLog.list.asScala.toSeq.map(e => e.getFormattedMessage + Option(e.getThrowableProxy).fold("")(ThrowableProxyUtil.asString))
    expected.foreach(error => logged.mkString should include(error))
    (responses ++ logged ++ driverLog.asScala ++ events.asScala.map(_.toString)).foreach { text =>
      text should not include "vk9"
      text should not include "9kv"
    }
  }

  it should "refuse URLs with a login, and keep it out of the source listing, results, status, events and log" in {
    import scala.jdk.CollectionConverters._
    // Every login contains "qx7" or "7xq", which no suite running in parallel logs; the policy refuses each URL before it looks up the host
    val urls = Seq(
      "https://me:qx77xq@docs.example.com/a",
      "https://qx77xq@docs.example.com/a",
      "https://me:qx7/7xq@docs.example.com/a",
      "https://me:qx7?7xq@docs.example.com/a",
      "https://me:qx7 7xq@docs.example.com/a",
      "https://me:qx7@7xq@docs.example.com/a",
      // Too long to accept, and cut off before the @ when quoted
      s"https://me:${"qx77xq" * 400}@docs.example.com/a"
    )
    // After a `?`, the text behind the @ could also be the end of a query value
    val masked = urls.map(url => if (url.contains('?')) "https://****" else "https://****@docs.example.com/a")
    val config = IngestionConfig(
      enabled = true,
      sources = Seq(
        UrlSourceConfig(name = "pages", urls = urls),
        WebCrawlerSourceConfig(name = "site", seedUrls = urls)
      )
    )
    val events = new java.util.concurrent.ConcurrentLinkedQueue[IngestionEvent]()
    val service = IngestionService(new MockRAGService(), config, e => IO(events.add(e)).void)
    val routes = IngestionRoutes.routes(service).asAdmin.orNotFound
    def body(request: Request[IO]): String = routes.run(request).flatMap(_.as[String]).unsafeRunSync()
    def uri(path: String): Uri = Uri.unsafeFromString(s"/api/v1/ingest/$path")

    val log = new ListAppender[ILoggingEvent]()
    val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
    log.start()
    rootLogger.addAppender(log)
    val (run, sources, others, oneShot) =
      try (
        body(Request[IO](Method.POST, uri("run"))),
        body(Request[IO](Method.GET, uri("sources"))),
        Seq(body(Request[IO](Method.POST, uri("run/site"))), body(Request[IO](Method.GET, uri("status")))),
        urls.map(url => body(Request[IO](Method.POST, uri("url")).withEntity(s"""{"urls": ["$url"]}""")))
      )
      finally rootLogger.detachAppender(log)

    run should include(s""""documentsFailed":${urls.size}""")
    run should include("Seed URL refused by ingestion policy: URLs with embedded credentials are not allowed")
    val listed = masked.mkString(",")
    sources should include(s""""urls":"$listed"""")
    sources should include(s""""seed-urls":"$listed"""")
    oneShot.zip(masked).foreach { case (response, url) => response should include(s"URL '$url' refused") }
    val logged = log.list.asScala.toSeq.map(e => e.getFormattedMessage + Option(e.getThrowableProxy).fold("")(ThrowableProxyUtil.asString))
    logged.flatMap("(?<=pages: could not ingest ')https://\\*{4}[^']*".r.findFirstIn(_)) should contain theSameElementsAs masked
    ((Seq(run, sources) ++ others ++ oneShot) ++ logged ++ events.asScala.map(_.toString)).foreach { text =>
      text should not include "qx7"
      text should not include "7xq"
    }
  }

  it should "keep query values of source URLs out of the source listing, results, status, events and log, but fetch and store the full URL" in {
    import scala.jdk.CollectionConverters._
    // Every secret contains "qz8" or "8zq", which no suite running in parallel logs
    val requested = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", exchange => {
      requested.add(exchange.getRequestURI.toString)
      def redirect(to: String): Unit = {
        exchange.getResponseHeaders.add("Location", to)
        exchange.sendResponseHeaders(302, -1)
      }
      exchange.getRequestURI.getPath match {
        case "/page" =>
          val body = "<p>page</p>".getBytes("UTF-8")
          exchange.getResponseHeaders.add("Content-Type", "text/html")
          exchange.sendResponseHeaders(200, body.length.toLong)
          exchange.getResponseBody.write(body)
        case "/moved" => redirect("/page?token=qz88zq")
        case "/refused" => redirect("https://docs.example.com/a?token=qz88zq")
        case "/broken" => redirect("https://docs.example.com/a b?token=qz88zq")
        case _ => exchange.sendResponseHeaders(404, -1)
      }
      exchange.close()
    })
    server.start()
    try {
      val site = s"http://127.0.0.1:${server.getAddress.getPort}"
      val fetched = Seq("page", "moved", "refused", "broken", "missing").map(p => s"$site/$p?token=qz88zq&v=8zq")
      val refused = Seq(
        "https://docs.example.com/a?token=qz88zq&v=8zq",
        "https://docs.example.com/a b?token=qz88zq&v=8zq"
      )
      val stored = new java.util.concurrent.ConcurrentLinkedQueue[(String, Map[String, String])]()
      val orphan = "https://docs.example.com/old?token=qz88zq&v=8zq"
      val ragService = new MockRAGService() {
        override def upsertSourceDocument(
          sourceId: String,
          documentId: String,
          content: String,
          metadata: Map[String, String],
          outdated: Map[String, String] => Boolean,
          check: DocumentCheck
        ): IO[DocumentUpsertResponse] = IO(stored.add(documentId -> metadata)).as(DocumentUpsertResponse(documentId, 1, "created", "ok"))
        override def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = IO.pure(Seq(orphan))
        override def deleteDocument(documentId: String, check: DocumentCheck): IO[Unit] =
          IO.raiseError(new RuntimeException(s"no connection to delete $documentId"))
      }
      val config = IngestionConfig(
        enabled = true,
        sources = Seq(
          UrlSourceConfig(name = "pages", urls = fetched ++ refused),
          WebCrawlerSourceConfig(name = "site", seedUrls = fetched ++ refused, delayMs = 0),
          WebCrawlerSourceConfig(name = "small-site", seedUrls = fetched.take(1), delayMs = 0),
          WebCrawlerSourceConfig(name = "refused-site", seedUrls = refused, delayMs = 0)
        ),
        policy = IngestionPolicyConfig(url = UrlPolicyConfig(allowedHosts = Seq("127.0.0.1"), allowPrivateNetworks = true))
      )
      val events = new java.util.concurrent.ConcurrentLinkedQueue[IngestionEvent]()
      val service = IngestionService(ragService, config, e => IO(events.add(e)).void)
      val routes = IngestionRoutes.routes(service).asAdmin.orNotFound
      def body(method: Method, path: String): String =
        routes.run(Request[IO](method, Uri.unsafeFromString(s"/api/v1/ingest/$path"))).flatMap(_.as[String]).unsafeRunSync()
      def ingestUrl(json: String): String =
        routes.run(Request[IO](Method.POST, uri"/api/v1/ingest/url").withEntity(json)).flatMap(_.as[String]).unsafeRunSync()

      val log = new ListAppender[ILoggingEvent]()
      val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
      log.start()
      rootLogger.addAppender(log)
      val (sources, responses) =
        try {
          IngestionScheduler.runLogged("startup", service.runAll()).unsafeRunSync()
          (
            body(Method.GET, "sources"),
            Seq(body(Method.POST, "run"), body(Method.GET, "status")) ++
              config.sources.map(s => body(Method.POST, s"run/${s.name}")) ++ (fetched ++ refused).map(url => ingestUrl(s"""{"urls": ["$url"]}""")) :+
              ingestUrl(s"""{"urls": "${refused.head}"}""")
          )
        } finally rootLogger.detachAppender(log)

      requested.asScala should contain allElementsOf fetched.map(_.stripPrefix(site))
      stored.asScala.toMap.apply(fetched.head)("url") shouldBe fetched.head

      val shown = (fetched ++ refused).map(_.replace("qz88zq", "****").replace("8zq", "****"))
      sources should include(s""""urls":"${shown.mkString(",")}"""")
      sources should include(s""""seed-urls":"${shown.mkString(",")}"""")
      val logged = log.list.asScala.toSeq.map(e => e.getFormattedMessage + Option(e.getThrowableProxy).fold("")(ThrowableProxyUtil.asString))
      shown.takeRight(refused.size).foreach { url =>
        logged.exists(_.contains(s"pages: could not ingest '$url': Refused by ingestion policy: ")) shouldBe true
        responses.exists(_.contains(s"URL '$url' refused")) shouldBe true
      }
      responses.last should include("DecodingFailure at .urls: Wrong type, expecting 'array'")
      logged.exists(_.contains("small-site: failed to remove 'https://docs.example.com/old?token=****&v=****'")) shouldBe true
      ((sources +: responses) ++ logged ++ events.asScala.map(_.toString)).foreach { text =>
        text should not include "qz8"
        text should not include "8zq"
      }
    } finally server.stop(0)
  }

  it should "log why each document failed, without the secrets in it, and only the first hundred of a run" in {
    val secret = "wq5vz5qw"
    val page = s"https://docs.example.com/a?token=$secret"
    val ragService = new MockRAGService() {
      override def upsertSourceDocument(
        sourceId: String,
        documentId: String,
        content: String,
        metadata: Map[String, String],
        outdated: Map[String, String] => Boolean,
        check: DocumentCheck
      ): IO[DocumentUpsertResponse] =
        IO.raiseError(new RuntimeException(s"No embedding for $documentId\nfrom https://me:$secret@embeddings.example/v1"))
    }
    val service = IngestionService(ragService, IngestionConfig(enabled = true))
    def run(results: LoadResult*): (Int, List[String]) =
      LogCapture.of(classOf[IngestionService]).use(log =>
        IO.realTimeInstant.flatMap(service.syncSource("failing", "failing", "url", FixedResultsLoader(results), removeUnlisted = false, _))
          .flatMap(result => log.messages.map(result.documentsFailed -> _.filter(_.startsWith("failing: "))))
      ).unsafeRunSync()

    run(
      LoadResult.success(Document(page, "text")),
      LoadResult.failure(page, NetworkError(s"HTTP 403 for $page", None, "docs"))
    ) shouldBe (2, List(
      "failing: could not ingest 'https://docs.example.com/a?token=****': " +
        "No embedding for https://docs.example.com/a?token=**** from https://****@embeddings.example/v1",
      "failing: could not ingest 'https://docs.example.com/a?token=****': HTTP 403 for https://docs.example.com/a?token=****"
    ))

    val (failed, logged) = run((1 to 150).map(n => LoadResult.success(Document(s"doc-$n", "text")))*)
    failed shouldBe 150
    logged should have size 101
    logged.last shouldBe "failing: more than 100 documents failed; the others are only counted"
  }

  it should "name the first documents that failed in the result, and why, without the secrets in it" in {
    val secret = "hn4kd8hn"
    val page = s"https://docs.example.com/a?token=$secret"
    val refusing = new MockRAGService() {
      override def upsertSourceDocument(
        sourceId: String,
        documentId: String,
        content: String,
        metadata: Map[String, String],
        outdated: Map[String, String] => Boolean,
        check: DocumentCheck
      ): IO[DocumentUpsertResponse] =
        if (content == "good") super.upsertSourceDocument(sourceId, documentId, content, metadata, outdated, check)
        else IO.raiseError(new RuntimeException(if (content == "silent") null else s"Not stored: $documentId"))
    }
    val service = IngestionService(refusing, IngestionConfig(enabled = true))
    def run(results: LoadResult*): IngestionResult =
      IO.realTimeInstant.flatMap(service.syncSource("failing", "failing", "url", FixedResultsLoader(results), removeUnlisted = false, _)).unsafeRunSync()

    val mixed = run(
      LoadResult.success(Document("good", "good")),
      LoadResult.success(Document(page, "bad")),
      // The loader does not say which document it is: the address has to do
      LoadResult.failure(page, NetworkError(s"HTTP 403 for $page", None, "docs")),
      LoadResult.success(Document("silent", "silent"))
    )
    (mixed.documentsAdded, mixed.documentsFailed) shouldBe (1, 3)
    mixed.failures shouldBe Seq(
      IngestionFailure("https://docs.example.com/a?token=****", "Not stored: https://docs.example.com/a?token=****"),
      IngestionFailure("https://docs.example.com/a?token=****", "HTTP 403 for https://docs.example.com/a?token=****"),
      IngestionFailure("silent", "null")
    )

    run(LoadResult.success(Document("good", "good"))).failures shouldBe empty

    // Exactly as many as are named, and more
    val most = IngestionService.MaxReportedFailures
    Seq(most, most + 1, 150).foreach { count =>
      val result = run((1 to count).map(n => LoadResult.success(Document(s"doc-$n", "bad")))*)
      result.documentsFailed shouldBe count
      result.failures.map(_.document) shouldBe (1 to most).map(n => s"doc-$n")
    }
  }

  it should "answer a run with the documents that failed" in {
    val dir = Files.createTempDirectory("ragbox-failures")
    Files.writeString(dir.resolve("good.txt"), "text")
    Files.writeString(dir.resolve("broken.txt"), "%PDF-1.4 and no more")
    val config = IngestionConfig(enabled = true, sources = Seq(DirectorySourceConfig("docs", dir.toString, Set("*.txt"))))
    val routes = IngestionRoutes.routes(IngestionService(new MockRAGService(), config)).asAdmin.orNotFound
    val response = routes.run(Request[IO](Method.POST, uri"/api/v1/ingest/run/docs")).unsafeRunSync()
    val answer = io.circe.parser.parse(response.as[String].unsafeRunSync()).toOption.get.hcursor

    // One bad file does not fail the run
    response.status shouldBe Status.Ok
    (answer.get[Int]("documentsAdded"), answer.get[Int]("documentsFailed")) shouldBe (Right(1), Right(1))
    val failures = answer.get[Seq[IngestionFailure]]("failures").toOption.get
    failures should have size 1
    failures.head.document should endWith("broken.txt")
    failures.head.error should not be empty
  }

  it should "run nothing, and leave its flag clear, when the cluster-wide lock is held elsewhere" in {
    val requested = new java.util.concurrent.ConcurrentLinkedQueue[Seq[String]]()
    val heldElsewhere: IngestionLock = ids =>
      cats.effect.Resource.eval(IO(requested.add(ids)).as(Map.empty))
    val events = new java.util.concurrent.ConcurrentLinkedQueue[IngestionEvent]()
    val config = oneFileSource()
    val service = IngestionService(new MockRAGService(), config, e => IO(events.add(e)).void, heldElsewhere)
    val routes = IngestionRoutes.routes(service).asAdmin.orNotFound

    val all = service.runAll().attempt.unsafeRunSync()
    val one = service.runSource("docs").attempt.unsafeRunSync()
    val dir = service.ingestDirectory(config.sources.head.asInstanceOf[DirectorySourceConfig].path).attempt.unsafeRunSync()
    val response = routes.run(Request[IO](Method.POST, uri"/api/v1/ingest/run")).unsafeRunSync()

    all shouldBe Left(IngestionAlreadyRunning.elsewhere("docs"))
    one shouldBe Left(IngestionAlreadyRunning.elsewhere("docs"))
    dir.left.toOption.get shouldBe a[IngestionAlreadyRunning]
    response.status shouldBe Status.Conflict
    response.as[String].unsafeRunSync() should include("already being ingested by another run")
    service.getStatus.unsafeRunSync().running shouldBe false
    events shouldBe empty

    import scala.jdk.CollectionConverters._
    requested.asScala.toList.take(2) shouldBe List(Seq("docs"), Seq("docs"))
    requested.asScala.toList(2).head should startWith("api:directory:")
  }

  "IngestionLock.key" should "be stable, in its own range, and differ between sources" in {
    IngestionLock.key("docs") shouldBe (0x72616769L << 32 | ("docs".hashCode.toLong & 0xffffffffL))
    (IngestionLock.key("docs") >>> 32) shouldBe 0x72616769L
    IngestionLock.key("docs") should not be IngestionLock.key("other")
    (IngestionLock.key("x") >>> 32) should not be (org.llm4s.ragbox.db.Migrations.LockKey >>> 32)
  }

  "s3Loader" should "keep the source's extensions and metadata when static credentials are configured" in {
    val config = S3SourceConfig(
      name = "bucket-docs",
      bucket = "my-bucket",
      prefix = "docs/",
      region = "eu-west-1",
      accessKeyId = Some(Secret("AKIAEXAMPLE")),
      secretAccessKey = Some(Secret("secret")),
      patterns = Set("*.md"),
      metadata = Map("team" -> "search")
    )

    IngestionService.s3Loader(config) match {
      case SourceBackedLoader(source: S3DocumentSource, _, _, _) =>
        source.bucket shouldBe "my-bucket"
        source.prefix shouldBe "docs/"
        source.region shouldBe "eu-west-1"
        source.extensions shouldBe Set("md")
        source.metadata shouldBe Map("team" -> "search", "source" -> "bucket-docs")
        source.credentials shouldBe defined
      case other => fail(s"Unexpected loader: $other")
    }

    IngestionService.s3Loader(config.copy(accessKeyId = None, secretAccessKey = None)) match {
      case SourceBackedLoader(source: S3DocumentSource, _, _, _) =>
        source.extensions shouldBe Set("md")
        source.credentials shouldBe None
      case other => fail(s"Unexpected loader: $other")
    }
  }

  "A source sync" should "keep a document its loader reports unchanged, and close the loader" in {
    @volatile var deleted = Seq.empty[String]
    @volatile var closed = false
    val service = new MockRAGService() {
      override def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = IO.pure(Seq("kept", "gone"))
      override def deleteDocument(documentId: String, check: DocumentCheck): IO[Unit] = IO { deleted = deleted :+ documentId }
    }
    val loader = new DocumentLoader {
      def load(): Iterator[LoadResult] = Iterator(LoadResult.Unchanged("s3://bucket/kept", "kept"))
      def description: String = "unchanged"
      override def close(): Unit = closed = true
    }
    val result = IngestionService(service, IngestionConfig())
      .syncSource("src", "src", "s3", loader, removeUnlisted = true, java.time.Instant.now()).unsafeRunSync()
    (result.documentsUnchanged, result.documentsDeleted) shouldBe (1, 1)
    deleted shouldBe Seq("gone")
    closed shouldBe true
  }

  /**
   * Sync a source that has `owned` documents in the index and still lists all but `gone` of them, and `added`
   * new ones. Returns the result, how many documents were deleted, and the warnings.
   */
  private def syncWithRemovals(
    owned: Int,
    gone: Int,
    added: Int = 0,
    limit: Option[RemovalLimit] = Some(RemovalLimit()),
    maxRemovals: Option[Int] = None
  ): (IngestionResult, Int, List[String]) = {
    val index = scala.collection.concurrent.TrieMap.from((1 to owned).map(n => s"doc-$n" -> ()))
    val service = new MockRAGService() {
      override def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = IO(index.keys.toSeq)
      override def deleteDocument(documentId: String, check: DocumentCheck): IO[Unit] = IO(index.remove(documentId)).void
      override def upsertSourceDocument(
        sourceId: String,
        documentId: String,
        content: String,
        metadata: Map[String, String],
        outdated: Map[String, String] => Boolean,
        check: DocumentCheck
      ): IO[DocumentUpsertResponse] =
        IO(index.put(documentId, ())).map(old => DocumentUpsertResponse(documentId, 1, if (old.isEmpty) "created" else "unchanged", "ok"))
    }
    val listed = ((gone + 1) to owned).map(n => s"doc-$n") ++ (1 to added).map(n => s"new-$n")
    val loader = FixedResultsLoader(listed.map(id => LoadResult.success(Document(id, "text"))))
    LogCapture.of(classOf[IngestionService]).use(log =>
      IO.realTimeInstant.flatMap(IngestionService(service, IngestionConfig()).syncSource(
        "limited", "limited", "directory", loader, removeUnlisted = true, _, removalLimit = limit, maxRemovals = maxRemovals
      )).flatMap(result => log.messages.map(m => (result, owned + added - index.size, m.filter(_.startsWith("limited: ")))))
    ).unsafeRunSync()
  }

  private def assertRemoved(run: (IngestionResult, Int, List[String]), count: Int): Unit = {
    val (result, deleted, warnings) = run
    (deleted, result.documentsDeleted, result.removalsHeldBack, result.removalsHeldBackReason) shouldBe (count, count, 0, None)
    warnings shouldBe empty
  }

  private def assertHeldBack(run: (IngestionResult, Int, List[String]), count: Int, reason: String): Unit = {
    val (result, deleted, warnings) = run
    (deleted, result.documentsDeleted, result.removalsHeldBack) shouldBe (0, 0, count)
    result.removalsHeldBackReason shouldBe Some(reason)
    // Like the other reasons to remove nothing, not a failed run
    result.error shouldBe None
    warnings shouldBe List(s"limited: $reason")
  }

  "The removal limit" should "hold back every removal when the source lists nothing, however small it is" in {
    for (owned <- Seq(1, 3, 50))
      assertHeldBack(syncWithRemovals(owned, gone = owned), owned,
        s"Removed nothing: the source listed no documents, and has $owned in the index")
    assertRemoved(syncWithRemovals(owned = 0, gone = 0), 0)
  }

  it should "hold back removals above the share, from the minimum number on" in {
    def reason(gone: Int, owned: Int, percent: Int = 20) =
      s"Removed nothing: the source no longer lists $gone of its $owned documents, more than its limit of $percent%"
    // Around the minimum of 10, far above the share
    assertRemoved(syncWithRemovals(owned = 12, gone = 9), 9)
    assertHeldBack(syncWithRemovals(owned = 12, gone = 10), 10, reason(10, 12))
    assertHeldBack(syncWithRemovals(owned = 12, gone = 11), 11, reason(11, 12))
    // Around the share of 20%, above the minimum
    assertRemoved(syncWithRemovals(owned = 100, gone = 19), 19)
    assertRemoved(syncWithRemovals(owned = 100, gone = 20), 20)
    assertHeldBack(syncWithRemovals(owned = 100, gone = 21), 21, reason(21, 100))
    // The source's own settings
    assertHeldBack(syncWithRemovals(owned = 100, gone = 6, limit = Some(RemovalLimit(percent = 5, min = 2))), 6, reason(6, 100, 5))
    assertRemoved(syncWithRemovals(owned = 100, gone = 99, limit = Some(RemovalLimit(percent = 100))), 99)
  }

  it should "take the share of the documents the source had before the run, and still add documents" in {
    val run = syncWithRemovals(owned = 40, gone = 30, added = 500)
    assertHeldBack(run, 30, "Removed nothing: the source no longer lists 30 of its 40 documents, more than its limit of 20%")
    (run._1.documentsAdded, run._1.documentsUnchanged) shouldBe (500, 10)
  }

  it should "not apply when it is off" in {
    assertRemoved(syncWithRemovals(owned = 50, gone = 40, limit = None), 40)
    assertRemoved(syncWithRemovals(owned = 50, gone = 50, limit = None), 50)
  }

  it should "give way to an approved number of removals, and no more" in {
    def reason(max: Int, gone: Int) = s"Removed nothing: $gone document(s) are no longer listed, and this request may remove $max"
    for (gone <- Seq(30, 50)) { // 50: an empty listing
      assertHeldBack(syncWithRemovals(owned = 50, gone = gone, maxRemovals = Some(gone - 1)), gone, reason(gone - 1, gone))
      assertRemoved(syncWithRemovals(owned = 50, gone = gone, maxRemovals = Some(gone)), gone)
      assertRemoved(syncWithRemovals(owned = 50, gone = gone, maxRemovals = Some(gone + 1)), gone)
    }
    // Also where the limit alone would let them go
    assertHeldBack(syncWithRemovals(owned = 50, gone = 1, maxRemovals = Some(0)), 1, reason(0, 1))
    assertHeldBack(syncWithRemovals(owned = 50, gone = 5, limit = None, maxRemovals = Some(4)), 5, reason(4, 5))
  }

  /** The paths removed by a crawl, limited to `maxPages`, of a four-page site when `/gone` and `/c` are indexed. */
  private def removedByCrawl(maxPages: Int): Seq[String] = {
    val pages = Map(
      "/" -> ("text/html", """<p>home</p><a href="/a">a</a><a href="/b">b</a><a href="/c">c</a>"""),
      "/a" -> ("text/plain", "not a page the crawler takes: skipped"),
      "/b" -> ("text/html", "<p>page b</p>"),
      "/c" -> ("text/html", "<p>page c</p>")
    )
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", exchange => {
      pages.get(exchange.getRequestURI.getPath) match {
        case Some((contentType, body)) =>
          exchange.getResponseHeaders.add("Content-Type", contentType)
          exchange.sendResponseHeaders(200, body.length.toLong)
          exchange.getResponseBody.write(body.getBytes("UTF-8"))
        case None => exchange.sendResponseHeaders(404, -1)
      }
      exchange.close()
    })
    server.start()
    try {
      val site = s"http://127.0.0.1:${server.getAddress.getPort}"
      @volatile var deleted = Seq.empty[String]
      val service = new MockRAGService() {
        override def upsertSourceDocument(
          sourceId: String,
          documentId: String,
          content: String,
          metadata: Map[String, String],
          outdated: Map[String, String] => Boolean,
          check: DocumentCheck
        ): IO[DocumentUpsertResponse] = IO.pure(DocumentUpsertResponse(documentId, 1, "created", "ok"))
        override def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = IO.pure(Seq(s"$site/gone", s"$site/c"))
        override def deleteDocument(documentId: String, check: DocumentCheck): IO[Unit] = IO { deleted = deleted :+ documentId }
      }
      val config = IngestionConfig(
        enabled = true,
        sources = Seq(WebCrawlerSourceConfig(name = "web", seedUrls = Seq(s"$site/"), maxPages = maxPages, delayMs = 0)),
        policy = IngestionPolicyConfig(url = UrlPolicyConfig(allowPrivateNetworks = true))
      )
      val result = IngestionService(service, config).runAll().unsafeRunSync().head
      result.error shouldBe None
      result.documentsFailed shouldBe 0
      result.documentsDeleted shouldBe deleted.size
      deleted.map(_.stripPrefix(site))
    } finally server.stop(0)
  }

  "A web source sync" should "remove nothing when the crawl reaches max-pages" in {
    // Stops before /c, which is still there; the skipped /a counts towards the limit
    removedByCrawl(maxPages = 3) shouldBe empty
    // The whole site, but nothing says there was no more
    removedByCrawl(maxPages = 4) shouldBe empty
  }

  it should "remove pages no longer on the site when the crawl ends below max-pages" in {
    removedByCrawl(maxPages = 5) shouldBe Seq("/gone")
  }

  it should "not let the crawler's queue fill up before max-pages is reached" in {
    val web = WebCrawlerSourceConfig(name = "web", seedUrls = Seq("https://example.com"), maxPages = 20000)
    IngestionService(new MockRAGService(), IngestionConfig()).crawler(web, web.seedUrls) match {
      case crawler: WebCrawlerLoader => crawler.config.maxQueueSize should be >= crawler.config.maxPages
      case other => fail(s"Unexpected loader: $other")
    }
  }
}
