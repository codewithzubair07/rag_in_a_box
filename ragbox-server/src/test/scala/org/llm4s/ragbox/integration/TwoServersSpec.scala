package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import org.http4s._
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.headers.{Connection, Location}
import org.http4s.server.Server
import org.llm4s.ragbox.RagboxServer
import org.llm4s.ragbox.auth._
import org.llm4s.ragbox.config.{AppConfig, AuthConfig, AuthMode, BasicAuthConfig, DatabaseConfig, SecurityConfig}
import org.llm4s.ragbox.ingestion.{DatabaseSourceConfig, DirectorySourceConfig, IngestionConfig}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, MockOidcServer, PgVectorFixture, WebSocketClient}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path}
import scala.concurrent.duration._
import scala.util.Using

/** Two complete servers on one database, as `Main` runs them, over HTTP (issue #187). */
class TwoServersSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val OidcPort = 9986
  private val Admins = "ragbox-admins"

  private val dir: Path = Files.createTempDirectory("ragbox-two-servers")
  Files.writeString(dir.resolve("a.txt"), "Text about glaciers.")

  private def run[A](test: IO[A]): A = test.timeoutAndForget(120.seconds).unsafeRunSync()

  private def eventually[A](io: IO[A])(done: A => Boolean): IO[A] =
    (io <* IO.sleep(50.millis)).iterateUntil(done).timeout(30.seconds)

  private def oauth(idp: MockOidcServer): OAuthConfig = OAuthConfig(
    provider = OidcProviderConfig(
      clientId = "test-client-id",
      clientSecret = "test-secret",
      redirectUri = "http://localhost/api/v1/oauth/callback",
      authorizationEndpoint = idp.authorizationEndpoint,
      tokenEndpoint = idp.tokenEndpoint,
      userinfoEndpoint = idp.userinfoEndpoint,
      jwksUri = idp.jwksUri,
      issuer = idp.issuer
    ),
    session = OAuthSessionConfig(cookieSecure = false),
    adminGroups = Set(Admins)
  )

  private def config(db: DatabaseConfig, idp: MockOidcServer, ingestion: IngestionConfig): AppConfig = {
    val base = testConfig(db)
    base.copy(
      server = base.server.copy(port = 0),
      ingestion = ingestion,
      security = SecurityConfig(apiKey = None, auth = AuthConfig(
        mode = AuthMode.OAuth, basic = BasicAuthConfig("admin", None), oauth = Some(oauth(idp)),
        jwtSecret = "jwt-secret-for-two-servers-spec-0123456789", jwtSecretExplicitlySet = true, jwtExpiration = 3600L
      ))
    )
  }

  private def start(config: AppConfig): Resource[IO, Server] =
    RagboxServer(providers = registryFor(FakeEmbeddings(), None)).server(config)

  /** Someone with a browser, whose cookies count on every server, as behind a load balancer. */
  private final class Browser(http: Client[IO], idp: MockOidcServer) {
    private val cookies = oauth(idp).session

    private def request(server: Server, method: Method, path: String): Request[IO] =
      // An idle connection would hold up the server's shutdown
      Request[IO](method, Uri.unsafeFromString(s"http://127.0.0.1:${server.address.getPort}$path")).putHeaders(Connection.close)

    /** Sign in, starting on one server and coming back to another; returns the session cookie's value. */
    def signIn(from: Server, to: Server, subject: String, groups: List[String]): IO[String] =
      for {
        (state, nonce, binding) <- http.run(request(from, Method.GET, "/api/v1/oauth/login")).use { started => IO {
          val params = started.headers.get[Location].get.uri.query.params
          (params("state"), params("nonce"), started.cookies.find(_.name == cookies.preAuthCookieName).get.content)
        }}
        _ <- IO(idp.nextIdToken.set(Some(idp.generateIdToken(subject = subject, groups = groups, nonce = Some(nonce)))))
        session <- http.run(request(to, Method.GET, s"/api/v1/oauth/callback?code=code&state=$state").addCookie(cookies.preAuthCookieName, binding))
          .use(response => IO(response.cookies.find(_.name == cookies.cookieName).get.content))
      } yield session

    def call(server: Server, session: String, method: Method, path: String, body: Option[Json] = None): IO[(Status, Json)] = {
      val base = request(server, method, path).addCookie(cookies.cookieName, session)
      http.run(body.fold(base)(base.withEntity(_))).use(r => r.as[Json].handleError(_ => Json.Null).map(r.status -> _))
    }

    def socket(server: Server, session: String): Resource[IO, WebSocketClient] =
      WebSocketClient.connect(server, cookie = Some(s"${cookies.cookieName}=$session"))
  }

  // Redirects are the browser's to follow, which this one does itself
  private val browser: Resource[IO, (MockOidcServer, Browser)] =
    (MockOidcServer.resource(OidcPort), EmberClientBuilder.default[IO].build).mapN((idp, http) => (idp, new Browser(http, idp)))

  private val docs = IngestionConfig(enabled = true, sources = Seq("docs", "probe").map(DirectorySourceConfig(_, dir.toString, Set("*.txt"))))

  "Two servers" should "share sign-ins, runtime settings and events" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(browser.flatMap { case (idp, someone) =>
      val cfg = config(db, idp, docs)
      start(cfg).flatMap(a => start(cfg).map(b => (someone, a, b)))
    }.use { case (someone, a, b) =>
      for {
        // Begun on one, finished on the other, and valid on both
        admin <- someone.signIn(a, b, "alice", List(Admins))
        user <- someone.signIn(b, a, "bob", Nil)
        me <- List(a, b).traverse(someone.call(_, admin, Method.GET, "/api/v1/auth/me"))
        usersMe <- List(a, b).traverse(someone.call(_, user, Method.GET, "/api/v1/auth/me"))

        changed <- someone.call(a, admin, Method.PUT, "/api/v1/config/runtime", Some(Json.obj("topK" -> Json.fromInt(7))))
        _ <- eventually(someone.call(b, admin, Method.GET, "/api/v1/config/runtime"))(_._2.hcursor.downField("config").get[Int]("topK") == Right(7))

        (onA, onB, usersOnB) <- (someone.socket(a, admin), someone.socket(b, admin), someone.socket(b, user)).tupled.use { case (onA, onB, usersOnB) =>
          def ingest(server: Server, source: String) = someone.call(server, admin, Method.POST, s"/api/v1/ingest/run/$source")
          for {
            // B may not listen yet
            _ <- eventually(ingest(a, "probe"))(_ => onB.got("probe"))
            _ <- ingest(a, "docs").map(_._1 shouldBe Status.Ok)
            _ <- eventually(IO(List(onA, onB).map(_.events("docs").size)))(_.forall(_ >= 2))
            // Events arrive in order: with a later one from the other server, each has all there was about docs
            _ <- List((a, onB), (b, onA)).traverse_ { case (from, to) =>
              IO(to.events("probe").size).flatMap(before => eventually(ingest(from, "probe"))(_ => to.events("probe").size > before))
            }
          } yield (onA, onB, usersOnB)
        }

        loggedOut <- someone.call(b, admin, Method.POST, "/api/v1/oauth/logout")
        after <- List(a, b).traverse(someone.call(_, admin, Method.GET, "/api/v1/auth/me"))
      } yield {
        me.map { case (status, body) => (status, body.hcursor.get[Boolean]("isAdmin")) } shouldBe List.fill(2)((Status.Ok, Right(true)))
        usersMe.map { case (status, body) => (status, body.hcursor.get[Boolean]("isAdmin")) } shouldBe List.fill(2)((Status.Ok, Right(false)))
        changed._1 shouldBe Status.Ok

        // Once each, also on the server that ran it
        onA.events("docs").map(_._1) shouldBe List("running", "completed")
        onB.events("docs") shouldBe onA.events("docs")
        onB.messages.map(_.hcursor.get[String]("type")) should contain(Right("stats_update"))
        usersOnB.messages shouldBe empty

        loggedOut._1 shouldBe Status.Ok
        after.map(_._1) shouldBe List.fill(2)(Status.Unauthorized)
      }
    })
  }

  they should "take over a source whose server stops during its run" in withContainers { pg =>
    val db = freshDatabase(pg)
    // Its query waits for a lock that the test holds
    val gated = IngestionConfig(enabled = true, sources = Seq(DatabaseSourceConfig(
      name = "gated", url = s"${db.connectionString}?ApplicationName=gated-source", user = db.effectiveUser,
      password = db.effectivePassword.reveal, query = "SELECT 'a' AS id, 'text' AS content FROM pg_advisory_lock(42)"
    )))
    run((browser, connect(db)).tupled.use { case ((idp, someone), gate) =>
      def sql(query: String): IO[Int] = IO.blocking(Using.resource(gate.createStatement()) { st =>
        val rs = st.executeQuery(query)
        if (rs.next()) rs.getInt(1) else 0
      })
      start(config(db, idp, gated)).use { b =>
        for {
          _ <- IO.blocking(Using.resource(gate.createStatement())(_.execute("SELECT pg_advisory_lock(42)")))
          (_, stopA) <- start(config(db, idp, gated.copy(runOnStartup = true))).allocated
          _ <- eventually(sql("SELECT count(*) FROM pg_stat_activity WHERE application_name = 'gated-source' AND wait_event = 'advisory'"))(_ == 1)
          admin <- someone.signIn(b, b, "alice", List(Admins))
          refused <- someone.call(b, admin, Method.POST, "/api/v1/ingest/run/gated")
          stopping <- stopA.start
          // The run ends once its query does
          _ <- IO.blocking(Using.resource(gate.createStatement())(_.execute("SELECT pg_advisory_unlock(42)")))
          _ <- stopping.joinWithNever
          ran <- someone.call(b, admin, Method.POST, "/api/v1/ingest/run/gated")
          runs <- someone.call(b, admin, Method.GET, "/api/v1/ingest/runs?source=gated")
        } yield {
          refused._1 shouldBe Status.Conflict
          ran._1 shouldBe Status.Ok
          ran._2.hcursor.get[Option[String]]("error") shouldBe Right(None)
          withClue(runs._2.spaces2)(runs._2.hcursor.downField("runs").values.get.toList.map(_.hcursor.get[String]("state")) shouldBe
            List(Right("succeeded"), Right("cancelled")))
        }
      }
    })
  }
}
