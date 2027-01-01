package org.llm4s.ragbox.routes

import org.llm4s.ragbox.testkit.TestAuth.*

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.parser._
import org.http4s._
import org.http4s.circe._
import org.http4s.implicits._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.llm4s.ragbox.ingestion._
import java.time.Instant

class IngestionRoutesSpec extends AnyFlatSpec with Matchers {

  // Mock IngestionService for testing
  private class MockIngestionService extends IngestionService(
    new org.llm4s.ragbox.testkit.MockRAGService(),
    IngestionConfig(enabled = false, runOnStartup = false, schedule = None, sources = Seq.empty)
  ) {
    private val mockResult = IngestionResult(
      sourceName = "test-source",
      sourceType = "directory",
      documentsAdded = 5,
      documentsUpdated = 2,
      documentsDeleted = 1,
      documentsUnchanged = 10,
      documentsFailed = 0,
      startTime = Instant.now(),
      endTime = Instant.now()
    )

    private val mockSources = Seq(
      DirectorySourceConfig(
        name = "local-docs",
        path = "/data/docs",
        patterns = Set("*.md", "*.txt"),
        recursive = true,
        enabled = true
      ),
      UrlSourceConfig(
        name = "external-docs",
        urls = Seq("https://example.com/doc1.html"),
        enabled = true
      )
    ) ++ Seq(
      "jdbc:postgresql://db:5432/kb?user=me&password=p@s:s;1%26&sslmode=require&sslpassword=key-secret",
      "jdbc:postgresql://db:5432/kb?PASSWORD=first-secret",
      "jdbc:mysql://me:s3cret@db/kb"
    ).zipWithIndex.map { case (url, i) =>
      DatabaseSourceConfig(name = s"db-$i", url = url, user = "", password = "", query = "SELECT 1")
    }

    override def ingestDirectory(
      path: String,
      patterns: Set[String],
      recursive: Boolean,
      metadata: Map[String, String],
      maxRemovals: Option[Int]
    ): IO[IngestionResult] = IO.pure(mockResult.copy(
      sourceName = path,
      sourceType = "directory",
      removalsHeldBack = maxRemovals.getOrElse(0),
      removalsHeldBackReason = maxRemovals.map(n => s"approved $n")
    ))

    override def ingestUrls(
      urls: Seq[String],
      metadata: Map[String, String]
    ): IO[IngestionResult] = IO.pure(mockResult.copy(sourceName = "url-ingest", sourceType = "url"))

    override def runAll(trigger: IngestionTrigger): IO[Seq[IngestionResult]] = IO.pure(Seq(mockResult))

    override def runSource(sourceName: String, maxRemovals: Option[Int]): IO[Option[IngestionResult]] =
      if (sourceName == "local-docs")
        IO.pure(Some(mockResult.copy(
          sourceName = sourceName,
          removalsHeldBack = maxRemovals.getOrElse(0),
          removalsHeldBackReason = maxRemovals.map(n => s"approved $n")
        )))
      else IO.pure(None)

    override def getStatus: IO[IngestionStatus] = IO.pure(IngestionStatus(
      running = false,
      lastRun = Some(Instant.now()),
      lastResults = Seq(mockResult),
      nextScheduledRun = None
    ))

    override def listSources: IO[Seq[SourceConfig]] = IO.pure(mockSources)
  }

  private val ingestionService = new MockIngestionService()
  private val routes = IngestionRoutes.routes(ingestionService).asAdmin

  private def runRequest(request: Request[IO]): Response[IO] =
    routes.orNotFound.run(request).unsafeRunSync()

