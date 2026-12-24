package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import com.comcast.ip4s._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.ragbox.{RagboxApp, RagboxServer}
import org.llm4s.ragbox.config.{AppConfig, AuthMode, BasicAuthConfig, MetricsConfig}
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.ingestion.{DatabaseSourceConfig, DirectorySourceConfig, IngestionConfig}
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.testkit.{FakeEmbeddings, FakeLLM, LiveService, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIStringSyntax
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.slf4j.Slf4jFactory

import java.net.ServerSocket
import java.nio.file.{Files, Path, Paths}
import scala.concurrent.duration._
import scala.util.Using

/** The metrics through the full application: documented, without SQL at a scrape, and nothing of a request in them. */
class MetricsStackSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private given LoggerFactory[IO] = Slf4jFactory.create[IO]

  private final class Fixture(val http: HttpApp[IO], val metrics: AppMetrics, val live: LiveService, val llm: FakeLLM, val embeddings: FakeEmbeddings) {
    def send(method: Method, path: String, body: Option[Json] = None, key: String = "test-api-key"): IO[Response[IO]] = {
      val req = Request[IO](method, Uri.unsafeFromString(path)).putHeaders(Header.Raw(ci"X-API-Key", key))
      // Read to the end, as the server does
      http.run(body.fold(req)(req.withEntity(_))).flatTap(_.body.compile.drain)
    }
    def ask(question: String): IO[Status] =
      send(Method.POST, "/api/v1/query", Some(Json.obj("question" -> question.asJson))).map(_.status)
    def scrape: IO[String] = send(Method.GET, "/metrics").flatMap(_.as[String])
    def run(source: String): IO[Status] = send(Method.POST, s"/api/v1/ingest/run/$source").map(_.status)
  }

  /** The value of `series` in `text`, if it is there. */
  private def value(text: String, series: String): Option[Double] =
    text.linesIterator.find(_.startsWith(series + " ")).map(_.split(' ').last.toDouble)

  /** A source `handbook` that can be read, and one that cannot, `broken`. */
  private def sources(handbook: Path): AppConfig => AppConfig = _.copy(ingestion = IngestionConfig(enabled = true, sources = Seq(
    DirectorySourceConfig("handbook", handbook.toString, Set("*.txt")),
    DatabaseSourceConfig("broken", "jdbc:postgresql://127.0.0.1:1/none", "u", "p", "SELECT 1")
  )))

  private def handbook(): Path = {
    val dir = Files.createTempDirectory("ragbox-handbook")
    Files.writeString(dir.resolve("a.txt"), "Solar panels convert sunlight.")
    dir
  }

  private def withFixture[A](test: Fixture => IO[A]): A = withFixtureOf(identity)(test)

  private def withFixtureOf[A](change: AppConfig => AppConfig)(test: Fixture => IO[A]): A = withContainers { pg =>
    val db = freshDatabase(pg)
    val (llm, embeddings, metrics) = (FakeLLM(), FakeEmbeddings(), new AppMetrics)
    val configure = (c: AppConfig) => change(c).copy(metrics = MetricsConfig(enabled = true))
    (for {
      live <- liveService(db, embeddings, llm = Some(llm), configure = configure, metrics = Some(metrics))
      app <- RagboxApp.resource(configure(testConfig(db, Some(llm))), live.dataSource, live.service, metrics = Some(metrics))
    } yield (live, app)).use { case (live, app) =>
      WebSocketBuilder2[IO].flatMap(wsb => test(new Fixture(app.httpApp(wsb), metrics, live, llm, embeddings)))
    }.unsafeRunSync()
  }

  /** The metrics in `text` with their label names (a histogram's own `le` left out). */
  private def shown(text: String): Set[(String, Set[String])] = {
    val names = "(?m)^# TYPE (\\S+) ".r.findAllMatchIn(text).map(_.group(1)).toSeq
    names.map { name =>
      val series = text.linesIterator.find(_.matches(s"$name(_bucket)?[{ ].*")).getOrElse(fail(s"no series of $name"))
      name -> "(\\w+)=\"".r.findAllMatchIn(series).map(_.group(1)).toSet.filter(_ != "le")
    }.toSet
  }

  /** The metrics in the documentation's table. */
  private lazy val documented: Set[(String, Set[String])] =
    "(?m)^\\| `(\\w+)(?:\\{([\\w,]+)})?` \\| (?:gauge|counter|histogram) \\|".r
      .findAllMatchIn(Files.readString(Paths.get("docs/api/health.md")))
      .map(m => m.group(1) -> Option(m.group(2)).fold(Set.empty[String])(_.split(',').toSet)).toSet

  "/metrics" should "have every documented metric, and no other of ragbox's" in withFixtureOf(sources(handbook())) { f =>
    for {
      _ <- f.live.service.ingestDocument("Solar panels convert sunlight.", "solar")
      _ <- f.metrics.refresh(f.live.service)
      _ <- IO(f.llm.transientFailures.set(1))
      answered <- f.ask("solar panels")
      _ <- IO { f.llm.failing = Some("down") }
      // Enough to open llm4s's circuit breaker
      failed <- (1 to 6).toList.traverse(_ => f.ask("solar panels"))
      _ <- f.run("handbook")
      _ <- f.send(Method.GET, "/api/v1/stats", key = "wrong")
      // The fake model has no price
      _ = f.metrics.llm.recordCost("fake", "fake-model", 0.01)
      text <- f.scrape
    } yield {
      answered shouldBe Status.Ok
      failed.toSet shouldBe Set(Status.InternalServerError)
      documented.size should be > 30
      shown(text) shouldBe documented
      text should include("""ragbox_http_requests_total{method="POST",route="/api/v1/query",status="200"} 1.0""")
      text should include("""ragbox_http_requests_total{method="POST",route="/api/v1/query",status="500"} 6.0""")
      text should include("""llm4s_retries_total{provider="fake"} 1.0""")
      text should include("""llm4s_tokens_total{model="fake-model",provider="fake",type="input"} 100.0""")
      text should include("""ragbox_collection_documents{collection="default"} 1.0""")
      Seq("ragbox-pool", "ragbox-document-lock").foreach { pool =>
        value(text, s"""ragbox_db_pool_max_connections{pool="$pool"}""") should not be empty
        value(text, s"""ragbox_db_pool_wait_seconds_count{pool="$pool"}""").get should be > 0.0
        value(text, s"""ragbox_db_pool_timeouts_total{pool="$pool"}""") shouldBe Some(0.0)
      }
    }
  }

  it should "need no database, and keep the last counts when they cannot be read" in withFixture { f =>
    def lastRead(text: String) = text.linesIterator.find(_.startsWith("ragbox_stats_last_refresh")).get
    for {
      _ <- f.live.service.ingestDocument("Solar panels convert sunlight.", "solar")
      _ <- f.metrics.refresh(f.live.service)
      _ <- IO.blocking(f.live.dataSource.close())
      before <- f.scrape
      _ <- f.metrics.refresh(f.live.service)
      after <- f.scrape
    } yield {
      before should include("ragbox_documents_total 1.0\n")
      before should include("ragbox_stats_available 1.0\n")
      before should include("ragbox_healthy 1.0\n")
      after should include("ragbox_documents_total 1.0\n")
      after should include("ragbox_stats_available 0.0\n")
      after should include("ragbox_healthy 0.0\n")
      after should include("ragbox_ready 0.0\n")
      lastRead(after) shouldBe lastRead(before)
    }
  }

  private def queries(text: String, kind: String, outcome: String): Option[Double] =
    value(text, s"""ragbox_queries_total{kind="$kind",outcome="$outcome"}""")

  "A query" should "change its request, stage and result metrics" in withFixture { f =>
    val search = f.send(Method.POST, "/api/v1/search", Some(Json.obj("query" -> "solar panels".asJson)))
    def stage(text: String, name: String) = value(text, s"""ragbox_query_stage_duration_seconds_count{stage="$name"}""")
    for {
      _ <- f.ask("solar panels")
      empty <- f.scrape
      _ <- f.live.service.ingestDocument("Solar panels convert sunlight.", "solar")
      _ <- f.ask("solar panels")
      answered <- f.scrape
      _ <- search
      _ <- IO { f.llm.failing = Some("down") }
      _ <- f.ask("solar panels")
      // Rejected, so not a query
      _ <- f.send(Method.POST, "/api/v1/query", Some(Json.obj("question" -> "q".asJson, "overrides" -> Json.obj("fusionStrategy" -> "magic".asJson))))
      last <- f.scrape
      _ <- IO { f.embeddings.failing = true }
      _ <- search
      degraded <- f.scrape
    } yield {
      queries(empty, "query", "no_results") shouldBe Some(1)
      stage(empty, "answer") shouldBe None
      queries(answered, "query", "ok") shouldBe Some(1)
      value(answered, """ragbox_http_requests_total{method="POST",route="/api/v1/query",status="200"}""") shouldBe Some(2)
      Seq("embedding", "search").foreach(stage(answered, _) shouldBe Some(2))
      stage(answered, "answer") shouldBe Some(1)
      stage(answered, "rewrite") shouldBe None
      queries(last, "search", "ok") shouldBe Some(1)
      queries(last, "query", "error") shouldBe Some(1)
      queries(last, "query", "ok") shouldBe Some(1)
      queries(last, "query", "no_results") shouldBe Some(1)
      value(last, "ragbox_queries_keyword_only_total") shouldBe Some(0)
      value(degraded, "ragbox_queries_keyword_only_total") shouldBe Some(1)
    }
  }

  it should "be counted once when streamed or a chat message, complete, failed or cut off" in withFixture { f =>
    val stream = f.send(Method.POST, "/api/v1/query/stream", Some(Json.obj("question" -> "solar panels".asJson)))
    for {
      _ <- f.live.service.ingestDocument("Solar panels convert sunlight.", "solar")
      _ <- stream
      session <- f.send(Method.POST, "/api/v1/chat/sessions", Some(Json.obj()))
      id <- session.as[Json].map(_.hcursor.downField("session").get[String]("id").toOption.get)
      _ <- List("messages", "messages/stream").traverse_(p =>
        f.send(Method.POST, s"/api/v1/chat/sessions/$id/$p", Some(Json.obj("content" -> "solar panels".asJson))))
      _ <- IO { f.llm.failing = Some("down") }
      // After the contexts were sent
      _ <- stream
      _ <- IO { f.llm.failing = None; f.llm.answer = "word " * 100000 }
      // The client leaves while the answer is being sent
      _ <- EmberServerBuilder.default[IO].withHost(host"127.0.0.1").withPort(port"0").withHttpApp(f.http).withShutdownTimeout(1.second).build
        .product(EmberClientBuilder.default[IO].build).use { case (server, client) =>
          client.run(Request[IO](Method.POST, server.baseUri.withPath(Uri.Path.unsafeFromString("/api/v1/query/stream")))
            .putHeaders(Header.Raw(ci"X-API-Key", "test-api-key")).withEntity(Json.obj("question" -> "solar panels".asJson)))
            .use(_.body.through(fs2.text.utf8.decode).takeThrough(!_.contains("event: chunk")).compile.drain) *>
            (IO.sleep(50.millis) *> f.scrape).iterateUntil(queries(_, "query", "cancelled").isDefined).timeout(20.seconds)
        }
      text <- f.scrape
    } yield {
      Seq("ok", "error", "cancelled").foreach(outcome => queries(text, "query", outcome) shouldBe Some(1))
      queries(text, "chat", "ok") shouldBe Some(2)
    }
  }

  private val dir = handbook()

  "An ingestion run" should "change its source's metrics, whether it succeeds or fails" in withFixtureOf(sources(dir)) { f =>
    def documents(text: String, result: String) = value(text, s"""ragbox_ingestion_documents_total{result="$result",source="handbook"}""")
    def lastSuccess(text: String, source: String) = value(text, s"""ragbox_ingestion_last_success_timestamp_seconds{source="$source"}""")
    for {
      before <- f.scrape
      started <- IO.realTime
      ok <- f.run("handbook")
      _ <- f.run("handbook")
      failed <- f.run("broken")
      text <- f.scrape
    } yield {
      (ok, failed) shouldBe (Status.Ok, Status.InternalServerError)
      lastSuccess(before, "handbook") shouldBe None
      value(before, """ragbox_ingestion_runs_total{outcome="error",source="broken"}""") shouldBe Some(0)
      lastSuccess(text, "handbook").get should be >= started.toMillis / 1000.0
      value(text, """ragbox_ingestion_runs_total{outcome="ok",source="handbook"}""") shouldBe Some(2)
      documents(text, "added") shouldBe Some(1)
      documents(text, "unchanged") shouldBe Some(1)
      documents(text, "failed") shouldBe Some(0)
      value(text, """ragbox_ingestion_removals_held_back{source="handbook"}""") shouldBe Some(0)
      value(text, """ragbox_ingestion_runs_total{outcome="error",source="broken"}""") shouldBe Some(1)
      value(text, """ragbox_ingestion_last_run_duration_seconds{source="broken"}""") should not be empty
      lastSuccess(text, "broken") shouldBe None
    }
  }

  "Refused requests" should "be counted, without telling whether a user exists" in withFixtureOf(c => c.copy(
    security = c.security.copy(auth = c.security.auth.copy(mode = AuthMode.Basic, basic = BasicAuthConfig("admin", Some("admin-password-123")))),
    production = c.production.copy(rateLimit = c.production.rateLimit.copy(loginMaxAttempts = 2))
  )) { f =>
    def login(user: String) =
      f.send(Method.POST, "/api/v1/auth/login", Some(Json.obj("username" -> user.asJson, "password" -> "wrong".asJson))).map(_.status)
    def bearer(token: String, path: String) =
      f.http.run(Request[IO](Method.GET, Uri.unsafeFromString(path)).putHeaders(Header.Raw(ci"Authorization", s"Bearer $token"))).map(_.status)
    def http(text: String, method: String, route: String, status: Int) =
      value(text, s"""ragbox_http_requests_total{method="$method",route="$route",status="$status"}""")
    for {
      logins <- List("admin", "nobody", "admin").traverse(login)
      token <- f.send(Method.POST, "/api/v1/tokens", Some(Json.obj("name" -> "t".asJson, "scopes" -> Json.arr("query".asJson))))
        .flatMap(_.as[Json]).map(_.hcursor.get[String]("token").toOption.get)
      denied <- bearer(token, "/api/v1/users")
      _ <- List("rat_unknown", "a.b.c", "unknown").traverse_(bearer(_, "/api/v1/stats"))
      _ <- f.send(Method.GET, "/api/v1/stats", key = "wrong")
      // Without a credential nothing was rejected
      _ <- f.http.run(Request[IO](Method.GET, Uri.unsafeFromString("/api/v1/stats")))
      text <- f.scrape
    } yield {
      logins shouldBe List(Status.Unauthorized, Status.Unauthorized, Status.TooManyRequests)
      denied shouldBe Status.Forbidden
      http(text, "POST", "/api/v1/auth/login", 401) shouldBe Some(2)
      http(text, "POST", "/api/v1/auth/login", 429) shouldBe Some(1)
      http(text, "GET", "/api/v1/users", 403) shouldBe Some(1)
      http(text, "GET", "/api/v1/stats", 401) shouldBe Some(5)
      Seq("access_token" -> 1, "login_token" -> 1, "api_key" -> 2).foreach { case (credential, count) =>
        value(text, s"""ragbox_rejected_credentials_total{credential="$credential"}""") shouldBe Some(count)
      }
      text should not include "nobody"
    }
  }

  "A database pool" should "show who waits for a connection, and who gave up" in withContainers { pg =>
    val metrics = new AppMetrics
    val config = ConnectionPool.PoolConfig(maximumPoolSize = 1, minimumIdle = 0, connectionTimeoutMs = 3000)
    def pool(text: String, name: String) = value(text, s"""ragbox_db_pool_$name{pool="ragbox-pool"}""")
    ConnectionPool.create(freshDatabase(pg), Some(config), Some(metrics.poolTracker)).use { ds =>
      Resource.fromAutoCloseable(IO.blocking(ds.getConnection)).surround {
        IO.blocking(ds.getConnection).attempt.background.use { second =>
          for {
            waiting <- (IO.sleep(50.millis) *> metrics.scrape).iterateUntil(pool(_, "waiting_requests").contains(1.0)).timeout(3.seconds)
            _ <- second
            after <- metrics.scrape
          } yield {
            pool(waiting, "active_connections") shouldBe Some(1)
            pool(waiting, "idle_connections") shouldBe Some(0)
            pool(waiting, "max_connections") shouldBe Some(1)
            pool(after, "timeouts_total") shouldBe Some(1)
            pool(after, "wait_seconds_count") shouldBe Some(2)
            pool(after, "wait_seconds_sum").get should be >= 3.0
          }
        }
      }
    }.unsafeRunSync()
  }

  "/metrics" should "show nothing a request brings" in withFixtureOf(sources(dir)) { f =>
    val leakyDir = Files.createDirectories(dir.resolve("leaky-dir"))
    Files.writeString(leakyDir.resolve("b.md"), "Wind turbines.")
    val query = Json.obj("question" -> "leaky question".asJson, "collection" -> "leaky-pattern".asJson)
    for {
      _ <- f.send(Method.GET, "/api/v1/documents/leaky-id")
      _ <- f.send(Method.GET, "/api/v1/collections/leaky/path/stats")
      _ <- f.send(Method.GET, "/leaky/path?leaky=1")
      _ <- f.send(Method.fromString("LEAKY").toOption.get, "/health")
      _ <- List("/api/v1/query", "/api/v1/query/stream").traverse_(f.send(Method.POST, _, Some(query)))
      sync = Json.obj("documents" -> Json.arr(), "source" -> "leaky-source".asJson, "keepDocumentIds" -> Json.arr("leaky-keep".asJson))
      _ <- f.send(Method.POST, "/api/v1/sync", Some(sync))
      _ <- f.send(Method.POST, "/api/v1/ingest/directory", Some(Json.obj("path" -> "/leaky/directory".asJson)))
      ingested <- f.send(Method.POST, "/api/v1/ingest/directory", Some(Json.obj("path" -> leakyDir.toString.asJson)))
      _ <- f.run("leaky-run")
      _ <- f.metrics.refresh(f.live.service)
      text <- f.scrape
    } yield {
      ingested.status shouldBe Status.Ok
      text.toLowerCase should not include "leaky"
      value(text, """ragbox_ingestion_runs_total{outcome="ok",source="api:directory"}""") shouldBe Some(1)
      text should include("""route="/api/v1/documents/{id}"""")
      text should include("""{method="other",route="unmatched",status="404"} 1.0""")
    }
  }

  it should "count a WebSocket as its handshake" in withFixture { f =>
    f.http.run(Request[IO](Method.GET, Uri.unsafeFromString("/ws")).putHeaders(Header.Raw(ci"X-API-Key", "test-api-key"))) *> f.scrape.map { text =>
      text should include("""ragbox_http_requests_total{method="GET",route="/ws",status="101"} 1.0""")
      text should include("""ragbox_http_requests_in_progress{method="GET",route="/ws"} 0.0""")
    }
  }

  "The metrics port" should "serve /metrics without sign-in and nothing else, and leave the main port as it is" in withContainers { pg =>
    val base = testConfig(freshDatabase(pg))
    val metricsPort = Using.resource(new ServerSocket(0))(_.getLocalPort)
    val config = base.copy(
      server = base.server.copy(host = "127.0.0.1", port = 0), metrics = MetricsConfig(enabled = true, port = Some(metricsPort))
    )
    RagboxServer().server(config).product(EmberClientBuilder.default[IO].build).use { case (server, client) =>
      def status(method: Method, path: String) = client.status(Request[IO](method, Uri.unsafeFromString(s"http://127.0.0.1:$metricsPort$path")))
      for {
        // The background task reads the counts soon after the start
        text <- (client.expect[String](s"http://127.0.0.1:$metricsPort/metrics") <* IO.sleep(50.millis))
          .iterateUntil(_.contains("ragbox_documents_total 0.0")).timeout(20.seconds)
        others <- List("/", "/health", "/admin", "/ws", "/api/v1/stats", "/metrics/", "/metrics/x").traverse(status(Method.GET, _))
        post <- status(Method.POST, "/metrics")
        main <- client.status(Request[IO](Method.GET, server.baseUri.withPath(Uri.Path.unsafeFromString("/metrics"))))
      } yield {
        text should include("ragbox_info{")
        (post :: others).toSet shouldBe Set(Status.NotFound)
        main shouldBe Status.Unauthorized
      }
    }.unsafeRunSync()
  }
}
