package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.llmconnect.provider.{AnthropicProvider, OpenAICompatibleProvider}
import org.llm4s.llmconnect.spi.ProviderDescriptor
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.config.{AppConfig, ServerRole}
import org.llm4s.ragbox.testkit.{LogCapture, PgVectorFixture}
import org.llm4s.testkit.FakeTokenExchangeServer
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIStringSyntax
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.slf4j.Slf4jFactory

import java.nio.file.{Files, Path}

/** The answer LLM with workload identity and no API key, through the full application (#178). */
class LlmWorkloadIdentitySpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private given LoggerFactory[IO] = Slf4jFactory.create[IO]

  private final class Fixture(http: HttpApp[IO], val provider: FakeTokenExchangeServer, val tokenFile: Path) {
    def writeToken(token: String): IO[Unit] = IO.blocking(Files.writeString(tokenFile, token + "\n")).void
    def send(method: Method, path: String, body: Option[Json] = None): IO[(Status, String)] = {
      val req = Request[IO](method, Uri.unsafeFromString(path)).putHeaders(Header.Raw(ci"X-API-Key", "test-api-key"))
      http.run(body.fold(req)(req.withEntity(_))).flatMap(r => r.as[String].map(r.status -> _))
    }
    def ask(path: String = "/api/v1/query"): IO[(Status, String)] =
      send(Method.POST, path, Some(Json.obj("question" -> "solar panels".asJson)))
    /** The identity tokens presented to the token endpoint. */
    def presented: Seq[String] = provider.exchanges.flatMap(e => e.get("subject_token").orElse(e.get("assertion")))
  }

  private def compatible(server: FakeTokenExchangeServer, tokenFile: Path)(c: AppConfig): AppConfig =
    c.copy(llm = c.llm.copy(
      model = "openai-compatible/llama",
      baseUrl = Some(s"${server.baseUrl}/serving-endpoints"),
      auth = Map(
        "identityTokenFile" -> tokenFile.toString,
        "tokenUrl" -> s"${server.baseUrl}${FakeTokenExchangeServer.TokenPath}",
        "clientId" -> "client-1",
        "scope" -> "all-apis"
      )
    ))

  private def anthropic(server: FakeTokenExchangeServer, tokenFile: Path)(c: AppConfig): AppConfig =
    c.copy(llm = c.llm.copy(
      model = "anthropic/claude-sonnet-4-5",
      baseUrl = Some(server.baseUrl),
      auth = Map("identityTokenFile" -> tokenFile.toString, "federationRuleId" -> "fdrl_1", "organizationId" -> "org-1")
    ))

  /** The application without any API key, and with one document; the token file is not written yet. */
  private def withFixture[A](
    configure: (FakeTokenExchangeServer, Path) => AppConfig => AppConfig = compatible,
    provider: ProviderDescriptor = OpenAICompatibleProvider
  )(test: Fixture => IO[A]): A = withContainers { pg =>
    val db = freshDatabase(pg)
    val server = FakeTokenExchangeServer.start()
    val tokenFile = Files.createTempDirectory("ragbox-identity").resolve("token")
    val change = configure(server, tokenFile)
    try (for {
      live <- liveService(db, configure = change, provider = Some(provider))
      app <- RagboxApp.resource(change(testConfig(db)), live.dataSource, live.service)
    } yield (live, app)).use { case (live, app) =>
      live.service.ingestDocument("Solar panels convert sunlight.", "solar") *>
        WebSocketBuilder2[IO].flatMap(wsb => test(new Fixture(app.httpApp(wsb), server, tokenFile)))
    }.unsafeRunSync()
    finally server.close()
  }

  "An openai-compatible LLM" should "answer with an exchanged token, and use a new token file without a restart" in withFixture() { f =>
    f.provider.setExpiresIn(0)
    for {
      _ <- f.writeToken("identity-one")
      first <- f.ask()
      _ <- f.writeToken("identity-two")
      streamed <- f.ask("/api/v1/query/stream")
    } yield {
      first._1 shouldBe Status.Ok
      first._2 should include("hello")
      streamed._2 should (include("event: complete") and include("hello"))
      f.presented shouldBe Seq("identity-one", "identity-two")
      f.provider.exchanges.head should contain allOf ("client_id" -> "client-1", "scope" -> "all-apis")
      f.provider.apiAuthorizations shouldBe Seq("Bearer t1", "Bearer t2")
    }
  }

  it should "exchange once while the token is valid" in withFixture() { f =>
    f.writeToken("identity-one") *> f.ask().replicateA_(3).map(_ => f.presented shouldBe Seq("identity-one"))
  }

  it should "be not ready until its token file is there" in withFixture() { f =>
    def ready = f.send(Method.GET, "/health/ready")
    for {
      before <- ready
      _ <- f.writeToken("identity-one")
      after <- ready
    } yield {
      before._1 shouldBe Status.ServiceUnavailable
      before._2 should (include("LLM_AUTH_IDENTITY_TOKEN_FILE") and not include f.tokenFile.toString)
      after._1 shouldBe Status.Ok
      after._2 should not include "No API keys configured"
      // Readiness only reads the file
      f.presented shouldBe empty
    }
  }

  it should "not matter to a worker, which answers no questions" in withFixture((server, file) => c =>
    compatible(server, file)(c).copy(server = c.server.copy(role = ServerRole.Worker))
  )(_.send(Method.GET, "/health/ready").map(_._1 shouldBe Status.Ok))

  it should "be shown as configured, with the method but nothing secret" in withFixture() { f =>
    for {
      _ <- f.writeToken("identity-one")
      shown <- List("/api/v1/config", "/api/v1/visibility/config").traverse(f.send(Method.GET, _))
      providers <- f.send(Method.GET, "/api/v1/config/providers")
    } yield {
      shown.foreach { case (status, body) =>
        status shouldBe Status.Ok
        body should include(""""authMethod":"workload_identity"""")
      }
      val listed = io.circe.parser.parse(providers._2).toOption.get.hcursor.downField("llmProviders").downArray
      listed.get[String]("name") shouldBe Right("openai-compatible")
      listed.get[Boolean]("configured") shouldBe Right(true)
      listed.get[Seq[String]]("models") shouldBe Right(Seq("fake-model"))
      (providers :: shown).foreach { case (_, body) =>
        Seq("identity-one", "Bearer", "client-1", f.tokenFile.toString).foreach(body should not include _)
      }
    }
  }

  /** The token endpoint refuses the token and quotes it; neither clients nor the log may see it. */
  private def refused(f: Fixture) = {
    val token = "identity-quoted-back"
    f.provider.setSubjectValidator(t => Left(s"rejected assertion $t"))
    LogCapture.of(org.slf4j.Logger.ROOT_LOGGER_NAME).use { log =>
      for {
        _ <- f.writeToken(token)
        answer <- f.ask()
        stream <- f.ask("/api/v1/query/stream")
        providers <- f.send(Method.GET, "/api/v1/config/providers")
        logged <- (log.messages, log.causes).mapN(_ ++ _)
      } yield {
        f.presented.distinct shouldBe Seq(token)
        answer._1 shouldBe Status.InternalServerError
        stream._2 should include("event: error")
        Seq(answer, stream, providers).foreach(_._2 should (not include token and not include "rejected"))
        logged.filter(_.contains(token)) shouldBe empty
        logged
      }
    }
  }

  it should "not leak its identity token when the token endpoint quotes it" in withFixture() { f =>
    // The log says why, without the token
    refused(f).map(logged => logged.exists(_.contains("token endpoint rejected the identity token")) shouldBe true)
  }

  "An Anthropic LLM" should "answer with an exchanged token" in withFixture(anthropic, AnthropicProvider) { f =>
    for {
      _ <- f.writeToken("identity-one")
      answer <- f.ask()
    } yield {
      answer._1 shouldBe Status.Ok
      f.presented shouldBe Seq("identity-one")
      f.provider.apiAuthorizations shouldBe Seq("Bearer t1")
    }
  }

  it should "not leak its identity token when the token endpoint quotes it" in withFixture(anthropic, AnthropicProvider)(refused)
}
