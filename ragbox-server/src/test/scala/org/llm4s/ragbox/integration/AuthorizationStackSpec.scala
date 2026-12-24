package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.headers.Authorization
import org.http4s.multipart.{Multiparts, Part}
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.auth.AccessTokenRegistry
import org.llm4s.ragbox.config.{ApiKeysConfig, AppConfig, AuthConfig, AuthMode, BasicAuthConfig, DatabaseConfig, EmbeddingConfig, SecurityConfig}
import org.llm4s.ragbox.db.AdvisoryLock
import org.llm4s.ragbox.ingestion.IngestionLock
import org.llm4s.ragbox.service.DocumentLock
import org.llm4s.security.Secret
import org.llm4s.ragbox.routes.RouteTemplates
import org.llm4s.ragbox.testkit.{FakeEmbeddings, FakeLLM, LogCapture, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIStringSyntax

import java.sql.Statement
import scala.concurrent.duration._
import scala.util.Using

/**
 * Authorization (#13) through the full application stack over pgvector: admin-only endpoints,
 * filtered read paths, identity from the authenticated principal (header spoofing ignored,
 * trusted-proxy mode), and chat session ownership.
 */
class AuthorizationStackSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val ApiKey = "authz-api-key-0123456789"
  private val AdminPassword = "admin-password-123"

  private def security(trusted: Boolean = false): SecurityConfig = SecurityConfig(
    apiKey = Some(ApiKey),
    allowAdminHeader = trusted,
    auth = AuthConfig(
      mode = AuthMode.Basic,
      basic = BasicAuthConfig("admin", Some(AdminPassword)),
      oauth = None,
      jwtSecret = "jwt-secret-for-authz-stack-spec-0123456789",
      jwtSecretExplicitlySet = true,
      jwtExpiration = 3600L,
      trustedProxyHeaders = trusted
    )
  )

  /** The app, plus JWTs for the users alice and bob (both role `user`). */
  private final case class Fixture(app: HttpApp[IO], db: DatabaseConfig, alice: String, bob: String) {
    def run(req: Request[IO]): IO[(Status, Json)] =
      app.run(req).flatMap(r => r.as[Json].handleError(_ => Json.Null).map(r.status -> _))
    def status(req: Request[IO]): IO[Status] = app.run(req).map(_.status)
  }

  private def withFixture[A](trusted: Boolean = false, llm: Option[FakeLLM] = None, configure: AppConfig => AppConfig = identity)(test: Fixture => IO[A]): A =
    withContainers { pg =>
      val db = freshDatabase(pg)
      (for {
        ds <- pool(db)
        rag <- ragService(db, llm = llm, configure = configure)
        app <- RagboxApp.resource(configure(testConfig(db, llm)).copy(security = security(trusted)), ds, rag)
      } yield app).use { ragbox =>
        for {
          wsb <- WebSocketBuilder2[IO]
          http = ragbox.httpApp(wsb)
          _ <- List("alice", "bob").traverse_ { u =>
            http.run(asAdmin(post("/api/v1/users", Json.obj(
              "username" -> u.asJson, "password" -> s"$u-password".asJson, "role" -> "user".asJson))))
              .map(r => r.status shouldBe Status.Created)
          }
          alice <- login(http, "alice")
          bob <- login(http, "bob")
          result <- test(Fixture(http, db, alice, bob))
        } yield result
      }.unsafeRunSync()
    }

  private def login(app: HttpApp[IO], user: String): IO[String] =
    app.run(post("/api/v1/auth/login", Json.obj("username" -> user.asJson, "password" -> s"$user-password".asJson)))
      .flatMap(_.as[Json]).map(_.hcursor.get[String]("token").toOption.get)

  private def req(method: Method, path: String): Request[IO] = Request[IO](method, Uri.unsafeFromString(path))
  private def get(path: String): Request[IO] = req(Method.GET, path)
  private def post(path: String, body: Json): Request[IO] = req(Method.POST, path).withEntity(body)
  private def put(path: String, body: Json): Request[IO] = req(Method.PUT, path).withEntity(body)
  private def asAdmin(r: Request[IO]): Request[IO] = r.putHeaders(Header.Raw(ci"X-API-Key", ApiKey))
  private def as(token: String)(r: Request[IO]): Request[IO] =
    r.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))
  private def withUserHeaders(user: String, groups: String = "")(r: Request[IO]): Request[IO] =
    r.putHeaders(Header.Raw(ci"X-User-Id", user), Header.Raw(ci"X-Group-Ids", groups))

  /** `public` (anyone) and `secret` (alice only), each with one document about solar panels. */
  private def seed(f: Fixture): IO[Unit] =
    for {
      _ <- f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> "public".asJson))))
        .map(_ shouldBe Status.Created)
      _ <- f.status(asAdmin(post("/api/v1/collections", Json.obj(
        "path" -> "secret".asJson, "queryableBy" -> List("user:alice").asJson))))
        .map(_ shouldBe Status.Created)
      _ <- List("public", "secret").traverse_ { c =>
        f.status(asAdmin(put(s"/api/v1/documents/doc-$c", Json.obj(
          "content" -> s"Photovoltaic solar panels convert sunlight into electricity ($c).".asJson,
          "collection" -> c.asJson
        )))).map(_ shouldBe Status.Created)
      }
    } yield ()

  private def searchIds(f: Fixture, r: Request[IO] => Request[IO]): IO[Set[String]] =
    f.run(r(post("/api/v1/search", Json.obj("query" -> "solar panels sunlight electricity".asJson, "topK" -> 10.asJson))))
      .map { case (s, body) =>
        s shouldBe Status.Ok
        body.hcursor.downField("results").values.toList.flatten.flatMap(_.hcursor.get[String]("documentId").toOption).toSet
      }

  // ------------------------------------------------------------ the embedding provider's address

  private val otherProvider: AppConfig => AppConfig = _.copy(
    embedding = EmbeddingConfig("keyed", FakeEmbeddings.Model, None), apiKeys = ApiKeysConfig.of("keyed" -> Some(Secret("k")))
  )

  "The address of the index's embedding provider" should "be shown to administrators only" in withFixture(configure = otherProvider) { f =>
    def body(r: Request[IO]) = f.app.run(r).flatMap(_.bodyText.compile.string)
    val paths = RouteTemplates.all.collect { case (Method.GET, path) if path != "/ws" => path.replaceAll("\\{\\w+}", "doc-public") }
    for {
      _ <- seed(f)
      _ <- connect(f.db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.executeUpdate(
        "UPDATE search_indexes SET embedding_provider = 'openai', embedding_base_url = 'https://gateway.internal/v1'"
      ))))
      shown <- body(asAdmin(get("/api/v1/visibility/config")))
      _ <- IO(shown should include("STILL SENT to openai at https://gateway.internal/v1"))
      refused <- f.status(as(f.alice)(get("/api/v1/visibility/config")))
      _ <- IO(refused shouldBe Status.Forbidden)
      _ <- searchIds(f, as(f.alice))
      answers <- paths.toList.traverse(path => body(as(f.alice)(get(path))).map(path -> _))
    } yield answers.filter(_._2.contains("gateway.internal")).map(_._1) shouldBe Nil
  }

  // ------------------------------------------------------------ access lost while waiting

  "A write that waits for a document's lock" should "be refused if the caller loses access meanwhile" in withFixture() { f =>
    def onDatabase[A](run: Statement => A): IO[A] =
      connect(f.db).use(conn => IO.blocking(Using.resource(conn.createStatement())(run)))
    def moveTo(collection: String) =
      onDatabase(_.executeUpdate(s"UPDATE document_registry SET collection = '$collection' WHERE document_id = 'doc-public'"))
    /** The document's registry entry and vectors. */
    val stored: IO[List[List[String]]] = onDatabase { stmt =>
      List("SELECT r::text FROM document_registry r ORDER BY 1", s"SELECT e::text FROM ${f.db.tableName} e ORDER BY 1").map { query =>
        val rs = stmt.executeQuery(query)
        Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
      }
    }
    /** A session of the server's lock pool is trying to take a document's lock. */
    val waiting: IO[Boolean] = onDatabase(_.executeQuery(
      """SELECT 1 FROM pg_stat_activity WHERE datname = current_database()
        |AND application_name = 'ragbox-document-lock' AND query LIKE '%pg_try_advisory_lock(%'""".stripMargin).next())

    /** Bob's `request`, sent while another server holds the document, which then becomes secret. */
    def afterLosingAccess(request: Request[IO]): IO[(Status, Json)] =
      for {
        _ <- moveTo("public")
        sent <- AdvisoryLock.waitFor(IngestionLock.dedicatedConnections(f.db), DocumentLock.key("doc-public"), 10.millis).use(_ =>
          f.run(as(f.bob)(request)).start <*
            (IO.sleep(20.millis) *> waiting).iterateUntil(identity).timeout(30.seconds) <*
            moveTo("secret"))
        before <- stored
        response <- sent.joinWithNever
        after <- stored
        _ <- IO(after shouldBe before)
      } yield response

    for {
      _ <- seed(f)
      update <- afterLosingAccess(put("/api/v1/documents/doc-public", Json.obj("content" -> "Overwritten.".asJson, "collection" -> "public".asJson)))
      _ <- IO(update._1 shouldBe Status.Forbidden)
      delete <- afterLosingAccess(req(Method.DELETE, "/api/v1/documents/doc-public"))
      _ <- IO(delete._1 shouldBe Status.Forbidden)
      batch <- afterLosingAccess(req(Method.DELETE, "/api/v1/documents").withEntity(Json.obj("documentIds" -> List("doc-public").asJson)))
      _ <- IO(batch._1 shouldBe Status.Ok)
      _ <- IO(batch._2.hcursor.get[List[String]]("failedIds") shouldBe Right(List("doc-public")))
      _ <- IO(batch._2.hcursor.get[Int]("deletedCount") shouldBe Right(0))
    } yield ()
  }

  // ------------------------------------------------------------ admin-only endpoints

  "Admin endpoints" should "answer 403 to a non-admin user and work for an admin" in withFixture() { f =>
    val adminOnly: List[Request[IO]] = List(
      post("/api/v1/collections", Json.obj("path" -> "bobs".asJson)),
      put("/api/v1/collections/public/permissions", Json.obj("queryableBy" -> List("user:bob").asJson)),
      req(Method.DELETE, "/api/v1/collections/public"),
      post("/api/v1/principals/users", Json.obj("externalId" -> "x".asJson)),
      get("/api/v1/principals/users"),
      put("/api/v1/config/runtime", Json.obj("systemPrompt" -> "pwned".asJson)),
      get("/api/v1/config/runtime/history"),
      put("/api/v1/collections/public/config", Json.obj("strategy" -> "simple".asJson)),
      req(Method.DELETE, "/api/v1/collections/public/config"),
      post("/api/v1/experiments", Json.obj("name" -> "x".asJson)),
      get("/api/v1/experiments"),
      post("/api/v1/ingest/run", Json.obj()),
      post("/api/v1/ingest/directory", Json.obj("path" -> "/etc".asJson)),
      get("/api/v1/ingest/status"),
      get("/api/v1/ingest/runs"),
      req(Method.DELETE, "/api/v1/documents?all=true"),
      post("/api/v1/sync", Json.obj("keepDocumentIds" -> List.empty[String].asJson)),
      get("/api/v1/sync/status"),
      post("/api/v1/users", Json.obj("username" -> "eve".asJson, "password" -> "x".asJson)),
      get("/api/v1/users"),
      post("/api/v1/tokens", Json.obj("name" -> "x".asJson, "scopes" -> List("admin").asJson)),
      get("/api/v1/tokens"),
      get("/api/v1/visibility/stats"),
      get("/api/v1/visibility/chunks"),
      get("/api/v1/index"),
      get("/api/v1/index/estimate"),
      post("/api/v1/index/rebuild", Json.obj()),
      put("/api/v1/index/1/pause", Json.obj()),
      put("/api/v1/index/1/resume", Json.obj()),
      put("/api/v1/index/1/activate", Json.obj()),
      req(Method.DELETE, "/api/v1/index/1"),
      get("/api/v1/analytics/queries"),
      get("/api/v1/analytics/queries/summary"),
      get("/api/v1/analytics/suggestions")
    )
    for {
      _ <- seed(f)
      bob <- adminOnly.traverse(r => f.status(as(f.bob)(r)).map(r.method.name + " " + r.uri.renderString -> _))
      adminReads <- List("/api/v1/principals/users", "/api/v1/visibility/stats", "/api/v1/analytics/queries",
        "/api/v1/ingest/status", "/api/v1/ingest/runs", "/api/v1/config/runtime/history", "/api/v1/experiments", "/api/v1/users")
        .traverse(p => f.status(asAdmin(get(p))).map(p -> _))
      bobReadsRuntime <- f.status(as(f.bob)(get("/api/v1/config/runtime")))
    } yield {
      bob.filterNot(_._2 == Status.Forbidden) shouldBe empty
      adminReads.filterNot(_._2 == Status.Ok) shouldBe empty
      bobReadsRuntime shouldBe Status.Ok
    }
  }

  "An index" should "be rebuilt, switched to and removed through the API" in withFixture() { f =>
    def activate(id: Int, evenIfIncomplete: Boolean) = f.run(asAdmin(put(s"/api/v1/index/$id/activate", Json.obj("evenIfIncomplete" -> evenIfIncomplete.asJson))))
    def remove(id: String) = f.status(asAdmin(req(Method.DELETE, s"/api/v1/index/$id")))
    for {
      _ <- seed(f)
      estimate <- f.run(asAdmin(get("/api/v1/index/estimate")))
      _ <- IO((estimate._1, estimate._2.hcursor.get[Int]("documents"), estimate._2.hcursor.get[String]("address")) shouldBe (Status.Ok, Right(2), Right(FakeEmbeddings.DefaultUrl)))
      said = List("embeddingProvider", "address", "embeddingModel").map(name => name -> estimate._2.hcursor.downField(name).focus.get)
      elsewhere <- said.traverse { case (name, _) => f.status(asAdmin(post("/api/v1/index/rebuild", Json.obj(name -> "other".asJson)))) }
      _ <- IO(elsewhere.distinct shouldBe List(Status.Conflict))
      started <- f.run(asAdmin(post("/api/v1/index/rebuild", Json.obj(said*))))
      id = started._2.hcursor.get[Int]("id").toOption.get
      _ <- IO((started._1, started._2.hcursor.get[String]("state"), started._2.hcursor.get[Int]("waiting")) shouldBe (Status.Accepted, Right("building"), Right(2)))
      again <- f.status(asAdmin(post("/api/v1/index/rebuild", Json.obj())))
      paused <- f.run(asAdmin(put(s"/api/v1/index/$id/pause", Json.obj())))
      resumed <- f.run(asAdmin(put(s"/api/v1/index/$id/resume", Json.obj())))
      _ <- IO((again, paused._2.hcursor.get[Boolean]("paused"), resumed._2.hcursor.get[Boolean]("paused")) shouldBe (Status.Conflict, Right(true), Right(false)))
      // No background task runs here, so nothing is in it
      early <- activate(id, evenIfIncomplete = false)
      _ <- IO((early._1, early._2.hcursor.get[String]("message").toOption.get) should matchPattern { case (Status.Conflict, m: String) if m.contains("2 documents") => })
      switched <- activate(id, evenIfIncomplete = true)
      _ <- IO((switched._1, switched._2.hcursor.get[String]("state")) shouldBe (Status.Ok, Right("active")))
      back <- activate(1, evenIfIncomplete = false)
      states <- f.run(asAdmin(get("/api/v1/index"))).map(_._2.hcursor.downField("indexes").values.get.map(_.hcursor.get[String]("state").toOption.get))
      _ <- IO((back._1, states) shouldBe (Status.Ok, Vector("active", "retired")))
      statuses <- List("1", id.toString, "99", "x").traverse(remove)
      _ <- IO(statuses shouldBe List(Status.Conflict, Status.Conflict, Status.NotFound, Status.NotFound))
      _ <- connect(f.db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute("UPDATE search_indexes SET state_since = now() - interval '61 seconds'"))))
      removed <- remove(id.toString)
      found <- searchIds(f, asAdmin)
    } yield (removed, found) shouldBe (Status.NoContent, Set("doc-public", "doc-secret"))
  }

  "The API" should "deny access tokens without the admin scope outside their scopes" in withFixture() { f =>
    for {
      created <- f.run(asAdmin(post("/api/v1/tokens", Json.obj("name" -> "q".asJson, "scopes" -> List("query").asJson))))
      token = created._2.hcursor.get[String]("token").toOption.get
      config <- f.status(as(token)(get("/api/v1/config")))
      chunking <- f.status(as(token)(get("/api/v1/chunking/strategies")))
      collection <- f.status(as(token)(get("/api/v1/collections/public")))
      me <- f.status(as(token)(get("/api/v1/auth/me")))
    } yield {
      config shouldBe Status.Forbidden
      chunking shouldBe Status.Forbidden
      collection shouldBe Status.Forbidden
      me shouldBe Status.Ok
    }
  }

  // ------------------------------------------------------------ read filtering

  "Read paths" should "only show a user the collections and documents they may query" in withFixture() { f =>
    def collections(r: Request[IO] => Request[IO]) =
      f.run(r(get("/api/v1/collections"))).map(_._2.hcursor.get[List[String]]("collections").toOption.get.toSet)
    def documents(r: Request[IO] => Request[IO]) =
      f.run(r(get("/api/v1/documents"))).map(_._2.hcursor.downField("documents").values.toList.flatten
        .flatMap(_.hcursor.get[String]("id").toOption).toSet)
    for {
      _ <- seed(f)
      bobCollections <- collections(as(f.bob))
      aliceCollections <- collections(as(f.alice))
      adminCollections <- collections(asAdmin)
      bobDocs <- documents(as(f.bob))
      aliceDocs <- documents(as(f.alice))
      bobGetsSecretDoc <- f.status(as(f.bob)(get("/api/v1/documents/doc-secret")))
      bobGetsSecretCollection <- f.status(as(f.bob)(get("/api/v1/collections/secret")))
      aliceGetsSecretCollection <- f.status(as(f.alice)(get("/api/v1/collections/secret")))
      bobWritesSecret <- f.status(as(f.bob)(put("/api/v1/documents/doc-bob", Json.obj(
        "content" -> "bob was here".asJson, "collection" -> "secret".asJson))))
      bobDeletesSecret <- f.status(as(f.bob)(req(Method.DELETE, "/api/v1/documents/doc-secret")))
      bobAccessible <- f.run(as(f.bob)(get("/api/v1/collections/accessible")))
      bobSearch <- searchIds(f, as(f.bob))
      aliceSearch <- searchIds(f, as(f.alice))
    } yield {
      bobCollections should contain("public")
      bobCollections should not contain "secret"
      aliceCollections should contain("secret")
      adminCollections should contain allOf ("public", "secret")
      bobDocs shouldBe Set("doc-public")
      aliceDocs shouldBe Set("doc-public", "doc-secret")
      bobGetsSecretDoc shouldBe Status.NotFound
      bobGetsSecretCollection shouldBe Status.NotFound
      aliceGetsSecretCollection shouldBe Status.Ok
      bobWritesSecret shouldBe Status.Forbidden
      bobDeletesSecret shouldBe Status.Forbidden
      bobAccessible._2.hcursor.downField("collections").values.toList.flatten
        .flatMap(_.hcursor.get[String]("path").toOption) should not contain "secret"
      bobSearch shouldBe Set("doc-public")
      aliceSearch shouldBe Set("doc-public", "doc-secret")
    }
  }

  "A collection's queryableBy" should "show a user only their own principals" in withFixture(trusted = true) { f =>
    // alice in the groups hr and staff, through a gateway
    val alice: Request[IO] => Request[IO] = r => withUserHeaders("alice", "hr,staff")(asAdmin(r))
    def ids(r: Request[IO] => Request[IO], path: String): IO[Set[Int]] =
      f.run(r(get(path))).map { case (_, body) =>
        (body +: body.hcursor.downField("collections").values.toList.flatten)
          .find(_.hcursor.get[String]("path") == Right("hr")).get.hcursor.get[Set[Int]]("queryableBy").toOption.get
      }
    def idOf(principal: String): IO[Int] =
      f.run(asAdmin(get(s"/api/v1/principals/lookup/$principal"))).map(_._2.hcursor.get[Int]("id").toOption.get)
    for {
      _ <- f.status(asAdmin(post("/api/v1/collections", Json.obj(
        "path" -> "hr".asJson, "queryableBy" -> List("user:alice", "user:bob", "group:hr", "group:board").asJson))))
        .map(_ shouldBe Status.Created)
      aliceId <- idOf("user:alice")
      bobId <- idOf("user:bob")
      hrId <- idOf("group:hr")
      boardId <- idOf("group:board")
      seen <- List("/api/v1/collections/hr", "/api/v1/collections/accessible", "/api/v1/collections/accessible?pattern=hr")
        .traverse(path => (ids(alice, path), ids(as(f.bob), path), ids(asAdmin, path)).tupled)
    } yield seen.distinct shouldBe List((Set(aliceId, hrId), Set(bobId), Set(aliceId, bobId, hrId, boardId)))
  }

  // ------------------------------------------------------------ document readers (readableBy)

  /**
   * Documents about solar panels: in `shared` (anyone may query it) `open` (no readers named),
   * `for-alice` and `for-hr`; in `closed/child`, which names bob but is below a collection only
   * alice may query, `under-closed` naming bob.
   */
  private def seedReaders(f: Fixture): IO[Unit] = {
    def collection(path: String, more: (String, Json)*) =
      f.status(asAdmin(post("/api/v1/collections", Json.obj(("path" -> path.asJson) +: more*)))).map(_ shouldBe Status.Created)
    def document(id: String, collection: String, readers: String*) =
      f.status(asAdmin(put(s"/api/v1/documents/$id", solar(collection, readers*)))).map(_ shouldBe Status.Created)
    collection("shared") *>
      collection("closed", "queryableBy" -> List("user:alice").asJson, "isLeaf" -> false.asJson) *>
      collection("closed/child", "queryableBy" -> List("user:bob").asJson) *>
      document("open", "shared") *>
      document("for-alice", "shared", "user:alice") *>
      document("for-hr", "shared", "group:hr") *>
      document("under-closed", "closed/child", "user:bob").void
  }

  private def solar(collection: String, readers: String*): Json = Json.obj(
    "content" -> "Photovoltaic solar panels convert sunlight into electricity.".asJson,
    "collection" -> collection.asJson,
    "readableBy" -> readers.asJson
  )

  private val seededIds = List("open", "for-alice", "for-hr", "under-closed")

  /** The ids `GET /documents` lists and its `total`. */
  private def listed(f: Fixture, r: Request[IO] => Request[IO], query: String = ""): IO[(Set[String], Int)] =
    f.run(r(get(s"/api/v1/documents$query"))).map { case (_, body) =>
      val ids = body.hcursor.downField("documents").values.toList.flatten.flatMap(_.hcursor.get[String]("id").toOption)
      (ids.toSet, body.hcursor.get[Int]("total").toOption.get)
    }

  private def tokenFor(f: Fixture, body: (String, Json)*): IO[String] =
    f.run(asAdmin(post("/api/v1/tokens", Json.obj(("name" -> "t".asJson) +: body*))))
      .map(_._2.hcursor.get[String]("token").toOption.get)

  "A document's readableBy" should "decide who can get and list it, exactly as it decides who finds it" in
    withFixture(trusted = true) { f =>
      for {
        _ <- seedReaders(f)
        token <- tokenFor(f, "scopes" -> List("documents:read", "query").asJson)
        callers = List[(String, Request[IO] => Request[IO], Set[String])](
          ("alice", as(f.alice), Set("open", "for-alice")),
          ("carol of hr", r => withUserHeaders("carol", "hr")(asAdmin(r)), Set("open", "for-hr")),
          ("bob", as(f.bob), Set("open")),
          ("admin", asAdmin, seededIds.toSet),
          ("token", as(token), seededIds.toSet)
        )
        results <- callers.traverse { case (name, r, expected) =>
          for {
            found <- searchIds(f, r)
            list <- listed(f, r)
            gets <- seededIds.traverse(id => f.status(r(get(s"/api/v1/documents/$id"))).map(id -> _))
          } yield (name, expected, found, list, gets)
        }
        unreadable <- f.run(as(f.bob)(get("/api/v1/documents/for-alice")))
        unknown <- f.run(as(f.bob)(get("/api/v1/documents/no-such")))
        bobSearches <- listed(f, as(f.bob), "?search=for-alice")
        bobPages <- listed(f, as(f.bob), "?collection=shared&pageSize=1")
      } yield {
        results.foreach { case (name, expected, found, list, gets) =>
          withClue(s"$name: ") {
            found shouldBe expected
            list shouldBe (expected, expected.size)
            gets.collect { case (id, Status.Ok) => id }.toSet shouldBe expected
            gets.map(_._2).toSet.subsetOf(Set(Status.Ok, Status.NotFound)) shouldBe true
          }
        }
        // Indistinguishable from an id that does not exist
        unreadable._1 shouldBe Status.NotFound
        unreadable._2.noSpaces.replace("for-alice", "no-such") shouldBe unknown._2.noSpaces
        bobSearches shouldBe (Set.empty, 0)
        bobPages shouldBe (Set("open"), 1)
      }
    }

  it should "keep everyone else from changing or deleting it" in withFixture() { f =>
    def delete(ids: String*) = req(Method.DELETE, "/api/v1/documents").withEntity(Json.obj("documentIds" -> ids.asJson))
    def dryRun(ids: String*) =
      req(Method.DELETE, "/api/v1/documents").withEntity(Json.obj("documentIds" -> ids.asJson, "dryRun" -> true.asJson))
    for {
      _ <- seedReaders(f)
      before <- f.run(asAdmin(get("/api/v1/documents/for-alice")))
      refused <- List(
        req(Method.DELETE, "/api/v1/documents/for-alice"),
        delete("open", "for-alice"),
        dryRun("for-alice"),
        put("/api/v1/documents/for-alice", solar("shared")),
        put("/api/v1/documents/for-alice", solar("shared", "user:alice")),
        put("/api/v1/documents/for-alice", solar("shared", "user:bob")),
        put("/api/v1/documents/for-alice", Json.obj("content" -> "bob was here".asJson)),
        // The same answer for a document in a collection bob may not query
        put("/api/v1/documents/under-closed", solar("shared", "user:bob")),
        req(Method.DELETE, "/api/v1/documents/under-closed")
      ).traverse(r => f.run(as(f.bob)(r)))
      after <- f.run(asAdmin(get("/api/v1/documents/for-alice")))
      all <- listed(f, asAdmin)
      aliceFinds <- searchIds(f, as(f.alice))
      bobFinds <- searchIds(f, as(f.bob))
    } yield {
      refused.map(_._1).toSet shouldBe Set(Status.Forbidden)
      refused.map(_._2.hcursor.get[String]("message").toOption.get).toSet shouldBe
        Set("Not allowed to use document 'for-alice'", "Not allowed to use document 'under-closed'")
      after shouldBe before
      all shouldBe (seededIds.toSet, seededIds.size)
      aliceFinds shouldBe Set("open", "for-alice")
      bobFinds shouldBe Set("open")
    }
  }

  it should "let readers, administrators and tokens change the document and its readers" in withFixture() { f =>
    def getAs(user: String, id: String) = f.status(as(user)(get(s"/api/v1/documents/$id")))
    for {
      _ <- seedReaders(f)
      token <- tokenFor(f, "scopes" -> List("documents:write").asJson, "collections" -> List("shared").asJson)
      aliceShares <- f.status(as(f.alice)(put("/api/v1/documents/for-alice", solar("shared", "user:alice", "user:bob"))))
      bobReads <- getAs(f.bob, "for-alice")
      bobLeaves <- f.status(as(f.bob)(put("/api/v1/documents/for-alice", solar("shared", "user:alice"))))
      bobReadsAgain <- getAs(f.bob, "for-alice")
      aliceDeletes <- f.status(as(f.alice)(req(Method.DELETE, "/api/v1/documents/for-alice")))
      bobDeletesOpen <- f.status(as(f.bob)(req(Method.DELETE, "/api/v1/documents/open")))
      tokenDeletes <- f.status(as(token)(req(Method.DELETE, "/api/v1/documents/for-hr")))
      tokenElsewhere <- f.status(as(token)(req(Method.DELETE, "/api/v1/documents/under-closed")))
      left <- listed(f, asAdmin)
    } yield {
      aliceShares shouldBe Status.Ok
      bobReads shouldBe Status.Ok
      bobLeaves shouldBe Status.Ok
      bobReadsAgain shouldBe Status.NotFound
      aliceDeletes shouldBe Status.NoContent
      bobDeletesOpen shouldBe Status.NoContent
      tokenDeletes shouldBe Status.NoContent
      tokenElsewhere shouldBe Status.Forbidden
      left shouldBe (Set("under-closed"), 1)
    }
  }

  it should "keep a removed reader out when the update stops after the vectors are written" in withFixture() { f =>
    def execute(sql: String) =
      connect(f.db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql)))).void
    val path = "/api/v1/documents/shared-by-two"
    for {
      _ <- seedReaders(f)
      _ <- f.status(asAdmin(put(path, solar("shared", "user:alice", "user:bob")))).map(_ shouldBe Status.Created)
      bobBefore <- f.status(as(f.bob)(get(path)))
      _ <- execute("ALTER TABLE index_chunks RENAME TO index_chunks_gone")
      update <- f.status(asAdmin(put(path, solar("shared", "user:alice"))))
      _ <- execute("ALTER TABLE index_chunks_gone RENAME TO index_chunks")
      bobFinds <- searchIds(f, as(f.bob))
      bobGets <- f.status(as(f.bob)(get(path)))
      bobChanges <- f.status(as(f.bob)(put(path, solar("shared", "user:bob"))))
      bobDeletes <- f.status(as(f.bob)(req(Method.DELETE, path)))
      aliceGets <- f.status(as(f.alice)(get(path)))
      aliceRetries <- f.status(as(f.alice)(put(path, solar("shared", "user:alice"))))
    } yield {
      bobBefore shouldBe Status.Ok
      update shouldBe Status.Accepted
      bobFinds should not contain "shared-by-two"
      (bobGets, bobChanges, bobDeletes) shouldBe (Status.NotFound, Status.Forbidden, Status.Forbidden)
      (aliceGets, aliceRetries) shouldBe (Status.Ok, Status.Ok)
    }
  }

  // ------------------------------------------------------------ statistics and collection configs

  /** What `GET /stats` answers: documents, chunks, vectors, and each collection's documents and chunks. */
  private type Counts = (Int, Int, Int, Map[String, (Int, Int)])

  private def stats(f: Fixture, r: Request[IO] => Request[IO]): IO[Counts] =
    f.run(r(get("/api/v1/stats"))).map { case (status, body) =>
      status shouldBe Status.Ok
      val c = body.hcursor
      def int(key: String) = c.get[Int](key).toOption.get
      val collections = c.downField("collections").values.toList.flatten.map(_.hcursor)
        .map(x => x.get[String]("name").toOption.get -> (x.get[Int]("documentCount").toOption.get, x.get[Int]("chunkCount").toOption.get))
      (int("documentCount"), int("chunkCount"), int("vectorCount"), collections.toMap)
    }

  "Statistics" should "count only the documents the caller may read, in the collections they may use" in withFixture() { f =>
    val everything: Counts = (4, 4, 4, Map("shared" -> (3, 3), "closed/child" -> (1, 1)))
    def restricted(scope: String, collection: String) =
      tokenFor(f, "scopes" -> List(scope).asJson, "collections" -> List(collection).asJson)
    def syncStatus(token: String) = f.run(as(token)(get("/api/v1/sync/status"))).map { case (_, body) =>
      (body.hcursor.get[Int]("documentCount").toOption.get, body.hcursor.get[Int]("chunkCount").toOption.get)
    }
    for {
      _ <- seedReaders(f)
      bob <- stats(f, as(f.bob))
      alice <- stats(f, as(f.alice))
      admin <- stats(f, asAdmin)
      token <- tokenFor(f, "scopes" -> List("documents:read").asJson).flatMap(t => stats(f, as(t)))
      closedToken <- restricted("documents:read", "closed").flatMap(t => stats(f, as(t)))
      otherToken <- restricted("documents:read", "other").flatMap(t => stats(f, as(t)))
      closedSync <- restricted("sync:read", "closed").flatMap(syncStatus)
      anySync <- tokenFor(f, "scopes" -> List("sync:read").asJson).flatMap(syncStatus)
    } yield {
      bob shouldBe (1, 1, 1, Map("shared" -> (1, 1)))
      alice shouldBe (2, 2, 2, Map("shared" -> (2, 2)))
      admin shouldBe everything
      token shouldBe everything
      closedToken shouldBe (1, 1, 1, Map("closed/child" -> (1, 1)))
      otherToken shouldBe (0, 0, 0, Map.empty)
      closedSync shouldBe (1, 1)
      anySync shouldBe (4, 4)
    }
  }

  "Collection configs" should "not tell a user that a collection they may not query exists" in withFixture() { f =>
    def configs(r: Request[IO] => Request[IO]) = f.run(r(get("/api/v1/collections/configs"))).map(
      _._2.hcursor.downField("collections").values.toList.flatten.map(_.hcursor)
        .map(c => c.get[String]("collection").toOption.get -> c.get[Int]("documentCount").toOption.get).toMap)
    def config(name: String) = get(s"/api/v1/collections/$name/config")
    def preview(name: String) = post(s"/api/v1/collections/$name/config/preview", Json.obj("filename" -> "a.md".asJson))
    // configured only: chunking settings, but neither documents nor a collection
    val hidden = List("closed", "closed/child", "configured-only")
    for {
      _ <- seedReaders(f)
      _ <- ("shared" :: hidden).traverse_(c =>
        f.status(asAdmin(put(s"/api/v1/collections/$c/config", Json.obj("strategy" -> "markdown".asJson)))).map(_ shouldBe Status.Ok))
      bobConfigs <- configs(as(f.bob))
      adminConfigs <- configs(asAdmin)
      bobShared <- f.run(as(f.bob)(config("shared")))
      bobSharedPreview <- f.status(as(f.bob)(preview("shared")))
      unknown <- List(config("unknown"), preview("unknown")).traverse(r => f.run(as(f.bob)(r)))
      bobHidden <- hidden.traverse(c => List(config(c), preview(c)).traverse(r => f.run(as(f.bob)(r))).map(c -> _))
      adminHidden <- ("unknown" :: hidden).flatTraverse(c => List(config(c), preview(c)).traverse(r => f.status(asAdmin(r))))
    } yield {
      bobConfigs shouldBe Map("shared" -> 1)
      adminConfigs shouldBe Map("shared" -> 3, "closed/child" -> 1)
      bobShared._1 shouldBe Status.Ok
      bobShared._2.hcursor.get[Int]("documentCount") shouldBe Right(1)
      bobSharedPreview shouldBe Status.Ok
      unknown.map(_._1).toSet shouldBe Set(Status.NotFound)
      bobHidden.foreach { case (name, responses) =>
        responses.map { case (s, body) => s -> body.noSpaces.replace(name, "unknown") } shouldBe unknown.map { case (s, body) => s -> body.noSpaces }
      }
      adminHidden.toSet shouldBe Set(Status.Ok)
    }
  }

  // ------------------------------------------------------------ collection-restricted tokens (#118)

  /**
   * Search, query and chat, streamed or not, over collection `a` as `token`: each one's status and
   * body. `a` and `b` hold one document each. The chat session is the token's own, stored directly
   * so that it exists even where the token may not create one.
   */
  private def retrieveFromA(f: Fixture, token: String): IO[List[(String, Status, String)]] = {
    val question = "solar panels sunlight electricity"
    val query = Json.obj("question" -> question.asJson, "collection" -> "a".asJson)
    val message = Json.obj("content" -> question.asJson)
    for {
      _ <- List("a", "b").traverse_(c => f.status(asAdmin(put(s"/api/v1/documents/doc-$c", Json.obj(
        "content" -> s"Photovoltaic solar panels convert sunlight into electricity (only in $c).".asJson,
        "collection" -> c.asJson)))).map(_ shouldBe Status.Created))
      owner <- f.run(as(token)(get("/api/v1/auth/me"))).map(_._2.hcursor.get[String]("id").toOption.get)
      _ <- connect(f.db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(
        s"INSERT INTO chat_sessions (id, title, collection_pattern, message_count, is_archived, owner_id) VALUES ('chat-a', 't', 'a', 0, FALSE, '$owner')"
      ))))
      answers <- List(
        post("/api/v1/search", Json.obj("query" -> question.asJson, "collection" -> "a".asJson)),
        post("/api/v1/query", query),
        post("/api/v1/query/stream", query),
        post("/api/v1/chat/sessions/chat-a/messages", message),
        post("/api/v1/chat/sessions/chat-a/messages/stream", message)
      ).traverse(r => f.app.run(as(token)(r)).flatMap(resp => resp.bodyText.compile.string.map((r.uri.renderString, resp.status, _))))
    } yield answers
  }

  private val queryA = Seq("scopes" -> List("query").asJson, "collections" -> List("a").asJson)

  "A collection-restricted token" should "find only its collections' documents" in
    withFixture(llm = Some(FakeLLM())) { f =>
      for {
        _ <- List("a", "b").traverse_(c =>
          f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> c.asJson)))).map(_ shouldBe Status.Created))
        token <- tokenFor(f, queryA*)
        answers <- retrieveFromA(f, token)
      } yield answers.foreach { case (path, status, body) =>
        withClue(s"$path: $body: ") {
          status shouldBe Status.Ok
          body should include("only in a")
          body should not include "only in b"
        }
      }
    }

  "An unrestricted token" should "search every collection, or the one it names" in
    withFixture(llm = Some(FakeLLM())) { f =>
      for {
        _ <- List("a", "b").traverse_(c =>
          f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> c.asJson)))).map(_ shouldBe Status.Created))
        token <- tokenFor(f, "scopes" -> List("query").asJson)
        fromA <- retrieveFromA(f, token)
        everywhere <- searchIds(f, as(token))
      } yield {
        fromA.foreach { case (path, status, body) =>
          withClue(s"$path: $body: ") {
            status shouldBe Status.Ok
            body should include("only in a")
            body should not include "only in b"
          }
        }
        everywhere shouldBe Set("doc-a", "doc-b")
      }
    }

  // ------------------------------------------------------------ the collection a document goes to (#127)

  /** POST /documents, POST /documents/upload and PUT /documents/{id}, with a `collection` field, metadata key, both or neither. */
  private def writes(field: Option[String], inMetadata: Option[String]): IO[List[(String, Request[IO])]] = {
    val metadata = inMetadata.map("collection" -> _).toMap
    val body = Json.obj("content" -> "Solar panels.".asJson, "metadata" -> metadata.asJson, "collection" -> field.asJson)
    val parts = Vector(
      Part.fileData[IO]("file", "solar.txt", fs2.Stream.emits("Solar panels.".getBytes)),
      Part.formData[IO]("metadata", metadata.asJson.noSpaces)
    ) ++ field.map(Part.formData[IO]("collection", _))
    Multiparts.forSync[IO].flatMap(_.multipart(parts)).map { multipart =>
      List(
        "create" -> post("/api/v1/documents", body),
        "upload" -> req(Method.POST, "/api/v1/documents/upload").withEntity(multipart).withHeaders(multipart.headers),
        "upsert" -> put("/api/v1/documents/upserted", body)
      )
    }
  }

  /** What each of [[writes]] answers and, if it was written, the document's collection and its metadata's. */
  private def written(
    f: Fixture, r: Request[IO] => Request[IO], field: Option[String], inMetadata: Option[String]
  ): IO[List[(String, Status, Option[(String, Option[String])])]] =
    writes(field, inMetadata).flatMap(_.traverse { case (name, request) =>
      for {
        answer <- f.run(r(request))
        document <- answer._2.hcursor.get[String]("documentId").toOption.traverse { id =>
          (
            // GET /documents/{id} may take the collection from the metadata; the sync state never does
            f.run(asAdmin(get(s"/api/v1/sync/documents/$id"))).map(_._2.hcursor.get[String]("collection").getOrElse("default")),
            f.run(asAdmin(get(s"/api/v1/documents/$id"))).map(_._2.hcursor.downField("metadata").get[String]("collection").toOption)
          ).tupled <* f.status(asAdmin(req(Method.DELETE, s"/api/v1/documents/$id")))
        }
      } yield (name, answer._1, document)
    })

  private def allWritten(collection: String, inMetadata: Option[String]) =
    List("create", "upload", "upsert").map((_, Status.Created, Some((collection, inMetadata))))

  "A collection field that names no collection for documents" should "be a 400 that says so, and write nothing" in withFixture() { f =>
    def refused(collection: String, r: Request[IO] => Request[IO]) =
      writes(Some(collection), None).flatMap(_.traverse { case (_, request) => f.run(r(request)) })
        .map(_.map { case (status, body) => status -> body.hcursor.get[String]("message").toOption.get }.distinct)
    for {
      _ <- f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> "parent".asJson, "isLeaf" -> false.asJson)))).map(_ shouldBe Status.Created)
      missing <- refused("missing", asAdmin)
      parent <- refused("parent", asAdmin)
      // Not told whether it exists
      bob <- refused("missing", as(f.bob))
      documents <- f.run(asAdmin(get("/api/v1/documents")))
    } yield {
      missing shouldBe List(Status.BadRequest -> "Collection not found: missing")
      parent shouldBe List(Status.BadRequest -> "Collection 'parent' cannot hold documents: it is not a leaf")
      bob.map(_._1) shouldBe List(Status.Forbidden)
      documents._2.hcursor.get[Int]("total") shouldBe Right(0)
    }
  }

  "A collection named in metadata only" should "be the one that is checked and written to" in
    withFixture() { f =>
      for {
        _ <- List("a", "b").traverse_(c =>
          f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> c.asJson)))).map(_ shouldBe Status.Created))
        token <- tokenFor(f, "scopes" -> List("documents:write").asJson, "collections" -> List("default", "a").asJson)
        refused <- written(f, as(token), None, Some("b"))
        total <- listed(f, asAdmin).map(_._2)
        allowed <- written(f, as(token), None, Some("a"))
        byAdmin <- written(f, asAdmin, None, Some("b"))
        fieldWins <- written(f, as(token), Some("a"), Some("b"))
        fieldRefused <- written(f, as(token), Some("b"), Some("a"))
        neither <- written(f, as(token), None, None)
        blank <- written(f, as(token), None, Some(" "))
      } yield {
        refused shouldBe List("create", "upload", "upsert").map((_, Status.Forbidden, None))
        total shouldBe 0
        allowed shouldBe allWritten("a", Some("a"))
        byAdmin shouldBe allWritten("b", Some("b"))
        fieldWins shouldBe allWritten("a", Some("a"))
        fieldRefused.map(_._2).toSet shouldBe Set(Status.Forbidden)
        neither shouldBe allWritten("default", None)
        blank shouldBe allWritten("default", None)
      }
    }

  "A metadata collection that cannot hold documents" should "still mean the default one" in withFixture() { f =>
    for {
      _ <- f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> "parent".asJson, "isLeaf" -> false.asJson))))
        .map(_ shouldBe Status.Created)
      token <- tokenFor(f, "scopes" -> List("documents:write").asJson, "collections" -> List("a").asJson)
      byAdmin <- List("unknown", "Not a path!", "parent").traverse(c => written(f, asAdmin, None, Some(c)))
      byUser <- written(f, as(f.bob), None, Some("unknown"))
      // The default collection is outside this token's restriction
      byToken <- written(f, as(token), None, Some("a/unknown"))
    } yield {
      byAdmin.foreach(_ shouldBe allWritten("default", Some("default")))
      byUser.map(_._2).toSet shouldBe Set(Status.Forbidden)
      byToken.map(_._2).toSet shouldBe Set(Status.Forbidden)
    }
  }

  // ------------------------------------------------------------ admin tokens with a collection list (#128)

  /** A token the API no longer creates, stored as an earlier version did: its id and its value. */
  private def storeToken(db: DatabaseConfig, name: String, scopes: Set[String], collections: Option[Set[String]]): IO[(String, String)] =
    new AccessTokenRegistry(dataSource(db)).create(name, scopes, collections, None, None).map { case (token, raw) => (token.id, raw) }

  "An existing admin token with a collection list" should "keep working, and keep its limit when it acts for a user" in
    withFixture(trusted = true) { f =>
      for {
        _ <- List("a", "b").traverse_(c =>
          f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> c.asJson)))) *>
            f.status(asAdmin(put(s"/api/v1/documents/doc-$c", solar(c)))).map(_ shouldBe Status.Created))
        token <- storeToken(f.db, "mixed", Set("admin"), Some(Set("a"))).map(_._2)
        asBob = (r: Request[IO]) => withUserHeaders("bob")(as(token)(r))
        search = (c: String) => post("/api/v1/search", Json.obj("query" -> "solar panels".asJson, "collection" -> c.asJson))
        users <- f.status(as(token)(get("/api/v1/users")))
        inside <- f.run(asBob(search("a")))
        outside <- List(search("b"), search("*"), put("/api/v1/documents/doc-b", solar("b"))).traverse(r => f.status(asBob(r)))
        documents <- listed(f, asBob)
      } yield {
        users shouldBe Status.Ok
        inside._1 shouldBe Status.Ok
        inside._2.hcursor.downField("results").values.toList.flatten.flatMap(_.hcursor.get[String]("documentId").toOption) shouldBe List("doc-a")
        outside.toSet shouldBe Set(Status.Forbidden)
        documents shouldBe (Set("doc-a"), 1)
      }
    }

  it should "be named in one warning at startup" in withContainers { pg =>
    val db = freshDatabase(pg)
    def warnings: IO[List[String]] = LogCapture.of(classOf[RagboxApp]).use { logs =>
      (for {
        ds <- pool(db)
        rag <- ragService(db)
        _ <- RagboxApp.resource(testConfig(db).copy(security = security()), ds, rag)
      } yield ()).use_ *> logs.messages.map(_.filter(_.contains("admin scope")))
    }
    (for {
      _ <- storeToken(db, "only-admin", Set("admin"), None)
      _ <- storeToken(db, "only-limited", Set("query"), Some(Set("a")))
      before <- warnings
      mixed <- List("mixed-1", "mixed-2").traverse(storeToken(db, _, Set("admin", "query"), Some(Set("a"))))
      after <- warnings
    } yield {
      before shouldBe empty
      after should have size 1
      mixed.zip(List("mixed-1", "mixed-2")).foreach { case ((id, raw), name) =>
        after.head should include(s"'$name' ($id)")
        after.head should not include raw.take(12)
      }
      after.head should not include "only-"
    }).unsafeRunSync()
  }

  // ------------------------------------------------------------ acting for a user through each credential (#133)

  private val asked = "solar panels sunlight electricity"

  /**
   * One request to each endpoint a user's permissions decide, deleting ones last: its name, status
   * and which of the seeded documents and collections the response names, with any document counts.
   */
  private def outcomes(f: Fixture, r: Request[IO] => Request[IO]): IO[List[(String, (Int, Set[String]))]] = {
    val names = List("open", "for-alice", "for-hr", "under-closed", "shared", "closed/child")
    val question = Json.obj("question" -> asked.asJson)
    val message = Json.obj("content" -> asked.asJson)
    def outcome(name: String, request: Request[IO]) =
      f.app.run(r(request)).flatMap(resp => resp.bodyText.compile.string.map(body =>
        name -> (resp.status.code, names.filter(n => body.contains("\"" + n + "\"") || body.contains(s"text of $n.")).toSet ++
          """"documentCount":\d+""".r.findAllIn(body))))
    for {
      session <- f.run(r(post("/api/v1/chat/sessions", Json.obj("title" -> "t".asJson))))
        .map(_._2.hcursor.downField("session").get[String]("id").toOption.get)
      result <- List(
        "search" -> post("/api/v1/search", Json.obj("query" -> asked.asJson, "topK" -> 10.asJson)),
        "query" -> post("/api/v1/query", question),
        "query stream" -> post("/api/v1/query/stream", question),
        "chat" -> post(s"/api/v1/chat/sessions/$session/messages", message),
        "chat stream" -> post(s"/api/v1/chat/sessions/$session/messages/stream", message),
        "list documents" -> get("/api/v1/documents"),
        "get document" -> get("/api/v1/documents/for-alice"),
        "stats" -> get("/api/v1/stats"),
        "collections" -> get("/api/v1/collections"),
        "accessible collections" -> get("/api/v1/collections/accessible"),
        "collection" -> get("/api/v1/collections/shared"),
        "closed collection" -> get("/api/v1/collections/closed/child"),
        "collection configs" -> get("/api/v1/collections/configs"),
        "config" -> get("/api/v1/config"),
        "users" -> get("/api/v1/users"),
        "sync status" -> get("/api/v1/sync/status"),
        "sync documents" -> get("/api/v1/sync/documents"),
        "sync document" -> get("/api/v1/sync/documents/for-alice"),
        "sync check" -> post("/api/v1/sync/check", Json.obj("documentIds" -> List("for-alice").asJson)),
        "prune dry run" -> post("/api/v1/sync", Json.obj("keepDocumentIds" -> List("open").asJson, "dryRun" -> true.asJson)),
        "put own collection" -> put("/api/v1/documents/open", solar("shared")),
        "put closed collection" -> put("/api/v1/documents/new", solar("closed/child")),
        "put document" -> put("/api/v1/documents/for-alice", solar("shared", "user:alice")),
        "delete document" -> req(Method.DELETE, "/api/v1/documents/for-alice"),
        "delete all" -> req(Method.DELETE, "/api/v1/documents?all=true"),
        "prune" -> post("/api/v1/sync", Json.obj("keepDocumentIds" -> List("open").asJson))
      ).traverse(outcome.tupled)
    } yield result
  }

  /** Only the documents of [[seedReaders]], with texts that say which they are. */
  private def reseed(f: Fixture): IO[Unit] =
    f.status(asAdmin(req(Method.DELETE, "/api/v1/documents?all=true"))).map(_ shouldBe Status.Ok) *>
      List(("open", "shared", Nil), ("for-alice", "shared", List("user:alice")), ("for-hr", "shared", List("group:hr")),
        ("under-closed", "closed/child", List("user:bob"))).traverse_ { case (id, collection, readers) =>
        f.status(asAdmin(put(s"/api/v1/documents/$id", Json.obj(
          "content" -> s"Photovoltaic solar panels convert sunlight into electricity: text of $id.".asJson,
          "collection" -> collection.asJson, "readableBy" -> readers.asJson))))
          .map(_ shouldBe Status.Created)
      }

  /** Every gateway's [[outcomes]] are the first one's. */
  private def sameForAll(results: List[(String, List[(String, (Int, Set[String]))])]) =
    results.tail.foreach { case (name, through) => withClue(s"$name: ")(through.diff(results.head._2) shouldBe empty) }

  /** The administrator credentials a gateway may use in basic mode. */
  private def gateways(f: Fixture): IO[List[(String, Request[IO] => Request[IO])]] =
    (
      tokenFor(f, "scopes" -> List("admin").asJson),
      f.run(post("/api/v1/auth/login", Json.obj("username" -> "admin".asJson, "password" -> AdminPassword.asJson)))
        .map(_._2.hcursor.get[String]("token").toOption.get)
    ).mapN((token, jwt) => List("API key" -> asAdmin, "admin password" -> as(jwt), "admin token" -> as(token)))

  "A user a gateway acts for" should "get the same through an admin token as through the API key" in
    withFixture(trusted = true, llm = Some(FakeLLM())) { f =>
      for {
        _ <- seedReaders(f)
        gateways <- gateways(f)
        results <- List("bob" -> "", "carol" -> "hr").traverse { case (user, groups) =>
          gateways.traverse { case (name, gateway) =>
            reseed(f) *> outcomes(f, r => withUserHeaders(user, groups)(gateway(r))).map(s"$user, $name" -> _)
          }
        }
        left <- listed(f, asAdmin)
      } yield {
        val bob = results.head.head._2.toMap
        def refusedWith(status: Int) = bob.collect { case (endpoint, (`status`, _)) => endpoint }.toSet
        List("search", "query", "query stream", "chat", "chat stream", "list documents").foreach(e =>
          withClue(s"$e: ")(bob(e)._2.intersect(seededIds.toSet) shouldBe Set("open")))
        refusedWith(404) shouldBe Set("get document", "closed collection")
        refusedWith(403) shouldBe Set("users", "sync status", "sync documents", "sync document", "sync check", "prune dry run",
          "put closed collection", "put document", "delete document", "delete all", "prune")
        results.last.head._2.toMap.apply("search")._2.intersect(seededIds.toSet) shouldBe Set("open", "for-hr")
        results.foreach(sameForAll)
        left shouldBe (seededIds.toSet, seededIds.size)
      }
    }

  it should "stay an administrator with X-Admin, through either" in withFixture(trusted = true, llm = Some(FakeLLM())) { f =>
    for {
      _ <- seedReaders(f)
      gateways <- gateways(f)
      results <- gateways.traverse { case (name, gateway) =>
        reseed(f) *> outcomes(f, r => withUserHeaders("bob")(gateway(r)).putHeaders(Header.Raw(ci"X-Admin", "true"))).map(name -> _)
      }
    } yield {
      results.head._2.toMap.apply("search")._2.intersect(seededIds.toSet) shouldBe seededIds.toSet
      results.head._2.toMap.apply("prune")._1 shouldBe 200
      sameForAll(results)
    }
  }

  it should "be limited by both their permissions and the collection list of an old admin token" in
    withFixture(trusted = true) { f =>
      def bobThrough(list: String): IO[Request[IO] => Request[IO]] =
        storeToken(f.db, list, Set("admin"), Some(Set(list))).map { case (_, raw) => r => withUserHeaders("bob")(as(raw)(r)) }
      def search(collection: String) = post("/api/v1/search", Json.obj("query" -> asked.asJson, "collection" -> collection.asJson))
      for {
        _ <- seedReaders(f)
        _ <- f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> "other".asJson)))).map(_ shouldBe Status.Created)
        _ <- f.status(asAdmin(put("/api/v1/documents/elsewhere", solar("other")))).map(_ shouldBe Status.Created)
        viaShared <- bobThrough("shared")
        viaClosed <- bobThrough("closed")
        shared <- listed(f, viaShared)
        closed <- listed(f, viaClosed)
        found <- f.run(viaShared(search("shared")))
        refused <- List(
          viaShared(search("other")), viaShared(put("/api/v1/documents/elsewhere", solar("other"))),
          viaShared(req(Method.DELETE, "/api/v1/documents/for-alice")),
          viaClosed(put("/api/v1/documents/new", solar("closed/child"))),
          viaShared(get("/api/v1/sync/documents")), viaShared(get("/api/v1/sync/status")), viaShared(post("/api/v1/sync", Json.obj("keepDocumentIds" -> List.empty[String].asJson)))
        ).traverse(f.status)
        hidden <- List("documents/elsewhere", "documents/for-alice", "collections/other", "collections/other/stats", "collections/other/config")
          .traverse(p => f.status(viaShared(get(s"/api/v1/$p"))))
        closedFinds <- f.run(viaClosed(search("closed/**")))
        counts <- stats(f, viaShared)
      } yield {
        shared shouldBe (Set("open"), 1)
        closed shouldBe (Set.empty, 0)
        found._2.hcursor.downField("results").values.toList.flatten.flatMap(_.hcursor.get[String]("documentId").toOption) shouldBe List("open")
        refused.toSet shouldBe Set(Status.Forbidden)
        hidden.toSet shouldBe Set(Status.NotFound)
        seededIds.foreach(id => closedFinds._2.noSpaces should not include s"\"$id\"")
        counts shouldBe (1, 1, 1, Map("shared" -> (1, 1)))
      }
    }

  // ------------------------------------------------------------ identity headers

  "Identity headers" should "be ignored unless trusted-proxy mode is on" in withFixture() { f =>
    for {
      _ <- seed(f)
      bobAsAlice <- searchIds(f, r => withUserHeaders("alice")(as(f.bob)(r)))
      bobMe <- f.run(withUserHeaders("alice")(as(f.bob)(get("/api/v1/auth/me"))))
      keyAsBob <- f.run(withUserHeaders("bob")(asAdmin(get("/api/v1/auth/me"))))
      keySearch <- searchIds(f, r => withUserHeaders("bob")(asAdmin(r)))
      bobAdminHeader <- f.status(as(f.bob)(get("/api/v1/users").putHeaders(Header.Raw(ci"X-Admin", "true"))))
    } yield {
      bobAsAlice shouldBe Set("doc-public")
      bobMe._2.hcursor.get[String]("id") shouldBe Right("user:bob")
      keyAsBob._2.hcursor.get[String]("authMethod") shouldBe Right("api-key")
      keyAsBob._2.hcursor.get[Boolean]("isAdmin") shouldBe Right(true)
      keySearch shouldBe Set("doc-public", "doc-secret")
      bobAdminHeader shouldBe Status.Forbidden
    }
  }

  it should "let an admin credential act for an end user in trusted-proxy mode" in withFixture(trusted = true) { f =>
    for {
      _ <- seed(f)
      proxiedBob <- f.run(withUserHeaders("bob")(asAdmin(get("/api/v1/auth/me"))))
      proxiedBobSearch <- searchIds(f, r => withUserHeaders("bob")(asAdmin(r)))
      proxiedAliceSearch <- searchIds(f, r => withUserHeaders("alice")(asAdmin(r)))
      proxiedBobAdmin <- f.status(withUserHeaders("bob")(asAdmin(get("/api/v1/users"))))
      // A non-admin credential can never assert another identity
      bobAsAlice <- searchIds(f, r => withUserHeaders("alice")(as(f.bob)(r)))
      noHeaders <- searchIds(f, asAdmin)
    } yield {
      proxiedBob._2.hcursor.get[String]("id") shouldBe Right("user:bob")
      proxiedBob._2.hcursor.get[Boolean]("isAdmin") shouldBe Right(false)
      proxiedBobSearch shouldBe Set("doc-public")
      proxiedAliceSearch shouldBe Set("doc-public", "doc-secret")
      proxiedBobAdmin shouldBe Status.Forbidden
      bobAsAlice shouldBe Set("doc-public")
      noHeaders shouldBe Set("doc-public", "doc-secret")
    }
  }

  // ------------------------------------------------------------ chat ownership

  "Chat sessions" should "be visible and usable only by their owner and administrators" in withFixture() { f =>
    def sessionIds(r: Request[IO] => Request[IO]): IO[Set[String]] =
      f.run(r(get("/api/v1/chat/sessions"))).map(_._2.hcursor.downField("sessions").values.toList.flatten
        .flatMap(_.hcursor.get[String]("id").toOption).toSet)
    for {
      created <- f.run(as(f.bob)(post("/api/v1/chat/sessions", Json.obj("title" -> "bob's chat".asJson))))
      bobSession = created._2.hcursor.downField("session").get[String]("id").toOption.get
      owner = created._2.hcursor.downField("session").get[String]("ownerId").toOption
      // A session from before owners existed (owner_id NULL)
      _ <- connect(f.db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(
        "INSERT INTO chat_sessions (id, title, collection_pattern, message_count, is_archived) VALUES ('chat-legacy', 'old', '*', 0, FALSE)"
      ))))
      bobList <- sessionIds(as(f.bob))
      aliceList <- sessionIds(as(f.alice))
      adminList <- sessionIds(asAdmin)
      aliceGet <- f.status(as(f.alice)(get(s"/api/v1/chat/sessions/$bobSession")))
      alicePut <- f.status(as(f.alice)(put(s"/api/v1/chat/sessions/$bobSession", Json.obj("title" -> "mine".asJson))))
      alicePost <- f.status(as(f.alice)(post(s"/api/v1/chat/sessions/$bobSession/messages", Json.obj("content" -> "hi".asJson))))
      aliceDelete <- f.status(as(f.alice)(req(Method.DELETE, s"/api/v1/chat/sessions/$bobSession")))
      bobLegacy <- f.status(as(f.bob)(get("/api/v1/chat/sessions/chat-legacy")))
      adminLegacy <- f.status(asAdmin(get("/api/v1/chat/sessions/chat-legacy")))
      bobGet <- f.status(as(f.bob)(get(s"/api/v1/chat/sessions/$bobSession")))
      bobEmpty <- f.status(as(f.bob)(post(s"/api/v1/chat/sessions/$bobSession/messages", Json.obj("content" -> "   ".asJson))))
      bobTooLong <- f.status(as(f.bob)(post(s"/api/v1/chat/sessions/$bobSession/messages", Json.obj("content" -> ("x" * 20000).asJson))))
      bobDelete <- f.status(as(f.bob)(req(Method.DELETE, s"/api/v1/chat/sessions/$bobSession")))
    } yield {
      owner shouldBe Some("user:bob")
      bobList shouldBe Set(bobSession)
      aliceList shouldBe empty
      adminList shouldBe Set(bobSession, "chat-legacy")
      aliceGet shouldBe Status.NotFound
      alicePut shouldBe Status.NotFound
      alicePost shouldBe Status.NotFound
      aliceDelete shouldBe Status.NotFound
      bobLegacy shouldBe Status.NotFound
      adminLegacy shouldBe Status.Ok
      bobGet shouldBe Status.Ok
      bobEmpty shouldBe Status.BadRequest
      bobTooLong shouldBe Status.BadRequest
      bobDelete shouldBe Status.Ok
    }
  }
}
