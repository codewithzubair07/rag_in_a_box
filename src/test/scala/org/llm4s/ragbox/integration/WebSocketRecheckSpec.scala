package org.llm4s.ragbox.integration

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Resource}
import cats.syntax.all._
import com.comcast.ip4s._
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Server
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.auth._
import org.llm4s.ragbox.config.{AuthConfig, AuthMode, BasicAuthConfig, DatabaseConfig, SecurityConfig}
import org.llm4s.ragbox.routes.WebSocketRoutes
import org.llm4s.ragbox.testkit.PgVectorFixture
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import java.net.http.{HttpClient, WebSocket}
import java.time.Instant
import java.util.concurrent.{CompletableFuture, CompletionStage, ConcurrentLinkedQueue}
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using

/** Open `/ws` connections whose credentials change (#142): the server `Main` runs, over real sockets. */
class WebSocketRecheckSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val ApiKey = "test-api-key-0123456789"

  private def auth(mode: AuthMode, oauth: Option[OAuthConfig] = None): AuthConfig = AuthConfig(
    mode = mode,
    basic = BasicAuthConfig("admin", Some("admin-password-123")),
    oauth = oauth,
    jwtSecret = "jwt-secret-for-websocket-recheck-spec-0123456789",
    jwtSecretExplicitlySet = true,
    jwtExpiration = 3600L,
    passwordHashIterations = 1000 // fast hashing for tests
  )

  private def withServer[A](db: DatabaseConfig, security: SecurityConfig)(test: (Server, RagboxApp) => IO[A]): A =
    (for {
      ds <- pool(db)
      rag <- permissionService(db)
      app <- RagboxApp.resource(testConfig(db).copy(security = security), ds, rag)
      server <- EmberServerBuilder.default[IO]
        .withHost(host"127.0.0.1").withPort(port"0")
        .withHttpWebSocketApp(app.httpApp)
        .withShutdownTimeout(1.second)
        .build
    } yield (server, app)).use(test.tupled).unsafeRunSync()

  /** A connected client: the sources of the ingestion events it got, and the code it was closed with. */
  private final class Client extends WebSocket.Listener {
    private val received = new ConcurrentLinkedQueue[String]
    private val closed = new CompletableFuture[Int]

    override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = {
      received.add(data.toString)
      ws.request(1)
      null
    }
    override def onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage[?] = {
      closed.complete(statusCode)
      null
    }

    def got(source: String): Boolean = received.asScala.exists(_.contains(s""""source":"$source""""))
    def closeCode: Option[Int] = Option.when(closed.isDone)(closed.get)
  }

  private def open(server: Server, token: String): Resource[IO, Client] = connection(server, s"?access_token=$token", None)

  private def connection(server: Server, query: String, cookie: Option[String]): Resource[IO, Client] =
    Resource.make(IO.fromCompletableFuture(IO {
      val client = new Client
      val builder = HttpClient.newHttpClient().newWebSocketBuilder()
      cookie.foreach(builder.header("Cookie", _))
      builder
        .buildAsync(URI.create(s"ws://127.0.0.1:${server.address.getPort}/ws$query"), client)
        .thenApply(ws => (ws, client))
    }))((ws, _) => IO(ws.abort())).map(_._2)

  private def eventually(what: String)(done: => Boolean): IO[Unit] =
    (IO.sleep(50.millis) *> IO(done)).iterateUntil(identity).void
      .timeoutTo(WebSocketRoutes.Heartbeat + 20.seconds, IO(fail(s"never: $what")))

  "An open connection" should "lose the rights its credentials lose" in withContainers { pg =>
    val db = freshDatabase(pg)
    withServer(db, SecurityConfig(apiKey = Some(ApiKey), auth = auth(AuthMode.Basic))) { (server, app) =>
      def jwt(name: String, role: UserRole = UserRole.Admin): IO[(User, String)] =
        app.authService.createUser(name, "a-long-password", role).map { created =>
          val user = created.toOption.get
          (user, app.authService.generateToken(user))
        }
      def token(createdBy: Option[Int], expiresAt: Option[Instant] = None): IO[(AccessToken, String)] =
        app.tokenRegistry.create("token", Set("admin"), None, createdBy, expiresAt)
      def announce(source: String): IO[Unit] =
        app.hub.broadcastToAdmins(WebSocketRoutes.ingestionProgress(source, "running", 0.5))

      for {
        deleted <- jwt("deleted")
        deletedToken <- token(Some(deleted._1.id))
        newPassword <- jwt("new-password")
        demoted <- jwt("demoted")
        promoted <- jwt("promoted", UserRole.User)
        kept <- jwt("kept")
        revoked <- token(None)
        expiring <- token(None, Some(Instant.now().plusSeconds(20)))
        toClose = List(deleted, deletedToken, newPassword, revoked, expiring).map(_._2)
        toKeep = List(promoted._2, kept._2, ApiKey)
        _ <- (toClose.traverse(open(server, _)), toKeep.traverse(open(server, _)), open(server, demoted._2)).tupled.use {
          case (closing, keeping, demotedClient) =>
            val admins = demotedClient :: closing ::: keeping.tail
            for {
              _ <- announce("before")
              _ <- eventually("every administrator gets an event")(admins.forall(_.got("before")))
              _ = keeping.head.got("before") shouldBe false

              _ <- app.userRegistry.delete(deleted._1.id)
              _ <- app.authService.resetPassword(newPassword._1.id, "another-password")
              _ <- app.tokenRegistry.delete(revoked._1.id)
              _ <- connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(
                "UPDATE users SET role = CASE username WHEN 'demoted' THEN 'user' ELSE 'admin' END " +
                  "WHERE username IN ('demoted', 'promoted')"))))
              _ <- eventually("invalid credentials close the connection")(closing.forall(_.closeCode.isDefined))
              _ = closing.flatMap(_.closeCode).distinct shouldBe List(WebSocketRoutes.UnauthorizedCode)

              // All connected within moments of each other; let the last one have its check too
              _ <- IO.sleep(3.seconds)
              _ <- announce("after")
              _ <- eventually("the administrators of now get an event")(keeping.forall(_.got("after")))
              subscribers <- app.hub.subscriberCount
            } yield {
              (demotedClient :: closing).exists(_.got("after")) shouldBe false
              (demotedClient :: keeping).flatMap(_.closeCode) shouldBe empty
              subscribers shouldBe 4
            }
        }
      } yield ()
    }
  }

  it should "be closed when its SSO session ends" in withContainers { pg =>
    val oauth = OAuthConfig(
      OidcProviders.google("id", "secret", "http://localhost/cb"),
      sessionStorage = OAuthSessionStorage.Postgres,
      adminGroups = Set("admins")
    )
    withServer(freshDatabase(pg), SecurityConfig(apiKey = None, auth = auth(AuthMode.OAuth, Some(oauth)))) { (server, app) =>
      val sessions = app.oidc.get.sessions
      val now = System.currentTimeMillis()
      def session(id: String, lifetime: FiniteDuration) =
        OAuthSessionData(id, s"user-$id", None, None, List("admins"), "idp", now + lifetime.toMillis, now)
      def client(id: String) = connection(server, "", Some(s"${oauth.session.cookieName}=$id"))

      List(session("logged-out", 1.hour), session("expired", 20.seconds), session("kept", 1.hour)).traverse_(sessions.createSession) *>
        (client("logged-out"), client("expired"), client("kept")).tupled.use { (loggedOut, expired, kept) =>
          for {
            _ <- app.oidc.get.service.logout("logged-out")
            _ <- eventually("both are closed")(loggedOut.closeCode.isDefined && expired.closeCode.isDefined)
          } yield {
            List(loggedOut, expired).flatMap(_.closeCode) shouldBe List.fill(2)(WebSocketRoutes.UnauthorizedCode)
            kept.closeCode shouldBe None
          }
        }
    }
  }
}