  // POST /api/v1/ingest/directory tests
  "POST /api/v1/ingest/directory" should "ingest a directory" in {
    val body = """{"path": "/data/test"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/ingest/directory")
      .withEntity(parse(body).getOrElse(Json.Null))

    val response = runRequest(request)
    response.status shouldBe Status.Ok

    val json = response.as[Json].unsafeRunSync()
    (json \\ "sourceName").head.asString shouldBe Some("/data/test")
    (json \\ "sourceType").head.asString shouldBe Some("directory")
  }

  it should "accept custom patterns and recursive options" in {
    val body = """{"path": "/data/test", "patterns": ["*.md"], "recursive": false}"""
    val request = Request[IO](Method.POST, uri"/api/v1/ingest/directory")
      .withEntity(parse(body).getOrElse(Json.Null))

    val response = runRequest(request)
    response.status shouldBe Status.Ok
  }

  it should "pass on maxRemovals, answer with the removals held back, and refuse one that is not a whole number of at least 0" in {
    def post(maxRemovals: String) = runRequest(Request[IO](Method.POST, uri"/api/v1/ingest/directory")
      .withEntity(parse(s"""{"path": "/data/test", "maxRemovals": $maxRemovals}""").toOption.get))
    for ((sent, count, reason) <- Seq(("null", 0, None), ("0", 0, Some("approved 0")), ("12", 12, Some("approved 12")))) {
      val result = post(sent).as[Json].unsafeRunSync().hcursor
      (result.get[Int]("removalsHeldBack"), result.get[Option[String]]("removalsHeldBackReason")) shouldBe (Right(count), Right(reason))
    }
    Seq("-1", "1.5", "\"abc\"", "99999999999").foreach { bad =>
      val response = post(bad)
      withClue(s"'$bad': ")(response.status shouldBe Status.BadRequest)
      response.as[String].unsafeRunSync() should include("maxRemovals")
    }
  }

  // POST /api/v1/ingest/url tests
  "POST /api/v1/ingest/url" should "ingest URLs" in {
    val body = """{"urls": ["https://example.com/doc1.html", "https://example.com/doc2.html"]}"""
    val request = Request[IO](Method.POST, uri"/api/v1/ingest/url")
      .withEntity(parse(body).getOrElse(Json.Null))

    val response = runRequest(request)
    response.status shouldBe Status.Ok

    val json = response.as[Json].unsafeRunSync()
    (json \\ "sourceType").head.asString shouldBe Some("url")
  }

  // POST /api/v1/ingest/run tests
  "POST /api/v1/ingest/run" should "run all configured sources" in {
    val request = Request[IO](Method.POST, uri"/api/v1/ingest/run")

    val response = runRequest(request)
    response.status shouldBe Status.Ok

    val json = response.as[Json].unsafeRunSync()
    json.isArray shouldBe true
  }

  // POST /api/v1/ingest/run/:source tests
  "POST /api/v1/ingest/run/:source" should "run a specific source" in {
    val request = Request[IO](Method.POST, uri"/api/v1/ingest/run/local-docs")

    val response = runRequest(request)
    response.status shouldBe Status.Ok

    val json = response.as[Json].unsafeRunSync()
    (json \\ "sourceName").head.asString shouldBe Some("local-docs")
  }

  it should "return 404 for unknown source" in {
    val request = Request[IO](Method.POST, uri"/api/v1/ingest/run/unknown-source")

    val response = runRequest(request)
    response.status shouldBe Status.NotFound
  }

  it should "pass on maxRemovals, and answer with the removals held back" in {
    def heldBack(uri: Uri) = {
      val response = runRequest(Request[IO](Method.POST, uri))
      response.status shouldBe Status.Ok
      val result = response.as[Json].unsafeRunSync().hcursor
      (result.get[Int]("removalsHeldBack"), result.get[Option[String]]("removalsHeldBackReason"))
    }
    heldBack(uri"/api/v1/ingest/run/local-docs") shouldBe (Right(0), Right(None))
    heldBack(uri"/api/v1/ingest/run/local-docs?maxRemovals=0") shouldBe (Right(0), Right(Some("approved 0")))
    heldBack(uri"/api/v1/ingest/run/local-docs?maxRemovals=12") shouldBe (Right(12), Right(Some("approved 12")))
  }

  it should "refuse a maxRemovals that is not a whole number of at least 0" in {
    Seq("-1", "abc", "1.5", "", "99999999999").foreach { bad =>
      val response = runRequest(Request[IO](Method.POST, uri"/api/v1/ingest/run/local-docs".withQueryParam("maxRemovals", bad)))
      withClue(s"'$bad': ")(response.status shouldBe Status.BadRequest)
      response.as[String].unsafeRunSync() should include("maxRemovals")
    }
  }

  it should "be for administrators only, also with maxRemovals" in {
    val request = Request[IO](Method.POST, uri"/api/v1/ingest/run/local-docs?maxRemovals=5")
    IngestionRoutes.routes(ingestionService).asPrincipal(user("bob")).orNotFound.run(request).unsafeRunSync().status shouldBe Status.Forbidden
  }

  // GET /api/v1/ingest/status tests
  "GET /api/v1/ingest/status" should "return ingestion status" in {
    val request = Request[IO](Method.GET, uri"/api/v1/ingest/status")

    val response = runRequest(request)
    response.status shouldBe Status.Ok

    val json = response.as[Json].unsafeRunSync()
    (json \\ "running").head.asBoolean shouldBe Some(false)
    (json \\ "lastRun").headOption.isDefined shouldBe true
  }

  // GET /api/v1/ingest/sources tests
  "GET /api/v1/ingest/sources" should "list configured sources" in {
    val request = Request[IO](Method.GET, uri"/api/v1/ingest/sources")

    val response = runRequest(request)
    response.status shouldBe Status.Ok

    val json = response.as[Json].unsafeRunSync()
    json.isArray shouldBe true
    json.asArray.get.size shouldBe 5
  }

  it should "include source details" in {
    val request = Request[IO](Method.GET, uri"/api/v1/ingest/sources")

    val response = runRequest(request)
    val json = response.as[Json].unsafeRunSync()
    val sources = json.asArray.get

    val dirSource = sources.find(s => (s \\ "name").head.asString.contains("local-docs")).get
    (dirSource \\ "sourceType").head.asString shouldBe Some("directory")
    (dirSource \\ "enabled").head.asBoolean shouldBe Some(true)
  }

  it should "indicate whether secret query parameters are configured without exposing their names or values" in {
    val secret = "private-query-value"
    val hiddenName = "configured-name-not-in-url"
    val url = s"https://example.com/page?token=$secret"
    val configured = Seq("token", hiddenName)
    val sourceConfigs = Seq(
      UrlSourceConfig("url-set", Seq(url), secretQueryParams = configured),
      UrlSourceConfig("url-unset", Seq(url)),
      WebCrawlerSourceConfig("web-set", Seq(url), enabled = false, secretQueryParams = configured),
      WebCrawlerSourceConfig("web-unset", Seq(url)),
      DirectorySourceConfig("local", "/data")
    )
    val service = new MockIngestionService {
      override def listSources: IO[Seq[SourceConfig]] = IO.pure(sourceConfigs)
    }
    val app = IngestionRoutes.routes(service).asAdmin.orNotFound
    val key = "secret-query-params-configured"
    val expected = Map(
      "url-set" -> Some("true"), "url-unset" -> Some("false"),
      "web-set" -> Some("true"), "web-unset" -> Some("false"), "local" -> None
    )
    for (path <- Seq("sources", "status")) {
      val response = app.run(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/v1/ingest/$path"))).unsafeRunSync()
      response.status shouldBe Status.Ok
      val json = response.as[Json].unsafeRunSync()
      val sources = if (path == "status") json.hcursor.downField("sources").values.get else json.asArray.get
      val configs = sources.map { source =>
        source.hcursor.get[String]("name").toOption.get -> source.hcursor.get[Map[String, String]]("config").toOption.get
      }.toMap
      configs.map { case (name, config) => name -> config.get(key) } shouldBe expected
      configs("url-set")("urls") shouldBe "https://example.com/page?token=****"
      configs("web-set")("seed-urls") shouldBe "https://example.com/page?token=****"
      json.noSpaces should not include secret
      json.noSpaces should not include hiddenName
    }
  }

  it should "mask the passwords in a database source's URL" in {
    val json = runRequest(Request[IO](Method.GET, uri"/api/v1/ingest/sources")).as[Json].unsafeRunSync()
    json.asArray.get.flatMap(_.hcursor.downField("config").get[String]("url").toOption) shouldBe Vector(
      "jdbc:postgresql://db:5432/kb?user=me&password=****&sslmode=require&sslpassword=****",
      "jdbc:postgresql://db:5432/kb?PASSWORD=****",
      "jdbc:mysql://me:****@db/kb"
    )
  }
}
