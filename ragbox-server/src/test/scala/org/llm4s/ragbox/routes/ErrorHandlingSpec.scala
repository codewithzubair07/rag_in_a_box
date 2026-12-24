package org.llm4s.ragbox.routes

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import ch.qos.logback.classic.{Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.circe.Json
import org.http4s._
import org.http4s.circe._
import org.http4s.implicits._
import org.llm4s.ragbox.service.{ConflictError, ForbiddenError, InvalidRequestError, LlmUnavailableError, NotFoundError}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import scala.jdk.CollectionConverters._

class ErrorHandlingSpec extends AnyFlatSpec with Matchers {

  private def respond(error: Throwable): (Status, Json) = {
    val routes = ErrorHandling(HttpRoutes.of[IO] { case _ => IO.raiseError(error) })
    val response = routes.orNotFound.run(Request[IO](Method.GET, uri"/x")).unsafeRunSync()
    response.status -> response.as[Json].unsafeRunSync()
  }

  private def fields(json: Json): (String, String) =
    (json.hcursor.get[String]("error").toOption.get, json.hcursor.get[String]("message").toOption.get)

  "ErrorHandling" should "map service errors to their status with their message" in {
    respond(InvalidRequestError("bad pattern")) shouldBe (Status.BadRequest -> respond(InvalidRequestError("bad pattern"))._2)
    fields(respond(InvalidRequestError("bad pattern"))._2) shouldBe ("bad_request" -> "bad pattern")
    respond(ForbiddenError("not yours"))._1 shouldBe Status.Forbidden
    fields(respond(ForbiddenError("not yours"))._2) shouldBe ("forbidden" -> "not yours")
    respond(NotFoundError("no such thing"))._1 shouldBe Status.NotFound
    fields(respond(ConflictError("exists"))._2) shouldBe ("conflict" -> "exists")
    respond(ConflictError("exists"))._1 shouldBe Status.Conflict
  }

  it should "answer a missing LLM with a configuration error" in {
    val (status, json) = respond(LlmUnavailableError())
    status shouldBe Status.BadRequest
    fields(json) shouldBe ("configuration_error" -> LlmUnavailableError.ClientMessage)
  }

  it should "answer any other error with a generic 500 that hides its message" in {
    val (status, json) = respond(new RuntimeException("ERROR: relation \"hidden_table\" does not exist"))
    status shouldBe Status.InternalServerError
    fields(json) shouldBe ("internal_error" -> ErrorHandling.InternalErrorMessage)
    json.noSpaces should not include "hidden_table"
  }

  it should "log the path of a failed request without the secrets of a document id that is a URL" in {
    val log = new ListAppender[ILoggingEvent]()
    val errors = LoggerFactory.getLogger("org.llm4s.ragbox.errors").asInstanceOf[LogbackLogger]
    log.start()
    errors.addAppender(log)
    val uri = uri"/api/v1/documents/https%3A%2F%2Fdocs.example.com%2Fa%3Ftoken%3Dqw55wq"
    try ErrorHandling.toResponse(Request[IO](Method.GET, uri), new RuntimeException("no connection")).unsafeRunSync()
    finally errors.detachAppender(log)
    val logged = log.list.asScala.map(_.getFormattedMessage).filter(_.contains("docs.example.com"))
    logged should have size 1
    logged.head should not include "qw55wq"
  }

  it should "answer an undecodable body with a 400" in {
    val (status, json) = respond(MalformedMessageBodyFailure("Invalid JSON"))
    status shouldBe Status.BadRequest
    fields(json)._1 shouldBe "bad_request"
  }

  "clientMessage" should "pass service errors through and hide the rest" in {
    ErrorHandling.clientMessage(InvalidRequestError("bad"), "Query failed").unsafeRunSync() shouldBe "bad"
    ErrorHandling.clientMessage(LlmUnavailableError(), "Query failed").unsafeRunSync() shouldBe LlmUnavailableError.ClientMessage
    ErrorHandling.clientMessage(new RuntimeException("jdbc detail"), "Query failed").unsafeRunSync() shouldBe "Query failed"
  }
}
