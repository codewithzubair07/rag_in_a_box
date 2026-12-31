package org.llm4s.ragbox.routes

import scala.compiletime.uninitialized
import org.llm4s.ragbox.testkit.TestAuth.*

import cats.effect.IO
import cats.effect.unsafe.{IORuntime, Scheduler}
import cats.effect.unsafe.implicits.global
import io.circe.parser._
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.implicits._
import org.http4s.headers.`Content-Type`
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.BeforeAndAfterEach
import org.llm4s.ragbox.testkit.{MockRAGService, InMemoryQueryLogRegistry, TestFixtures}
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.service.RAGService
import org.llm4s.vectorstore.MetadataFilter

import scala.concurrent.duration._

class QueryRoutesSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  private var mockService: MockRAGService = uninitialized
  private var queryLogRegistry: InMemoryQueryLogRegistry = uninitialized
  private var routes: HttpRoutes[IO] = uninitialized

  override def beforeEach(): Unit = {
    mockService = MockRAGService()
    queryLogRegistry = InMemoryQueryLogRegistry()
    routes = QueryRoutes.routes(mockService, queryLogRegistry).asAdmin
  }

  // ============================================================
  // POST /api/v1/query - Query with answer
  // ============================================================

  "POST /api/v1/query" should "return answer for valid query" in {
    // Set up mock response
    mockService.setQueryResponse(QueryResponse(
      answer = "This is the mock answer",
      contexts = Seq(
        ContextItem(
          content = "Relevant context",
          score = 0.9,
          metadata = Map("docId" -> "doc-1"),
          documentId = Some("doc-1"),
          chunkIndex = Some(0)
        )
      ),
      usage = Some(UsageInfo(100, 50, 150))
    ))

    val body = """{"question": "What is RAG?"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/query")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.Ok

    val responseBody = response.as[String].unsafeRunSync()
    responseBody should include("This is the mock answer")
    responseBody should include("contexts")
  }

  it should "log a latency that a change of the server's clock does not skew" in {
    @volatile var clockChange = 0L
    val clock = new Scheduler {
      def sleep(delay: FiniteDuration, task: Runnable): Runnable = global.scheduler.sleep(delay, task)
      def nowMillis(): Long = global.scheduler.nowMillis() + clockChange
      def monotonicNanos(): Long = global.scheduler.monotonicNanos()
    }
    val service = new MockRAGService() {
      override def answer(
        principal: Principal, question: String, collectionPattern: String, topK: Option[Int], overrides: RAGService.SettingsOverride,
        filter: Option[MetadataFilter]
      ): IO[QueryResponse] =
        IO { clockChange = (-1).hour.toMillis } *> super.answer(principal, question, collectionPattern, topK, overrides, filter)
    }
    val request = Request[IO](Method.POST, uri"/api/v1/query").withEntity("""{"question": "What is RAG?"}""")
      .withContentType(`Content-Type`(MediaType.application.json))
    val runtime = IORuntime.builder().setScheduler(clock, () => ()).build()
    try QueryRoutes.routes(service, queryLogRegistry).asAdmin.orNotFound.run(request).unsafeRunSync()(using runtime)
    finally runtime.shutdown()

    val logged = queryLogRegistry.list(None, None, None).unsafeRunSync()._1
    logged should have size 1
    logged.head.totalLatencyMs should (be >= 0 and be < 60000)
  }

  it should "include usage information" in {
    mockService.setQueryResponse(QueryResponse(
      answer = "Answer",
      contexts = Seq.empty,
      usage = Some(UsageInfo(100, 50, 150))
    ))

    val body = """{"question": "What is RAG?"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/query")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.Ok

    val responseBody = response.as[String].unsafeRunSync()
    responseBody should include("usage")
    responseBody should include("promptTokens")
    responseBody should include("completionTokens")
  }

  it should "support collection filter" in {
    mockService.setQueryResponse(QueryResponse("Answer", Seq.empty, None))

    val body = """{"question": "What is RAG?", "collection": "test-collection"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/query")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.Ok
  }

  it should "support topK parameter" in {
    mockService.setQueryResponse(QueryResponse("Answer", Seq.empty, None))

    val body = """{"question": "What is RAG?", "topK": 10}"""
    val request = Request[IO](Method.POST, uri"/api/v1/query")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.Ok

    // Verify topK was passed
    mockService.getQueryCalls.head._2 shouldBe Some(10)
  }

  it should "log query to registry" in {
    mockService.setQueryResponse(QueryResponse("Answer", Seq.empty, None))

    val body = """{"question": "What is RAG?"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/query")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    // The query is logged before the response is returned, so no wait is needed
    routes.orNotFound.run(request).unsafeRunSync()

    queryLogRegistry.logCount shouldBe 1
  }

  it should "return error when query fails" in {
    mockService.setError(new RuntimeException("relation \"query_secrets\" does not exist"))

    val body = """{"question": "What is RAG?"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/query")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.InternalServerError

    val responseBody = response.as[String].unsafeRunSync()
    // A generic 500: the exception's text is logged, never sent
    responseBody should include("internal_error")
    responseBody should not include "query_secrets"

    mockService.clearError()
  }

  // ============================================================
  // POST /api/v1/search - Search without answer
  // ============================================================

  "POST /api/v1/search" should "return search results" in {
    mockService.setSearchResponse(SearchResponse(
      results = Seq(
        ContextItem(
          content = "Search result content",
          score = 0.85,
          metadata = Map("docId" -> "doc-1"),
          documentId = Some("doc-1"),
          chunkIndex = Some(0)
        )
      ),
      count = 1
    ))

    val body = """{"query": "RAG"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/search")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.Ok

    val responseBody = response.as[String].unsafeRunSync()
    responseBody should include("results")
    responseBody should include("Search result content")
    responseBody should include("\"count\":1")
  }

  it should "support collection filter" in {
    mockService.setSearchResponse(SearchResponse(Seq.empty, 0))

    val body = """{"query": "RAG", "collection": "test-collection"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/search")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.Ok
  }

  it should "support topK parameter" in {
    mockService.setSearchResponse(SearchResponse(Seq.empty, 0))

    val body = """{"query": "RAG", "topK": 5}"""
    val request = Request[IO](Method.POST, uri"/api/v1/search")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.Ok

    mockService.getSearchCalls.head._2 shouldBe Some(5)
  }

  it should "return error when search fails" in {
    mockService.setError(new RuntimeException("relation \"search_secrets\" does not exist"))

    val body = """{"query": "RAG"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/search")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.InternalServerError

    val responseBody = response.as[String].unsafeRunSync()
    responseBody should include("internal_error")
    responseBody should not include "search_secrets"

    mockService.clearError()
  }

  it should "return empty results when no matches" in {
    mockService.setSearchResponse(SearchResponse(Seq.empty, 0))

    val body = """{"query": "nonexistent term"}"""
    val request = Request[IO](Method.POST, uri"/api/v1/search")
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.application.json))

    val response = routes.orNotFound.run(request).unsafeRunSync()

    response.status shouldBe Status.Ok

    val responseBody = response.as[String].unsafeRunSync()
    responseBody should include("\"results\":[]")
    responseBody should include("\"count\":0")
  }
}
