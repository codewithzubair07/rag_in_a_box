package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.ragbox.{Main, RagboxApp}
import org.llm4s.ragbox.config.{AppConfig, MetricsConfig}
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.testkit.{FakeLLM, LiveService, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIStringSyntax

import java.net.ServerSocket
import java.nio.file.{Files, Paths}
import scala.concurrent.duration._
import scala.util.Using

/** The metrics through the full application: documented, without SQL at a scrape, and nothing of a request in them. */
class MetricsStackSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private final class Fixture(val http: HttpApp[IO], val metrics: AppMetrics, val live: LiveService, val llm: FakeLLM) {
    def send(method: Method, path: String, body: Option[Json] = None): IO[Response[IO]] = {
      val req = Request[IO](method, Uri.unsafeFromString(path)).putHeaders(Header.Raw(ci"X-API-Key", "test-api-key"))
      // Read to the end, as the server does
      http.run(body.fold(req)(req.withEntity(_))).flatTap(_.body.compile.drain)
    }
    def ask(question: String): IO[Status] =
      send(Method.POST, "/api/v1/query", Some(Json.obj("question" -> question.asJson))).map(_.status)
    def scrape: IO[String] = send(Method.GET, "/metrics").flatMap(_.as[String])
  }

  private def withFixture[A](test: Fixture => IO[A]): A = withContainers { pg =>
    val db = freshDatabase(pg)
    val (llm, metrics) = (FakeLLM(), new AppMetrics)
    val configure = (c: AppConfig) => c.copy(metrics = MetricsConfig(enabled = true))
    (for {
      live <- liveService(db, llm = Some(llm), configure = configure, llmMetrics = metrics.llm)
      app <- RagboxApp.resource(configure(testConfig(db, Some(llm))), live.dataSource, live.service, metrics = Some(metrics))
    } yield (live, app)).use { case (live, app) =>
      WebSocketBuilder2[IO].flatMap(wsb => test(new Fixture(app.httpApp(wsb), metrics, live, llm)))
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

  "/metrics" should "have every documented metric, and no other of ragbox's" in withFixture { f =>
    for {
      _ <- f.live.service.ingestDocument("Solar panels convert sunlight.", "solar")
      _ <- f.metrics.refresh(f.live.service)
      _ <- IO(f.llm.transientFailures.set(1))
      answered <- f.ask("solar panels")
      _ <- IO { f.llm.failing = Some("down") }
      // Enough to open llm4s's circuit breaker
      failed <- (1 to 6).toList.traverse(_ => f.ask("solar panels"))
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

  it should "show nothing a request brings" in withFixture { f =>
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
      _ <- f.metrics.refresh(f.live.service)
      text <- f.scrape
    } yield {
      text.toLowerCase should not include "leaky"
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
    Main.server(config).product(EmberClientBuilder.default[IO].build).use { case (server, client) =>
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
