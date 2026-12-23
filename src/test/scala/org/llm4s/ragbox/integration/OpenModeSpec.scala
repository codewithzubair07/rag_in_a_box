package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe.CirceEntityCodec._
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.testkit.{FakeLLM, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** What the quickstart does: a new server without sign-in, over an empty database. */
class OpenModeSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  "A fresh server without sign-in" should "ingest and answer with no set-up" in withContainers { pg =>
    val db = freshDatabase(pg)
    val config = testConfig(db, Some(FakeLLM()))
    config.security.auth.mode shouldBe org.llm4s.ragbox.config.AuthMode.Open
    (for {
      ds <- pool(db)
      rag <- ragService(db, llm = Some(FakeLLM()))
      app <- RagboxApp.resource(config.copy(security = config.security.copy(apiKey = None)), ds, rag)
    } yield app).use { app =>
      WebSocketBuilder2[IO].flatMap { wsb =>
        def post(path: String, body: (String, Json)*): IO[(Status, Json)] =
          app.httpApp(wsb).run(Request[IO](Method.POST, Uri.unsafeFromString(path)).withEntity(Json.obj(body*)))
            .flatMap(r => r.as[Json].map(r.status -> _))
        for {
          added <- post("/api/v1/documents", "content" -> "Solar panels convert sunlight.".asJson, "filename" -> "solar.txt".asJson)
          answer <- post("/api/v1/query", "question" -> "What do solar panels convert?".asJson)
        } yield {
          added._1 shouldBe Status.Created
          answer._1 shouldBe Status.Ok
          answer._2.hcursor.get[String]("answer") shouldBe Right(FakeLLM.Answer)
          answer._2.hcursor.downField("contexts").values.map(_.size) shouldBe Some(1)
        }
      }
    }.unsafeRunSync()
  }
}
