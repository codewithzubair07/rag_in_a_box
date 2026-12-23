package org.llm4s.ragbox.middleware

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import com.comcast.ip4s._
import fs2.Stream
import org.http4s._
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.implicits._
import org.llm4s.ragbox.metrics.AppMetrics
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.slf4j.Slf4jFactory

import scala.concurrent.duration._

class HttpMetricsSpec extends AnyFlatSpec with Matchers {

  private given LoggerFactory[IO] = Slf4jFactory.create[IO]

  private val StreamRoute = "/api/v1/query/stream"
  private val streamRequest = Request[IO](Method.POST, uri"/api/v1/query/stream")

  private final class Fixture(app: Request[IO] => IO[Response[IO]]) {
    val metrics = new AppMetrics
    val http: HttpApp[IO] = HttpMetrics(metrics)(HttpApp(app))
    def inProgress(route: String, method: String): Double = metrics.httpInProgress.labelValues(route, method).get
    def count(route: String, method: String, status: String): Double = metrics.httpRequests.labelValues(route, method, status).get
    def timed(route: String, method: String): Boolean =
      metrics.scrape.unsafeRunSync().contains(s"""ragbox_http_request_duration_seconds_count{method="$method",route="$route"} 1""")
  }

  /** A stream that never ends. */
  private def endless: Response[IO] = Response[IO](Status.Ok).withBodyStream(Stream.awakeEvery[IO](5.millis).as('x'.toByte))

  "A request" should "be counted by route, method and status, and be in progress until answered" in {
    lazy val f: Fixture = new Fixture(_ => IO {
      f.inProgress("/api/v1/documents/{id}", "GET") shouldBe 1
      Response[IO](Status.NotFound).withEntity("none")
    })
    f.http.run(Request(Method.GET, uri"/api/v1/documents/doc-1")).unsafeRunSync()
    f.count("/api/v1/documents/{id}", "GET", "404") shouldBe 1
    f.inProgress("/api/v1/documents/{id}", "GET") shouldBe 0
    f.timed("/api/v1/documents/{id}", "GET") shouldBe true
  }

  it should "be a 500 when the app fails" in {
    val f = new Fixture(_ => IO.raiseError(new RuntimeException("broken")))
    f.http.run(Request(Method.GET, uri"/health")).attempt.unsafeRunSync().isLeft shouldBe true
    f.count("/health", "GET", "500") shouldBe 1
    f.inProgress("/health", "GET") shouldBe 0
  }

  it should "not bring its own method or path into the labels" in {
    val f = new Fixture(_ => IO.pure(Response[IO](Status.NotFound)))
    f.http.run(Request(Method.fromString("MADEUP").toOption.get, uri"/made/up")).unsafeRunSync()
    f.count("unmatched", "other", "404") shouldBe 1
    f.metrics.scrape.unsafeRunSync().toLowerCase should not include regex("made.?up")
  }

  "A streamed response" should "be in progress until its stream ends" in {
    val f = new Fixture(_ => IO.pure(Response[IO](Status.Ok).withBodyStream(Stream.emits("ab".getBytes))))
    val response = f.http.run(streamRequest).unsafeRunSync()
    f.timed(StreamRoute, "POST") shouldBe false
    response.body.evalTap(_ => IO(f.inProgress(StreamRoute, "POST") shouldBe 1)).compile.count.unsafeRunSync() shouldBe 2
    f.inProgress(StreamRoute, "POST") shouldBe 0
    f.count(StreamRoute, "POST", "200") shouldBe 1
    f.timed(StreamRoute, "POST") shouldBe true
  }

  it should "not stay in progress when the server never starts the stream" in {
    val f = new Fixture(_ => IO.pure(endless))
    f.http.run(streamRequest).unsafeRunSync()
    f.inProgress(StreamRoute, "POST") shouldBe 0
  }

  it should "end when the client disconnects" in {
    val f = new Fixture(_ => IO.pure(endless))
    EmberServerBuilder.default[IO].withHost(host"127.0.0.1").withPort(port"0").withHttpApp(f.http).withShutdownTimeout(1.second).build
      .use { server =>
        EmberClientBuilder.default[IO].build.use(_.run(streamRequest.withUri(server.baseUri.withPath(streamRequest.uri.path)))
          .use(_.body.take(3).compile.drain *> IO(f.inProgress(StreamRoute, "POST") shouldBe 1))) *>
          (IO.sleep(20.millis) *> IO(f.inProgress(StreamRoute, "POST"))).iterateUntil(_ == 0).timeout(10.seconds)
      }.unsafeRunSync()
    f.timed(StreamRoute, "POST") shouldBe true
  }
}
