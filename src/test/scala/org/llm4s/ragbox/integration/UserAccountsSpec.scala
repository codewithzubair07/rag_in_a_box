package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.std.CountDownLatch
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import com.zaxxer.hikari.HikariDataSource
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.headers.Authorization
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.auth._
import org.llm4s.ragbox.config.{AuthConfig, AuthMode, BasicAuthConfig, DatabaseConfig, SecurityConfig}
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.model.CreateChatSessionRequest
import org.llm4s.ragbox.registry.ChatSessionRegistry
import org.llm4s.ragbox.service.ConflictError
import org.llm4s.ragbox.testkit.{LogCapture, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIStringSyntax

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import scala.concurrent.duration._
import scala.util.Using

/** Password users on a real database: the first admin, passwords and their tokens, deletion. */
class UserAccountsSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val AdminPassword = "admin-password-123"
  private val Rounds = 30

  private val auth: AuthConfig = AuthConfig(
    mode = AuthMode.Basic,
    basic = BasicAuthConfig("admin", Some(AdminPassword)),
    oauth = None,
    jwtSecret = "jwt-secret-for-user-accounts-spec-0123456789",
    jwtSecretExplicitlySet = true,
    jwtExpiration = 3600L,
    passwordHashIterations = 1000 // fast hashing for tests
  )

  /** Run `test` against the full HTTP app built over a fresh database. */
  private def withApp[A](db: DatabaseConfig, auth: AuthConfig = this.auth)(test: (HttpApp[IO], RagboxApp) => IO[A]): A =
    (for {
      ds <- pool(db)
      rag <- permissionService(db)
      app <- RagboxApp.resource(testConfig(db).copy(security = SecurityConfig(apiKey = None, auth = auth)), ds, rag)
    } yield app).use(app => WebSocketBuilder2[IO].flatMap(wsb => test(app.httpApp(wsb), app))).unsafeRunSync()

  private def request(method: Method, path: String, token: String, body: Json = Json.Null): Request[IO] = {
    val req = Request[IO](method, Uri.unsafeFromString(path))
      .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))
    if (body.isNull) req else req.withEntity(body)
  }

  private def json(app: HttpApp[IO], req: Request[IO]): IO[(Status, Json)] =
    app.run(req).flatMap(r => r.as[Json].handleError(_ => Json.Null).map(r.status -> _))

  private def status(app: HttpApp[IO], req: Request[IO]): IO[Status] = app.run(req).map(_.status)

  /** The status of an authenticated request with `token`. */
  private def me(app: HttpApp[IO], token: String): IO[Status] =
    status(app, request(Method.GET, "/api/v1/auth/me", token))

  private def login(app: HttpApp[IO], user: String, password: String): IO[String] =
    json(app, Request[IO](Method.POST, Uri.unsafeFromString("/api/v1/auth/login"))
      .withEntity(Json.obj("username" -> user.asJson, "password" -> password.asJson)))
      .map { case (s, body) =>
        withClue(body.noSpaces)(s shouldBe Status.Ok)
        body.hcursor.get[String]("token").toOption.get
      }

  private def changePassword(app: HttpApp[IO], token: String, current: String, next: String): IO[Status] =
    app.run(request(Method.PUT, "/api/v1/auth/password", token,
      Json.obj("currentPassword" -> current.asJson, "newPassword" -> next.asJson))).map(_.status)

  private def execute(ds: HikariDataSource, sql: String): IO[Unit] =
    ConnectionPool.withConnection(ds)(conn => Using.resource(conn.createStatement())(_.execute(sql))).void

  /** Send `request` while `user` is deleted but the delete is not committed: it still signs in, then waits for the outcome. */
  private def duringDelete[A](db: DatabaseConfig, user: User)(request: IO[A]): IO[A] =
    connect(db).use { conn =>
      for {
        _ <- IO.blocking {
          conn.setAutoCommit(false)
          Using.resource(conn.createStatement())(_.executeUpdate(s"DELETE FROM users WHERE id = ${user.id}"))
        }
        answer <- request.start
        _ <- IO.blocking(Using.resource(conn.createStatement()) { st =>
          val rs = st.executeQuery("SELECT count(*) FROM pg_locks WHERE NOT granted")
          rs.next() && rs.getInt(1) > 0
        }).flatTap(_ => IO.sleep(20.millis)).iterateUntil(identity).timeout(30.seconds)
        _ <- IO.blocking(conn.commit())
        answered <- answer.joinWithNever
      } yield answered
    }

  /** Run `ios` at once, released together from a latch. */
  private def together[A](ios: List[IO[A]]): IO[List[A]] =
    CountDownLatch[IO](1).flatMap { start =>
      ios.traverse(io => (start.await *> io).start).flatMap(fibers => start.release *> fibers.traverse(_.joinWithNever))
    }

  // ---------------------------------------------------------------- first admin (#84)

  "Servers starting together on an empty database" should "all come up, with one admin" in withContainers { pg =>
    val username = "first-admin" // only this test's: suites running in parallel log to the same logger
    pool(freshDatabase(pg)).use { ds =>
      LogCapture.of(classOf[AuthService]).use { logs =>
        (1 to Rounds).toList.traverse_ { round =>
          for {
            _ <- execute(ds, "TRUNCATE users CASCADE")
            before <- logs.messages.map(_.size)
            // Each with its own ADMIN_PASSWORD, so it shows which one created the admin
            started <- together((1 to 6).toList.map { i =>
              val config = auth.copy(basic = BasicAuthConfig(username, Some(s"$AdminPassword-$i")))
              UserRegistry(ds).flatMap(AuthService(_, config)).attempt
            })
            users <- UserRegistry(ds).flatMap(_.list())
            logged <- logs.messages.map(_.drop(before))
          } yield withClue(s"round $round: ") {
            started.collect { case Left(e) => e } shouldBe empty
            users.map(u => (u.username, u.role)) shouldBe Seq((username, UserRole.Admin))
            // Only the server that created the admin says its password is the one to use
            logged.count(_.contains(s"'$username' (password from ADMIN_PASSWORD)")) shouldBe 1
          }
        }
      }
    }.unsafeRunSync()
  }

  "Creating the same user twice at once" should "succeed once and say the username exists otherwise" in withContainers { pg =>
    pool(freshDatabase(pg)).use { ds =>
      UserRegistry(ds).flatMap(AuthService(_, auth)).flatMap { service =>
        (1 to Rounds).toList.traverse_ { round =>
          together(List.fill(4)(service.createUser(s"user-$round", "a-long-password", UserRole.User))).map { results =>
            results.count(_.isRight) shouldBe 1
            results.collect { case Left(error) => error } shouldBe List.fill(3)("Username already exists")
          }
        }
      }
    }.unsafeRunSync()
  }

  // ---------------------------------------------------------------- last admin (#88)

  "Deleting the last administrator" should "be refused with 409" in withContainers { pg =>
    withApp(freshDatabase(pg)) { (http, app) =>
      for {
        token <- login(http, "admin", AdminPassword)
        admin <- app.userRegistry.getByUsername("admin").map(_.get)
        bob <- app.authService.createUser("bob", "bob-password-123", UserRole.User).map(_.toOption.get)
        second <- app.authService.createUser("second", "second-password", UserRole.Admin).map(_.toOption.get)
        delete = (id: Int) => json(http, request(Method.DELETE, s"/api/v1/users/$id", token))
        otherAdmin <- delete(second.id)
        lastAdmin <- delete(admin.id)
        user <- delete(bob.id)
        unknown <- delete(99999)
        still <- me(http, token)
      } yield {
        otherAdmin._1 shouldBe Status.NoContent
        lastAdmin._1 shouldBe Status.Conflict
        lastAdmin._2.hcursor.get[String]("error") shouldBe Right("conflict")
        lastAdmin._2.hcursor.get[String]("message") shouldBe Right("The last administrator cannot be deleted")
        user._1 shouldBe Status.NoContent
        unknown._1 shouldBe Status.NotFound
        still shouldBe Status.Ok
      }
    }
  }

  it should "be refused when the administrators are all deleted at once" in withContainers { pg =>
    pool(freshDatabase(pg)).use { ds =>
      UserRegistry(ds).flatMap { registry =>
        (1 to Rounds).toList.traverse_ { round =>
          for {
            _ <- execute(ds, "TRUNCATE users CASCADE")
            admins <- (1 to (2 + round % 3)).toList.traverse(i => registry.create(s"admin-$i", "hash", UserRole.Admin))
            // Half the rounds in the opposite order, so the deletes also start from different rows
            results <- together((if (round % 2 == 0) admins else admins.reverse).map(a => registry.delete(a.id).attempt))
            left <- registry.list()
          } yield withClue(s"round $round: ") {
            left should have size 1
            results.count(_ == Right(true)) shouldBe admins.size - 1
            results.collect { case Left(e) => e } should matchPattern { case List(ConflictError(_)) => }
          }
        }
      }
    }.unsafeRunSync()
  }

  // ---------------------------------------------------------------- a deleted user's access tokens (#97)

  "Deleting a user" should "delete the access tokens they created, and no others" in withContainers { pg =>
    withApp(freshDatabase(pg)) { (http, app) =>
      def createToken(credential: String, name: String): IO[String] =
        json(http, request(Method.POST, "/api/v1/tokens", credential,
          Json.obj("name" -> name.asJson, "scopes" -> Seq("admin").asJson)))
          .map { case (s, body) =>
            withClue(body.noSpaces)(s shouldBe Status.Created)
            body.hcursor.get[String]("token").toOption.get
          }
      for {
        admin <- login(http, "admin", AdminPassword)
        second <- app.authService.createUser("second", "second-password", UserRole.Admin).map(_.toOption.get)
        jwt <- login(http, "second", "second-password")
        own <- createToken(jwt, "own")
        viaToken <- createToken(own, "created with a token")
        others <- createToken(admin, "another user's")
        ownerless <- app.tokenRegistry.create("created with the API_KEY", Set("query"), None, None, None).map(_._2)
        before <- List(jwt, own, viaToken, others, ownerless).traverse(me(http, _))
        deleted <- json(http, request(Method.DELETE, s"/api/v1/users/${second.id}", admin))
        after <- List(jwt, own, viaToken).traverse(me(http, _))
        kept <- List(others, ownerless).traverse(me(http, _))
      } yield {
        before.distinct shouldBe List(Status.Ok)
        withClue(deleted._2.noSpaces)(deleted._1 shouldBe Status.NoContent)
        after.distinct shouldBe List(Status.Unauthorized)
        kept.distinct shouldBe List(Status.Ok)
      }
    }
  }

  it should "answer 409 to a token they create at that moment" in withContainers { pg =>
    val db = freshDatabase(pg)
    withApp(db) { (http, app) =>
      for {
        second <- app.authService.createUser("second", "second-password", UserRole.Admin).map(_.toOption.get)
        jwt <- login(http, "second", "second-password")
        created <- duringDelete(db, second)(json(http, request(Method.POST, "/api/v1/tokens", jwt,
          Json.obj("name" -> "own".asJson, "scopes" -> Seq("query").asJson))))
      } yield {
        created._1 shouldBe Status.Conflict
        created._2.hcursor.get[String]("message") shouldBe Right("The user creating this token has been deleted")
      }
    }
  }

  // ---------------------------------------------------------------- a deleted user's name (#142)

  "A new user with a deleted user's name" should "get none of their chats, queries or permissions, and nobody else gets them" in withContainers { pg =>
    val db = freshDatabase(pg)
    withApp(db, auth.copy(trustedProxyHeaders = true)) { (http, _) =>
      def call(method: Method, path: String, token: String, body: Json = Json.Null): IO[Json] =
        json(http, request(method, path, token, body)).map { case (code, answer) =>
          withClue(s"$method $path: ${answer.noSpaces}: ")(code.isSuccess shouldBe true)
          answer
        }
      def create(admin: String, name: String): IO[Int] =
        call(Method.POST, "/api/v1/users", admin, Json.obj("username" -> name.asJson, "password" -> s"$name-password".asJson))
          .map(_.hcursor.get[Int]("id").toOption.get)
      def names(answer: Json, list: String, field: String): Set[String] =
        answer.hcursor.downField(list).values.get.map(_.hcursor.get[String](field).toOption.get).toSet

      /** What the sender of `sign`ed requests can reach: collections, documents and chats. */
      def reachAs(sign: Request[IO] => Request[IO]): IO[(Set[String], Set[String], Set[String])] = {
        def get(path: String) = json(http, sign(Request[IO](Method.GET, Uri.unsafeFromString(path)))).map(_._2)
        (
          get("/api/v1/collections/accessible").map(names(_, "collections", "path")),
          get("/api/v1/documents").map(names(_, "documents", "id")),
          get("/api/v1/chat/sessions").map(names(_, "sessions", "id"))
        ).tupled
      }
      def reach(token: String) = reachAs(_.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token))))
      /** The user `name` of a gateway that signs in as an administrator. */
      def reachThroughGateway(admin: String, name: String) =
        reachAs(_.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, admin)), Header.Raw(ci"X-User-Id", name)))

      def rate(token: String, query: String): IO[Status] =
        status(http, request(Method.POST, "/api/v1/feedback", token, Json.obj("queryId" -> query.asJson, "rating" -> 5.asJson)))
      /** Who may query `bobs`, by id, and the names the principal list has for those ids. */
      def readers(admin: String): IO[(Set[Int], Set[String])] =
        (call(Method.GET, "/api/v1/collections/bobs", admin), call(Method.GET, "/api/v1/principals/users", admin)).mapN { (coll, users) =>
          val ids = coll.hcursor.get[Set[Int]]("queryableBy").toOption.get
          val listed = users.hcursor.downField("principals").values.get.map(_.hcursor)
          (ids, listed.filter(p => ids(p.get[Int]("id").toOption.get)).map(_.get[String]("externalId").toOption.get).toSet)
        }

      val nothing = (Set("default"), Set("public"), Set.empty[String])
      val query = "11111111-2222-3333-4444-555555555555"
      for {
        admin <- login(http, "admin", AdminPassword)
        bobId <- create(admin, "bob")
        _ <- create(admin, "carol")
        _ <- create(admin, "Bob")
        bob <- login(http, "bob", "bob-password")
        carol <- login(http, "carol", "carol-password")
        upperCase <- login(http, "Bob", "Bob-password")
        _ <- call(Method.POST, "/api/v1/collections", admin, Json.obj("path" -> "bobs".asJson, "queryableBy" -> Seq("user:bob").asJson))
        documents = List(("in-bobs", Some("bobs"), Nil), ("for-bob", None, List("user:bob")), ("public", None, Nil))
        _ <- documents.traverse_ { case (id, collection, readableBy) =>
          call(Method.PUT, s"/api/v1/documents/$id", admin,
            Json.obj("content" -> s"text of $id".asJson, "collection" -> collection.asJson, "readableBy" -> readableBy.asJson))
        }
        chat <- call(Method.POST, "/api/v1/chat/sessions", bob, Json.obj()).map(_.hcursor.downField("session").get[String]("id").toOption.get)
        _ <- connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(
          _.execute(s"INSERT INTO query_logs (id, query_text, user_id, total_latency_ms) VALUES ('$query', 'q', 'bob', 1)"))))
        own <- reach(bob)
        ownRating <- rate(bob, query)
        sameReach <- reachThroughGateway(admin, "bob")
        (idsBefore, namesBefore) <- readers(admin)

        _ <- call(Method.DELETE, s"/api/v1/users/$bobId", admin)
        again <- status(http, request(Method.DELETE, s"/api/v1/users/$bobId", admin))
        gateway <- reachThroughGateway(admin, "bob")
        newBobId <- create(admin, "bob")
        newBob <- login(http, "bob", "bob-password")
        others <- List(newBob, carol, upperCase).traverse(reach)
        oldChat <- status(http, request(Method.GET, s"/api/v1/chat/sessions/$chat", newBob))
        newRating <- rate(newBob, query)

        // Administrators still see it all, and whose it was
        seen <- reach(admin)
        owner <- call(Method.GET, s"/api/v1/chat/sessions/$chat", admin).map(_.hcursor.downField("session").get[String]("ownerId").toOption.get)
        (idsAfter, namesAfter) <- readers(admin)
        // Saving the list as it is shown keeps the collection closed
        _ <- call(Method.PUT, "/api/v1/collections/bobs/permissions", admin, Json.obj("queryableBy" -> namesAfter.asJson))
        (idsSaved, _) <- readers(admin)
        afterSaving <- List(newBob, carol).traverse(reach)

        // Permissions given to the new user are theirs, until they are deleted in turn
        _ <- call(Method.PUT, "/api/v1/collections/bobs/permissions", admin, Json.obj("queryableBy" -> (namesAfter + "user:bob").asJson))
        granted <- reach(newBob)
        _ <- call(Method.DELETE, s"/api/v1/users/$newBobId", admin)
        _ <- create(admin, "bob")
        third <- login(http, "bob", "bob-password").flatMap(reach)
        (_, namesOfBoth) <- readers(admin)
      } yield {
        own shouldBe ((Set("default", "bobs"), Set("public", "in-bobs", "for-bob"), Set(chat)))
        sameReach shouldBe own
        ownRating shouldBe Status.Ok
        namesBefore shouldBe Set("user:bob")

        again shouldBe Status.NotFound
        gateway shouldBe nothing
        others.distinct shouldBe List(nothing)
        oldChat shouldBe Status.NotFound
        newRating shouldBe Status.NotFound

        seen shouldBe ((Set("default", "bobs"), Set("public", "in-bobs", "for-bob"), Set(chat)))
        owner should startWith("user:bob (deleted ")
        namesAfter shouldBe Set(owner)
        idsAfter shouldBe idsBefore
        idsSaved shouldBe idsBefore
        afterSaving.distinct shouldBe List(nothing)

        granted shouldBe ((Set("default", "bobs"), Set("public", "in-bobs"), Set.empty))
        third shouldBe nothing
        namesOfBoth should have size 2
        all(namesOfBoth) should startWith("user:bob (deleted ")
      }
    }
  }

  it should "not get a chat the deleted user started at that moment" in withContainers { pg =>
    val db = freshDatabase(pg)
    withApp(db) { (http, app) =>
      for {
        bob <- app.authService.createUser("bob", "bob-password-123", UserRole.User).map(_.toOption.get)
        jwt <- login(http, "bob", "bob-password-123")
        chat <- duringDelete(db, bob)(json(http, request(Method.POST, "/api/v1/chat/sessions", jwt, Json.obj())))
      } yield {
        chat._1 shouldBe Status.Conflict
        chat._2.hcursor.get[String]("message") shouldBe Right("The user starting this chat has been deleted")
      }
    }
  }

  it should "not get a query of the deleted user that was still running" in withContainers { pg =>
    val db = freshDatabase(pg)
    withApp(db) { (http, app) =>
      def queriesOf(user: Option[String]): IO[Int] = connect(db).use(conn => IO.blocking {
        val rs = conn.createStatement().executeQuery(
          s"SELECT count(*) FROM query_logs WHERE user_id ${user.fold("IS NULL")(u => s"= '$u'")}")
        rs.next()
        rs.getInt(1)
      })
      for {
        bob <- app.authService.createUser("bob", "bob-password-123", UserRole.User).map(_.toOption.get)
        jwt <- login(http, "bob", "bob-password-123")
        // Without an LLM a query fails, and is logged all the same
        query = json(http, request(Method.POST, "/api/v1/query", jwt, Json.obj("question" -> "q".asJson)))
        _ <- query
        before <- queriesOf(Some("bob"))
        _ <- duringDelete(db, bob)(query)
        after <- queriesOf(Some("bob"))
        unnamed <- queriesOf(None)
      } yield {
        before shouldBe 1
        after shouldBe 1 // the one from before: this delete is bare SQL, which renames nothing
        unnamed shouldBe 1
      }
    }
  }

  it should "be possible for a name of any length" in withContainers { pg =>
    pool(freshDatabase(pg)).use { ds =>
      val name = "\uD83D\uDE00" * 240 // `chat_sessions.owner_id` holds 255 characters
      for {
        registry <- UserRegistry(ds)
        user <- registry.create(name, "hash", UserRole.User)
        chats <- ChatSessionRegistry(ds)
        _ <- chats.createSession(CreateChatSessionRequest(), Some(s"user:$name"), Some(user.id))
        _ <- registry.delete(user.id)
        owners <- chats.listSessions().map(_.flatMap(_.ownerId))
      } yield {
        owners should have size 1
        all(owners) should startWith("user:\uD83D\uDE00")
        all(owners) should include("(deleted ")
      }
    }.unsafeRunSync()
  }

  // ---------------------------------------------------------------- tokens and passwords (#83)

  "A JWT" should "stop working when its user changes their password" in withContainers { pg =>
    withApp(freshDatabase(pg)) { (http, _) =>
      // Without pauses, so the old token, the change and the new token mostly share a second
      (1 to 5).toList.foldLeftM(AdminPassword) { (password, round) =>
        val next = s"new-password-$round"
        for {
          old <- login(http, "admin", password)
          other <- login(http, "admin", password)
          before <- me(http, other)
          changed <- changePassword(http, old, password, next)
          afterwards <- List(old, other).traverse(me(http, _))
          ws <- http.run(Request[IO](Method.GET, Uri.unsafeFromString(s"/ws?access_token=$other"))).map(_.status)
          fresh <- login(http, "admin", next).flatMap(me(http, _))
        } yield withClue(s"round $round: ") {
          before shouldBe Status.Ok
          changed shouldBe Status.Ok
          afterwards shouldBe List.fill(2)(Status.Unauthorized)
          ws shouldBe Status.Unauthorized
          fresh shouldBe Status.Ok
          next
        }
      }
    }
  }

  it should "stop working when an administrator resets the password, unlike an access token" in withContainers { pg =>
    withApp(freshDatabase(pg)) { (http, app) =>
      for {
        admin <- login(http, "admin", AdminPassword)
        bob <- app.authService.createUser("bob", "bob-password-123", UserRole.User).map(_.toOption.get)
        old <- login(http, "bob", "bob-password-123")
        rat <- app.tokenRegistry.create("bob's", Set("query"), None, Some(bob.id), None).map(_._2)
        before <- me(http, old)
        reset <- json(http, request(Method.PUT, s"/api/v1/users/${bob.id}/password", admin, Json.obj("password" -> "bob-password-456".asJson)))
        after <- json(http, request(Method.GET, "/api/v1/auth/me", old))
        fresh <- login(http, "bob", "bob-password-456").flatMap(me(http, _))
        accessToken <- me(http, rat)
        adminStill <- me(http, admin)
      } yield {
        before shouldBe Status.Ok
        reset._1 shouldBe Status.Ok
        after._1 shouldBe Status.Unauthorized
        fresh shouldBe Status.Ok
        accessToken shouldBe Status.Ok
        adminStill shouldBe Status.Ok
      }
    }
  }

  /** A token as issued by servers before #83: without the claim about the password. */
  private def previousVersionToken(userId: Int, issuedAt: Instant): String = {
    val iat = issuedAt.getEpochSecond
    def b64(bytes: Array[Byte]) = Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)
    val payload = Json.obj(
      "sub" -> userId.toString.asJson, "username" -> "admin".asJson, "role" -> "admin".asJson,
      "exp" -> (iat + 3600).asJson, "iat" -> iat.asJson,
      "iss" -> auth.jwtIssuer.asJson, "aud" -> auth.jwtAudience.asJson
    )
    val data = Seq("""{"alg":"HS256","typ":"JWT"}""", payload.noSpaces)
      .map(s => b64(s.getBytes(StandardCharsets.UTF_8))).mkString(".")
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(auth.jwtSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
    s"$data.${b64(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)))}"
  }

  it should "keep working after an upgrade until the user's next password change" in withContainers { pg =>
    withApp(freshDatabase(pg)) { (http, app) =>
      for {
        admin <- app.userRegistry.getByUsername("admin").map(_.get)
        old = previousVersionToken(admin.id, Instant.now().minusSeconds(60))
        upgraded <- me(http, old)
        token <- login(http, "admin", AdminPassword)
        _ <- changePassword(http, token, AdminPassword, "new-password-123")
        changed <- me(http, old)
        // Issued by a server of the previous version, still running during a rolling deploy
        rolling <- me(http, previousVersionToken(admin.id, Instant.now()))
      } yield {
        upgraded shouldBe Status.Ok
        changed shouldBe Status.Unauthorized
        rolling shouldBe Status.Ok
      }
    }
  }

  it should "keep working when a login only upgrades the password's hash" in withContainers { pg =>
    val db = freshDatabase(pg)
    withApp(db) { (http, app) =>
      for {
        admin <- app.userRegistry.getByUsername("admin").map(_.get)
        // As stored by a server configured with fewer iterations
        _ <- connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(
          _.execute(s"UPDATE users SET password_hash = '${PasswordHashing.hash(AdminPassword, 10)}'"))))
        token = app.authService.generateToken(admin)
        _ <- login(http, "admin", AdminPassword)
        upgraded <- app.userRegistry.getById(admin.id).map(_.get.passwordHash)
        still <- me(http, token)
      } yield {
        PasswordHashing.needsRehash(upgraded, auth.passwordHashIterations) shouldBe false
        still shouldBe Status.Ok
      }
    }
  }

  "A password reset" should "stand when the old password is used at the same moment" in withContainers { pg =>
    val db = freshDatabase(pg)
    pool(db).use { ds =>
      for {
        registry <- UserRegistry(ds)
        service <- AuthService(registry, auth)
        user <- service.createUser("bob", "old-password-123", UserRole.User).map(_.toOption.get)
        _ <- (1 to Rounds).toList.traverse_ { round =>
          for {
            // A weak hash, so that the login also upgrades it
            _ <- registry.updatePassword(user.id, PasswordHashing.hash("old-password-123", 900))
            logins <- together(List(
              service.resetPassword(user.id, "reset-password-123").as(None),
              service.changePassword(user.id, "old-password-123", "other-password-123").as(None),
              service.authenticate("bob", "old-password-123").map(Some(_))
            ))
            current <- registry.getById(user.id).map(_.get)
            reset <- service.authenticate("bob", "reset-password-123")
          } yield withClue(s"round $round: ") {
            reset shouldBe a[AuthResult.Success]
            logins.flatten.collect { case AuthResult.Success(_, token) => service.validateToken(token) }.foreach {
              case valid: TokenValidationResult.Valid => valid.isForCurrentPassword(current) shouldBe false
              case other => fail(s"unexpected: $other")
            }
          }
        }
      } yield ()
    }.unsafeRunSync()
  }

  "The old default admin password" should "be replaced by one of several servers starting together" in withContainers { pg =>
    val username = "old-admin" // only this test's: suites running in parallel log to the same logger
    pool(freshDatabase(pg)).use { ds =>
      LogCapture.of(classOf[AuthService]).use { logs =>
        for {
          registry <- UserRegistry(ds)
          _ <- registry.create(username, PasswordHashing.hash("admin", 1000), UserRole.Admin)
          services <- together((1 to 6).toList.map { i =>
            AuthService(registry, auth.copy(basic = BasicAuthConfig(username, Some(s"$AdminPassword-$i"))))
          })
          works <- (1 to 6).toList.traverse(i => services.head.authenticate(username, s"$AdminPassword-$i"))
          logged <- logs.messages
        } yield {
          works.count(_.isInstanceOf[AuthResult.Success]) shouldBe 1
          logged.count(m => m.contains(s"'$username'") && m.contains("has been reset to ADMIN_PASSWORD")) shouldBe 1
        }
      }
    }.unsafeRunSync()
  }
}
