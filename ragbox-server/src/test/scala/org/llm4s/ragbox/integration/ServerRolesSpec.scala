package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.headers.Connection
import org.http4s.server.Server
import org.llm4s.ragbox.RagboxServer
import org.llm4s.ragbox.config.{AppConfig, DatabaseConfig, MetricsConfig, ServerRole}
import org.llm4s.ragbox.ingestion.{DatabaseSourceConfig, DirectorySourceConfig, IngestionConfig, SourceScheduleConfig}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, PgVectorFixture, WebSocketClient}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIStringSyntax

import java.nio.file.{Files, Path}
import scala.concurrent.duration._
import scala.util.Using

/** Complete servers with the roles api and worker on one database, over HTTP (issue #175). */
class ServerRolesSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val dir: Path = Files.createTempDirectory("ragbox-server-roles")
  Files.writeString(dir.resolve("a.txt"), "Text about glaciers.")
  private val docs = DirectorySourceConfig("docs", dir.toString, Set("*.txt"))

  private def run[A](test: IO[A]): A = test.timeoutAndForget(150.seconds).unsafeRunSync()

  private def eventually[A](io: IO[A])(done: A => Boolean): IO[A] =
    (io <* IO.sleep(50.millis)).iterateUntil(done).timeout(30.seconds)

  private def start(
    db: DatabaseConfig, role: ServerRole, embeddings: FakeEmbeddings = FakeEmbeddings(), change: AppConfig => AppConfig = identity
  ): Resource[IO, Server] = {
    val base = testConfig(db)
    RagboxServer(providers = registryFor(embeddings, None)).server(change(base.copy(server = base.server.copy(port = 0, role = role))))
  }

  private def call(server: Server, method: Method, path: String, body: Option[Json] = None, key: Option[String] = Some("test-api-key")): IO[(Status, String)] = {
    // An idle connection would hold up the server's shutdown
    val base = Request[IO](method, Uri.unsafeFromString(s"http://127.0.0.1:${server.address.getPort}$path")).putHeaders(Connection.close)
    val request = key.fold(base)(k => base.putHeaders(Header.Raw(ci"X-API-Key", k)))
    EmberClientBuilder.default[IO].build.use(_.run(body.fold(request)(request.withEntity(_))).use(r => r.as[String].map(r.status -> _)))
  }

  private def rows(db: DatabaseConfig, sql: String): IO[List[String]] = connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { st =>
    val rs = st.executeQuery(sql)
    Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
  }))

  private def execute(db: DatabaseConfig, sql: String): IO[Unit] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void)

  private def waiting(db: DatabaseConfig): IO[List[String]] =
    rows(db, "SELECT document_id FROM index_documents WHERE waiting_since IS NOT NULL ORDER BY document_id")

  /** Each run as its source, trigger and state. */
  private def runs(db: DatabaseConfig): IO[List[String]] = rows(db, "SELECT concat_ws(' ', source, trigger, state) FROM ingestion_runs ORDER BY id")

  "An api server" should "leave waiting documents, schedules and follow-up runs to a worker, and pass on its events" in withContainers { pg =>
    val db = freshDatabase(pg)
    // Its query waits for a lock that the test holds
    val gated = DatabaseSourceConfig(
      name = "gated", url = s"${db.connectionString}?ApplicationName=gated-source", user = db.effectiveUser,
      password = db.effectivePassword.reveal, query = "SELECT 'a' AS id, 'Text about rivers.' AS content FROM pg_advisory_lock(42)"
    )
    val ingestion = IngestionConfig(enabled = true, sources = Seq(docs, gated), sourceSchedules = Map("docs" -> SourceScheduleConfig(schedule = Some("1s"))))
    val (apiEmbeddings, workerEmbeddings) = (FakeEmbeddings(), FakeEmbeddings())
    run((connect(db), start(db, ServerRole.Api, apiEmbeddings, _.copy(ingestion = ingestion.copy(runOnStartup = true)))).tupled.use { (gate, api) =>
      def locked(sql: String) = IO.blocking(Using.resource(gate.createStatement())(_.execute(sql))).void
      for {
        direct <- call(api, Method.PUT, "/api/v1/documents/direct", Some(Json.obj("content" -> "Text about lakes.".asJson)))
        directly = apiEmbeddings.embeddedCount
        later <- call(api, Method.PUT, "/api/v1/documents/later?indexLater=true", Some(Json.obj("content" -> "Text about seas.".asJson)))

        // A run that is started here is run here, and a request for another one waits
        _ <- locked("SELECT pg_advisory_lock(42)")
        first <- call(api, Method.POST, "/api/v1/ingest/run/gated").start
        _ <- eventually(rows(db, "SELECT 'x' FROM pg_stat_activity WHERE application_name = 'gated-source' AND wait_event = 'advisory'"))(_.nonEmpty)
        followUp <- call(api, Method.POST, "/api/v1/ingest/run/gated?followUp=true")
        _ <- locked("SELECT pg_advisory_unlock(42)")
        firstRun <- first.joinWithNever

        // Longer than a server takes to look again: it does so every 5 seconds
        _ <- IO.sleep(6.seconds)
        waitingBefore <- waiting(db)
        runsBefore <- runs(db)

        messages <- WebSocketClient.connect(api, "?access_token=test-api-key").use { client =>
          start(db, ServerRole.Worker, workerEmbeddings, _.copy(ingestion = ingestion)).surround(for {
            _ <- eventually(runs(db))(all => all.count(_ == "gated manual succeeded") == 2 && all.contains("docs schedule succeeded"))
            _ <- eventually(waiting(db))(_.isEmpty)
            _ <- eventually(IO(client.events("docs")))(_.exists(_._1 == "completed"))
          } yield client.messages)
        }
        found <- rows(db, s"SELECT DISTINCT content FROM ${db.tableName} ORDER BY content")
      } yield {
        List(direct, later, firstRun, followUp).map(_._1) shouldBe List(Status.Created, Status.Accepted, Status.Ok, Status.Accepted)
        directly shouldBe 1
        apiEmbeddings.embeddedCount shouldBe 1
        waitingBefore should have size 2
        waitingBefore should contain("later")
        runsBefore shouldBe List("gated manual succeeded")
        found shouldBe List("Text about glaciers.", "Text about lakes.", "Text about rivers.", "Text about seas.")
        messages should not be empty
      }
    })
  }

  it should "follow a switch to another index, also while nobody uses it" in withContainers { pg =>
    val db = freshDatabase(pg)
    val otherModel = (c: AppConfig) => c.copy(embedding = c.embedding.copy(model = FakeEmbeddings.OtherModel))
    run(start(db, ServerRole.All).use(call(_, Method.PUT, "/api/v1/documents/doc", Some(Json.obj("content" -> "Text about lakes.".asJson)))) *>
      List(ServerRole.Api, ServerRole.Api, ServerRole.Worker).traverse(start(db, _, change = otherModel)).use { servers =>
        val (used, idle) = (servers(0), servers(1))
        for {
          started <- call(used, Method.POST, "/api/v1/index/rebuild", Some(Json.obj()))
          _ <- eventually(rows(db, "SELECT state FROM search_indexes ORDER BY id"))(_ == List("retired", "active"))
          _ <- execute(db, "UPDATE search_indexes SET state_since = state_since - interval '61 seconds'")
          removed <- call(used, Method.DELETE, "/api/v1/index/1")
          stats <- eventually(call(idle, Method.GET, "/api/v1/stats"))(_._1 == Status.Ok)
        } yield {
          started._1 shouldBe Status.Accepted
          removed._1 shouldBe Status.NoContent
          io.circe.parser.parse(stats._2).flatMap(_.hcursor.get[Int]("vectorCount")) shouldBe Right(1)
        }
      })
  }

  "A worker" should "answer health, readiness and metrics, and nothing else" in withContainers { pg =>
    val db = freshDatabase(pg)
    val metrics = (requireAuth: Boolean) => (c: AppConfig) => c.copy(metrics = MetricsConfig(enabled = true, requireAuth = requireAuth))
    val elsewhere = List(
      Method.GET -> "/", Method.GET -> "/admin", Method.GET -> "/docs", Method.GET -> "/ws", Method.GET -> "/api/v1/auth/config",
      Method.POST -> "/api/v1/auth/login", Method.GET -> "/api/v1/stats", Method.POST -> "/api/v1/query", Method.GET -> "/api/v1/documents",
      Method.PUT -> "/api/v1/documents/doc", Method.POST -> "/api/v1/ingest/run", Method.GET -> "/api/v1/config/runtime"
    )
    run((start(db, ServerRole.Worker, change = metrics(true)), start(db, ServerRole.Worker, change = metrics(false))).tupled.use { (closed, open) =>
      for {
        health <- List("/health", "/health/live", "/health/ready").traverse(call(closed, Method.GET, _, key = None))
        // Read in the background, soon after the start
        _ <- eventually(call(open, Method.GET, "/metrics", key = None))(_._2.contains("ragbox_documents_waiting"))
        scraped <- List(closed -> None, closed -> Some("test-api-key"), open -> None).traverse((server, key) => call(server, Method.GET, "/metrics", key = key))
        anonymous <- elsewhere.traverse((method, path) => call(closed, method, path, key = None))
        administrator <- elsewhere.traverse((method, path) => call(closed, method, path))
        socket <- WebSocketClient.connect(closed, "?access_token=test-api-key").use_.attempt
        written <- rows(db, "SELECT document_id FROM document_registry")
      } yield {
        health.map(_._1) shouldBe List.fill(3)(Status.Ok)
        health.last._2 should include("rag_instance")
        scraped.map(_._1) shouldBe List(Status.Unauthorized, Status.Ok, Status.Ok)
        elsewhere.zip(anonymous.map(_._1)).filter(_._2 != Status.Unauthorized) shouldBe Nil
        elsewhere.zip(administrator.map(_._1)).filter(_._2 != Status.NotFound) shouldBe Nil
        socket.isLeft shouldBe true
        written shouldBe Nil
      }
    })
  }

  it should "run the ingestion at startup" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(start(db, ServerRole.Worker, change = _.copy(ingestion = IngestionConfig(enabled = true, runOnStartup = true, sources = Seq(docs))))
      .surround(eventually(runs(db))(_ == List("docs startup succeeded")) *> eventually(waiting(db))(_.isEmpty)))
  }

  "A server without a role" should "do both" in withContainers { pg =>
    val db = freshDatabase(pg)
    testConfig(db).server.role shouldBe ServerRole.All
    run(start(db, testConfig(db).server.role, change = _.copy(ingestion = IngestionConfig(enabled = true, schedule = Some("1s"), sources = Seq(docs)))).use { server =>
      for {
        later <- call(server, Method.PUT, "/api/v1/documents/later?indexLater=true", Some(Json.obj("content" -> "Text about seas.".asJson)))
        _ <- eventually(runs(db))(_.contains("docs schedule succeeded"))
        _ <- eventually(waiting(db))(_.isEmpty)
        stats <- call(server, Method.GET, "/api/v1/stats")
      } yield {
        later._1 shouldBe Status.Accepted
        stats._1 shouldBe Status.Ok
      }
    })
  }
}
