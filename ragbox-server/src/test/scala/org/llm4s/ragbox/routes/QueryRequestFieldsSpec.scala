package org.llm4s.ragbox.routes

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.parser.parse
import org.http4s._
import org.http4s.circe._
import org.http4s.headers.`Content-Type`
import org.http4s.implicits._
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.testkit.{InMemoryQueryLogRegistry, MockRAGService}
import org.llm4s.ragbox.testkit.TestAuth.*
import org.llm4s.vectorstore.MetadataFilter.{And, In}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The optional `/query` request fields: `includeMetadata` and the `overrides` (#53), and the metadata `filter` (#169). */
class QueryRequestFieldsSpec extends AnyFlatSpec with Matchers {

  private val context = ContextItem("chunk", 0.8, Map("docId" -> "doc-1", "source" -> "a.md"), Some("doc-1"), Some(2))

  private def setup(): (MockRAGService, HttpRoutes[IO]) = {
    val service = MockRAGService()
    service.setQueryResponse(QueryResponse("answer", Seq(context)))
    service -> QueryRoutes.routes(service, InMemoryQueryLogRegistry()).asAdmin
  }

  private def post(routes: HttpRoutes[IO], path: String, body: String): Response[IO] =
    routes.orNotFound.run(
      Request[IO](Method.POST, Uri.unsafeFromString(path))
        .withEntity(body)
        .withContentType(`Content-Type`(MediaType.application.json))
    ).unsafeRunSync()

  private def contexts(response: Response[IO]): Vector[Json] =
    response.as[Json].unsafeRunSync().hcursor.downField("contexts").as[Vector[Json]].toOption.get

  "includeMetadata" should "return chunk metadata by default and when true" in {
    val (_, routes) = setup()
    Seq("""{"question": "q"}""", """{"question": "q", "includeMetadata": true}""").foreach { body =>
      val ctx = contexts(post(routes, "/api/v1/query", body)).head
      ctx.hcursor.downField("metadata").downField("source").as[String] shouldBe Right("a.md")
    }
  }

  it should "leave the metadata out when false, keeping documentId and chunkIndex" in {
    val (_, routes) = setup()
    val ctx = contexts(post(routes, "/api/v1/query", """{"question": "q", "includeMetadata": false}""")).head
    ctx.hcursor.downField("metadata").as[Map[String, String]] shouldBe Right(Map.empty)
    ctx.hcursor.downField("documentId").as[String] shouldBe Right("doc-1")
    ctx.hcursor.downField("chunkIndex").as[Int] shouldBe Right(2)
    ctx.hcursor.downField("content").as[String] shouldBe Right("chunk")
  }

  it should "apply to streamed contexts too" in {
    val (_, routes) = setup()
    val body = post(routes, "/api/v1/query/stream", """{"question": "q", "includeMetadata": false}""").as[String].unsafeRunSync()
    val contextEvent = body.split("\n\n").find(_.startsWith("event: context")).get
    val data = parse(contextEvent.linesIterator.find(_.startsWith("data: ")).get.stripPrefix("data: ")).toOption.get
    data.hcursor.downField("context").downField("metadata").as[Map[String, String]] shouldBe Right(Map.empty)
  }

  "overrides.similarityThreshold" should "be passed to the query" in {
    val (service, routes) = setup()
    post(routes, "/api/v1/query", """{"question": "q", "overrides": {"similarityThreshold": 0.75}}""").status shouldBe Status.Ok
    service.getQueryOverrides.last.similarityThreshold shouldBe Some(0.75)
  }

  it should "be rejected outside 0 to 1" in {
    val (service, routes) = setup()
    Seq("1.5", "-0.1").foreach { t =>
      val response = post(routes, "/api/v1/query", s"""{"question": "q", "overrides": {"similarityThreshold": $t}}""")
      response.status shouldBe Status.BadRequest
      response.as[String].unsafeRunSync() should include("similarityThreshold must be between 0 and 1")
    }
    service.getQueryOverrides shouldBe empty
  }

  "overrides.llmTemperature" should "be passed to the query, on /query and on a stream" in {
    val (service, routes) = setup()
    Seq("/api/v1/query", "/api/v1/query/stream").foreach { path =>
      val response = post(routes, path, """{"question": "q", "overrides": {"llmTemperature": 0.7}}""")
      response.status shouldBe Status.Ok
      response.as[String].unsafeRunSync() should not be empty
    }
    service.getQueryOverrides.map(_.llmTemperature) shouldBe Seq(Some(0.7), Some(0.7))
  }

  it should "be rejected outside 0 to 2, on /query and before a stream starts" in {
    val (service, routes) = setup()
    for (path <- Seq("/api/v1/query", "/api/v1/query/stream"); t <- Seq("2.5", "-0.1")) {
      val response = post(routes, path, s"""{"question": "q", "overrides": {"llmTemperature": $t}}""")
      response.status shouldBe Status.BadRequest
      response.as[String].unsafeRunSync() should include("llmTemperature must be between 0 and 2")
    }
    service.getQueryOverrides shouldBe empty
  }

  "POST /api/v1/query/stream" should "send the contexts, the answer in chunks, then the whole answer" in {
    val (_, routes) = setup()
    val body = post(routes, "/api/v1/query/stream", """{"question": "q"}""").as[String].unsafeRunSync()
    val events = body.split("\n\n").toSeq.filter(_.nonEmpty).map { block =>
      val lines = block.split("\n")
      lines.find(_.startsWith("event: ")).get.stripPrefix("event: ") ->
        parse(lines.find(_.startsWith("data: ")).get.stripPrefix("data: ")).toOption.get
    }
    events.map(_._1) shouldBe Seq("start", "context", "chunk", "answer", "complete")
    events(2)._2.hcursor.get[String]("chunk") shouldBe Right("answer")
    events(3)._2.hcursor.get[String]("answer") shouldBe Right("answer")
    events.last._2.hcursor.get[String]("queryId") shouldBe events.head._2.hcursor.get[String]("queryId")
  }

  "topK" should "be rejected below 1, on every query endpoint" in {
    val (_, routes) = setup()
    Seq(
      "/api/v1/query" -> """{"question": "q", "topK": 0}""",
      "/api/v1/query" -> """{"question": "q", "overrides": {"topK": -1}}""",
      "/api/v1/query/stream" -> """{"question": "q", "topK": 0}""",
      "/api/v1/search" -> """{"query": "q", "topK": 0}"""
    ).foreach { case (path, body) =>
      val response = post(routes, path, body)
      response.status shouldBe Status.BadRequest
      response.as[String].unsafeRunSync() should include("topK must be at least 1")
    }
  }

  it should "be rejected above 100, on every query endpoint" in {
    val (service, routes) = setup()
    Seq(
      "/api/v1/query" -> """{"question": "q", "topK": 101}""",
      "/api/v1/query" -> """{"question": "q", "overrides": {"topK": 101}}""",
      "/api/v1/query/stream" -> """{"question": "q", "topK": 101}""",
      "/api/v1/query/stream" -> """{"question": "q", "overrides": {"topK": 101}}""",
      "/api/v1/search" -> """{"query": "q", "topK": 101}"""
    ).foreach { case (path, body) =>
      val response = post(routes, path, body)
      response.status shouldBe Status.BadRequest
      response.as[String].unsafeRunSync() should include("topK must be at most 100 (got 101)")
    }
    service.getQueryOverrides shouldBe empty
    post(routes, "/api/v1/query", """{"question": "q", "topK": 100}""").status shouldBe Status.Ok
    post(routes, "/api/v1/search", """{"query": "q", "topK": 100}""").status shouldBe Status.Ok
  }

  /** Every endpoint that takes a `filter`, with a request that has this one. */
  private def filtered(filter: String): Seq[(String, String)] = Seq(
    "/api/v1/query" -> s"""{"question": "q", "filter": $filter}""",
    "/api/v1/query/stream" -> s"""{"question": "q", "filter": $filter}""",
    "/api/v1/search" -> s"""{"query": "q", "filter": $filter}"""
  )

  "filter" should "be passed on, on every query endpoint" in {
    val (service, routes) = setup()
    filtered("""{"lang": ["en"], "team": ["docs", "support"]}""").foreach { case (path, body) =>
      val response = post(routes, path, body)
      withClue(s"$path: ")(response.status shouldBe Status.Ok)
      response.as[String].unsafeRunSync() should not be empty
    }
    service.getFilters shouldBe Seq.fill(3)(Some(And(In("lang", Set("en")), In("team", Set("docs", "support")))))
  }

  it should "change nothing when it is missing or null" in {
    val (service, routes) = setup()
    (filtered("null") ++ Seq("/api/v1/query" -> """{"question": "q"}""", "/api/v1/search" -> """{"query": "q"}""")).foreach { case (path, body) =>
      val response = post(routes, path, body)
      withClue(s"$path: ")(response.status shouldBe Status.Ok)
      response.as[String].unsafeRunSync() should not be empty
    }
    service.getFilters shouldBe Seq.fill(5)(None)
  }

  it should "be rejected when it is malformed, on every query endpoint and before a stream starts" in {
    val (service, routes) = setup()
    def values(n: Int) = (1 to n).map(i => s"\"v$i\"").mkString("[", ",", "]")
    def fields(n: Int) = (1 to n).map(i => s"\"f$i\": [\"v\"]").mkString("{", ",", "}")
    Seq(
      "{}" -> "filter must name at least one field",
      """{"lang": []}""" -> "filter field 'lang' needs at least one value",
      s"""{"lang": ${values(101)}}""" -> "filter field 'lang' has too many values: 101 exceeds maximum of 100",
      fields(11) -> "filter has too many fields: 11 exceeds maximum of 10",
      """{"lang": ["e\u0000n"]}""" -> "filter must not contain null characters",
      """{"la\u0000ng": ["en"]}""" -> "filter must not contain null characters",
      """{"lang": "en"}""" -> "Invalid request body",
      """{"year": [2026]}""" -> "Invalid request body",
      """{"lang": [null]}""" -> "Invalid request body",
      """{"lang": null}""" -> "Invalid request body",
      """{"year": {"gte": "2026"}}""" -> "Invalid request body",
      """["lang"]""" -> "Invalid request body"
    ).foreach { case (filter, message) =>
      filtered(filter).foreach { case (path, body) =>
        withClue(s"$path, ${filter.take(40)}: ") {
          val response = post(routes, path, body)
          response.status shouldBe Status.BadRequest
          response.as[String].unsafeRunSync() should include(message)
        }
      }
    }
    service.getFilters shouldBe empty
    filtered(s"""{"lang": ${values(100)}}""").foreach { case (path, body) => post(routes, path, body).status shouldBe Status.Ok }
    filtered(fields(10)).foreach { case (path, body) => post(routes, path, body).status shouldBe Status.Ok }
  }

  it should "say which field of a malformed filter is wrong" in {
    val (_, routes) = setup()
    post(routes, "/api/v1/search", """{"query": "q", "filter": {"lang": ["en"], "year": [2026]}}""").as[String].unsafeRunSync() should
      (include("year") and not include "2026")
  }
}
