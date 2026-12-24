package org.llm4s.ragbox.integration

import cats.effect.{ExitCode, IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.headers.Connection
import org.http4s.server.Server
import org.llm4s.ragbox.RagboxServer
import org.llm4s.ragbox.config.AppConfig
import org.llm4s.ragbox.testkit.{FakeEmbeddings, FakeLLM, LogCapture, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIStringSyntax

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters._

/**
 * A server with parts of its own: `RagboxServer` with a group lookup and other model providers, over HTTP.
 * The users are named by a trusted proxy.
 */
class GroupLookupSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  /** The other system: what it answers can change, and it records whom it was asked for. */
  private final class Directory {
    @volatile var answer: String => IO[Set[String]] = _ => IO.pure(Set.empty)
    private val calls = new ConcurrentLinkedQueue[String]
    def lookup(userId: String): IO[Set[String]] = IO(calls.add(userId)) *> answer(userId)
    /** Whom it was asked for since the last call of this. */
    def asked: IO[List[String]] = IO { val all = calls.asScala.toList; calls.clear(); all }
  }

  private final class Fixture(client: Client[IO], server: Server) {
    def call(method: Method, path: String, user: Option[String], body: Option[Json] = None, groups: Option[String] = None): IO[(Status, String)] = {
      val request = Request[IO](method, server.baseUri.resolve(Uri.unsafeFromString(path)))
        // An idle connection would hold up the server's shutdown
        .putHeaders(Connection.close, Header.Raw(ci"X-API-Key", "test-api-key"))
        .putHeaders(user.map(u => Header.ToRaw.rawToRaw(Header.Raw(ci"X-User-Id", u))).toSeq*)
        .putHeaders(groups.map(g => Header.ToRaw.rawToRaw(Header.Raw(ci"X-Group-Ids", g))).toSeq*)
      client.run(body.fold(request)(request.withEntity(_))).use(r => r.bodyText.compile.string.map(r.status -> _))
    }
    def admin(method: Method, path: String, body: Json): IO[Unit] =
      call(method, path, None, Some(body)).map { case (status, text) => withClue(text)(status.isSuccess shouldBe true) }
  }

  private val question = "photovoltaic solar panels"

  private def withServer[A](directory: Option[Directory])(test: Fixture => IO[A]): A = withContainers { pg =>
    val llm = Some(FakeLLM())
    val base = testConfig(freshDatabase(pg), llm)
    val config = base.copy(
      server = base.server.copy(host = "127.0.0.1", port = 0),
      security = base.security.copy(auth = base.security.auth.copy(trustedProxyHeaders = true))
    )
    (for {
      server <- RagboxServer(groupLookup = directory.map(d => d.lookup(_)), providers = registryFor(FakeEmbeddings(), llm)).server(config)
      client <- EmberClientBuilder.default[IO].build
    } yield Fixture(client, server)).use { f =>
      f.admin(Method.POST, "/api/v1/collections", Json.obj("path" -> "eng".asJson, "queryableBy" -> List("group:engineering").asJson)) *>
        f.admin(Method.PUT, "/api/v1/documents/solar", Json.obj("content" -> "Photovoltaic solar panels make electricity.".asJson, "collection" -> "eng".asJson)) *>
        directory.traverse_(_.asked) *> test(f)
    }.unsafeRunSync()
  }

  /** Every way for anna to read the document, by what it is called with and an extract of the document in its answer. */
  private def reads(session: String): List[(Method, String, Option[Json], String)] = {
    val query = Some(Json.obj("question" -> question.asJson))
    val message = Some(Json.obj("content" -> question.asJson))
    List(
      (Method.POST, "/api/v1/search", Some(Json.obj("query" -> question.asJson)), "electricity"),
      (Method.POST, "/api/v1/query", query, "electricity"),
      (Method.POST, "/api/v1/query/stream", query, "electricity"),
      (Method.POST, s"/api/v1/chat/sessions/$session/messages", message, "electricity"),
      (Method.POST, s"/api/v1/chat/sessions/$session/messages/stream", message, "electricity"),
      (Method.GET, "/api/v1/documents", None, "\"solar\""),
      (Method.GET, "/api/v1/documents/solar", None, "\"solar\""),
      (Method.GET, "/api/v1/collections", None, "\"eng\""),
      (Method.GET, "/api/v1/collections/accessible", None, "\"eng\""),
      (Method.GET, "/api/v1/collections/eng", None, "\"eng\""),
      (Method.GET, "/api/v1/stats", None, "\"eng\"")
    )
  }

  private def newSession(f: Fixture, user: String): IO[String] =
    f.call(Method.POST, "/api/v1/chat/sessions", Some(user), Some(Json.obj())).map { case (_, text) =>
      io.circe.parser.parse(text).flatMap(_.hcursor.downField("session").get[String]("id")).fold(e => fail(s"$text: $e"), identity)
    }

  "Groups from the lookup" should "give access everywhere, for one call per request, until the next request after they are removed" in {
    val directory = Directory()
    withServer(Some(directory)) { f =>
      for {
        _ <- IO { directory.answer = u => IO.pure(if (u == "anna") Set(" engineering ", " ") else Set.empty) }
        session <- newSession(f, "anna")
        _ <- directory.asked
        _ <- reads(session).traverse_ { case (method, path, body, extract) =>
          for {
            (status, text) <- f.call(method, path, Some("anna"), body)
            asked <- directory.asked
          } yield withClue(s"$method $path: $text\n") {
            status shouldBe Status.Ok
            text should include(extract)
            asked shouldBe List("anna")
          }
        }
        // The check repeated for each document while it is locked uses the same groups
        (_, deleted) <- f.call(Method.DELETE, "/api/v1/documents/batch", Some("anna"), Some(Json.obj("documentIds" -> List("x", "y").asJson)))
        asked <- directory.asked
        (_, me) <- f.call(Method.GET, "/api/v1/auth/me", Some("anna"), groups = Some("staff"))
        (_, bob) <- f.call(Method.GET, "/api/v1/documents", Some("bob"))
        _ <- IO { directory.answer = _ => IO.pure(Set.empty) }
        own <- newSession(f, "anna")
        _ <- reads(own).traverse_ { case (method, path, body, extract) =>
          f.call(method, path, Some("anna"), body).map { case (_, text) => withClue(s"$method $path: ")(text should not include extract) }
        }
        (gone, _) <- f.call(Method.GET, "/api/v1/documents/solar", Some("anna"))
        (_, found) <- f.call(Method.POST, "/api/v1/search", Some("anna"), Some(Json.obj("query" -> question.asJson)))
      } yield {
        asked shouldBe List("anna")
        me should include(""""groups":["engineering","staff"]""")
        bob should not include "solar"
        gone shouldBe Status.NotFound
        found should not include "electricity"
      }
    }
  }

  "A lookup that fails" should "refuse each request of a user, and tell only the log why" in {
    val directory = Directory()
    withServer(Some(directory)) { f =>
      LogCapture.of("org.llm4s.ragbox.auth.PermissionContext").use { log =>
        for {
          session <- newSession(f, "anna")
          _ <- IO { directory.answer = _ => IO.raiseError(new RuntimeException("ldap://internal-host refused")) }
          // Also with a group from the sign-in that would be enough
          _ <- reads(session).traverse_ { case (method, path, body, _) =>
            f.call(method, path, Some("anna"), body, groups = Some("engineering")).map { case (status, text) =>
              withClue(s"$method $path: ") {
                status shouldBe Status.ServiceUnavailable
                text shouldBe """{"error":"service_unavailable","message":"Your permissions could not be checked. Try again later","details":null}"""
              }
            }
          }
          causes <- log.causes
          _ <- IO { directory.answer = _ => IO.pure(Set.empty) }
          (_, kept) <- f.call(Method.GET, s"/api/v1/chat/sessions/$session", Some("anna"))
        } yield {
          causes should contain("ldap://internal-host refused")
          // No message was stored for the refused ones
          kept should include(""""messages":[]""")
        }
      }
    }
  }

  "Administrators" should "not be looked up, nor a WebSocket's user" in {
    val directory = Directory()
    directory.answer = _ => IO.raiseError(new RuntimeException("down"))
    withServer(Some(directory)) { f =>
      for {
        (admin, _) <- f.call(Method.GET, "/api/v1/documents/solar", None)
        _ <- f.call(Method.GET, "/ws", Some("anna"))
        asked <- directory.asked
      } yield {
        admin shouldBe Status.Ok
        asked shouldBe Nil
      }
    }
  }

  "Without a lookup" should "only the sign-in's groups count" in withServer(None) { f =>
    for {
      (without, _) <- f.call(Method.GET, "/api/v1/documents/solar", Some("anna"))
      (withGroup, _) <- f.call(Method.GET, "/api/v1/documents/solar", Some("anna"), groups = Some("engineering"))
    } yield {
      without shouldBe Status.NotFound
      withGroup shouldBe Status.Ok
    }
  }

  "RagboxServer.run" should "apply the migrations of the configured database and end, with --migrate-only" in withContainers { pg =>
    val db = freshDatabase(pg, migrate = false)
    val migrated = (RagboxServer(config = IO.pure(testConfig(db))).run(List(RagboxServer.MigrateOnlyFlag)),
      connect(db).use(c => IO.blocking(c.createStatement().executeQuery("SELECT 1 FROM document_registry").next()))).tupled
    migrated.unsafeRunSync() shouldBe (ExitCode.Success, false)
  }

  it should "refuse unknown arguments and invalid configuration" in {
    val config: AppConfig = org.llm4s.ragbox.testkit.TestFixtures.testAppConfig
    RagboxServer(config = IO.pure(config)).run(List("--other")).unsafeRunSync() shouldBe ExitCode(2)
    val invalid = config.copy(llm = config.llm.copy(model = "fake/m", auth = Map("token-file" -> "/none")))
    // The providers passed in are those the configuration is checked with
    RagboxServer(config = IO.pure(invalid), providers = registryFor(FakeEmbeddings(), Some(FakeLLM()))).run(Nil).attempt.unsafeRunSync()
      .left.toOption.get.getMessage should include("LLM provider 'fake' does not support workload identity")
  }
}
