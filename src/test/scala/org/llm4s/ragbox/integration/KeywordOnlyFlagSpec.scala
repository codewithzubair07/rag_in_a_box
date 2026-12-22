package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.testkit.{FakeEmbeddings, FakeLLM, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{CyclicBarrier, TimeUnit}
import scala.concurrent.duration._

/**
 * The `keywordOnly` response flag (#97) over HTTP, through the full application: true when the
 * embedding provider is down and hybrid search answers from keyword matches alone, and only then.
 */
class KeywordOnlyFlagSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val Question = "solar panels"

  private final class Fixture(app: HttpApp[IO], val embeddings: FakeEmbeddings, val llm: FakeLLM) {
    private def send(method: Method, path: String, body: Json): IO[Response[IO]] =
      app.run(Request[IO](method, Uri.unsafeFromString(path)).withEntity(body))

    def json(path: String, body: Json, method: Method = Method.POST): IO[(Status, Json)] =
      send(method, path, body).flatMap(r => r.as[Json].map(r.status -> _))

    def query(question: String, overrides: (String, Json)*): IO[(Status, Json)] =
      json("/api/v1/query", Json.obj("question" -> question.asJson, "overrides" -> Json.obj(overrides*)))

    /** The data of the `answer` event of a stream. */
    private def answerEvent(path: String, body: Json): IO[Json] =
      send(Method.POST, path, body).flatMap(_.as[String]).map { events =>
        val data = "event: answer\ndata: (.*)\n".r.findFirstMatchIn(events).getOrElse(fail(s"no answer event in: $events")).group(1)
        parse(data).fold(throw _, identity)
      }

    /** What each endpoint answers [[Question]] with, by name. */
    def everyEndpoint: IO[List[(String, Json)]] =
      for {
        session <- json("/api/v1/chat/sessions", Json.obj())
        messages = s"/api/v1/chat/sessions/${session._2.hcursor.downField("session").get[String]("id").toOption.get}/messages"
        search <- json("/api/v1/search", Json.obj("query" -> Question.asJson))
        query <- query(Question)
        streamed <- answerEvent("/api/v1/query/stream", Json.obj("question" -> Question.asJson))
        chat <- json(messages, Json.obj("content" -> Question.asJson))
        chatStreamed <- answerEvent(s"$messages/stream", Json.obj("content" -> Question.asJson))
      } yield List(
        "search" -> search._2, "query" -> query._2, "query/stream" -> streamed, "chat" -> chat._2, "chat stream" -> chatStreamed
      )
  }

  private def withFixture[A](permissions: Boolean = true)(test: Fixture => IO[A]): A = withContainers { pg =>
    val db = freshDatabase(pg)
    val (embeddings, llm) = (FakeEmbeddings(), FakeLLM())
    (for {
      ds <- pool(db)
      rag <- if (permissions) permissionService(db, embeddings, Some(llm)) else plainService(db, embeddings, Some(llm))
      config = testConfig(db, Some(llm))
      app <- RagboxApp.resource(config.copy(security = config.security.copy(apiKey = None)), ds, rag)
    } yield app).use { app =>
      for {
        wsb <- WebSocketBuilder2[IO]
        f = new Fixture(app.httpApp(wsb), embeddings, llm)
        added <- f.json("/api/v1/documents", Json.obj("content" -> "Solar panels convert sunlight.".asJson, "filename" -> "solar.txt".asJson))
        _ = withClue(added._2.noSpaces)(added._1.isSuccess shouldBe true)
        result <- test(f)
      } yield result
    }.timeout(120.seconds).unsafeRunSync()
  }

  private def keywordOnly(body: Json): Option[Boolean] = body.hcursor.get[Boolean]("keywordOnly").toOption
  private def contexts(body: Json): Int = body.hcursor.downField("contexts").values.fold(0)(_.size)

  "keywordOnly" should "be true on every endpoint while the embedding provider is down, and false otherwise" in withFixture() { f =>
    for {
      up <- f.everyEndpoint
      _ <- IO(f.embeddings.failing = true)
      down <- f.everyEndpoint
      // Keyword matches have no similarity, so a threshold drops them all
      threshold <- f.query(Question, "similarityThreshold" -> 0.5.asJson)
      _ <- IO(f.embeddings.failing = false)
      again <- f.everyEndpoint
    } yield {
      List(up, again).foreach(_.foreach { case (endpoint, body) => withClue(s"$endpoint: ")(keywordOnly(body) shouldBe Some(false)) })
      down.foreach { case (endpoint, body) => withClue(s"$endpoint: ")(keywordOnly(body) shouldBe Some(true)) }
      down.toMap.apply("search").hcursor.get[Int]("count") shouldBe Right(1)
      contexts(down.toMap.apply("query")) shouldBe 1
      (contexts(threshold._2), keywordOnly(threshold._2)) shouldBe (0, Some(true))
    }
  }

  it should "be false when keyword_only was asked for; vector_only fails instead of falling back" in withFixture() { f =>
    for {
      _ <- IO(f.embeddings.failing = true)
      keyword <- f.query(Question, "fusionStrategy" -> "keyword_only".asJson)
      weighted <- f.query(Question, "fusionStrategy" -> "weighted".asJson)
      vector <- f.query(Question, "fusionStrategy" -> "vector_only".asJson)
    } yield {
      (keyword._1, keywordOnly(keyword._2), contexts(keyword._2)) shouldBe (Status.Ok, Some(false), 1)
      (weighted._1, keywordOnly(weighted._2)) shouldBe (Status.Ok, Some(true))
      vector._1 shouldBe Status.InternalServerError
    }
  }

  it should "be set for a query an experiment routes" in withFixture() { f =>
    for {
      created <- f.json("/api/v1/experiments", Json.obj(
        "name" -> "weighted".asJson, "trafficSplit" -> 1.0.asJson, "variantConfig" -> Json.obj("fusionStrategy" -> "weighted".asJson)))
      id = created._2.hcursor.downField("experiment").get[String]("id").getOrElse(fail(created._2.noSpaces))
      started <- f.json(s"/api/v1/experiments/$id/start", Json.obj(), Method.PUT)
      up <- f.query(Question)
      _ <- IO(f.embeddings.failing = true)
      down <- f.query(Question)
    } yield {
      started._1 shouldBe Status.Ok
      List(up, down).map(r => keywordOnly(r._2)) shouldBe List(Some(false), Some(true))
    }
  }

  it should "not mix two queries running at once" in withFixture() { f =>
    f.embeddings.failingOn = _ == Question
    // Each query reaches the model only once the other has searched too
    val bothSearched = new CyclicBarrier(2)
    f.llm.beforeAnswer = () => { bothSearched.await(30, TimeUnit.SECONDS); () }
    (1 to 5).toList.traverse_ { round =>
      (f.query("panels solar"), f.query(Question)).parTupled.map { case (up, down) =>
        withClue(s"round $round: ")((keywordOnly(up._2), keywordOnly(down._2)) shouldBe (Some(false), Some(true)))
      }
    }
  }

  "Without permission mode, a query" should "fail while the embedding provider is down, with any strategy" in withFixture(permissions = false) { f =>
    for {
      up <- f.everyEndpoint
      _ <- IO(f.embeddings.failing = true)
      down <- List("rrf", "weighted", "vector_only", "keyword_only").traverse(s => f.query(Question, "fusionStrategy" -> s.asJson))
      search <- f.json("/api/v1/search", Json.obj("query" -> Question.asJson))
    } yield {
      up.foreach { case (endpoint, body) => withClue(s"$endpoint: ")(keywordOnly(body) shouldBe Some(false)) }
      (search :: down).map(_._1).distinct shouldBe List(Status.InternalServerError)
    }
  }
}
