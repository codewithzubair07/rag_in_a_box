package org.llm4s.ragbox.routes

import cats.effect.IO
import io.circe.Decoder
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.circe.CirceEntityDecoder._
import org.http4s.dsl.io._
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.model.IndexesResponse
import org.llm4s.ragbox.service.RAGService

/** Rebuilding the index next to the one that is searched, and switching (administrators only). See `IndexRebuild`. */
object IndexRoutes {

  final case class RebuildRequest(
    acceptMissingDocuments: Option[Boolean] = None,
    embeddingProvider: Option[String] = None,
    address: Option[String] = None,
    embeddingModel: Option[String] = None,
    destination: Option[String] = None
  ) derives Decoder
  final case class ActivateRequest(evenIfIncomplete: Option[Boolean] = None) derives Decoder
  final case class RetryRequest(documentId: Option[String] = None) derives Decoder

  def routes(ragService: RAGService): AuthedRoutes[Principal, IO] = Authz.adminOnlyWhen(Authz.under("/api/v1/index"))(AuthedRoutes.of[Principal, IO] {

    // GET /api/v1/index - The indexes, and how far each is
    case GET -> Root / "api" / "v1" / "index" as _ =>
      ragService.indexes.flatMap(_.list).flatMap(all => Ok(IndexesResponse(all).asJson))

    // GET /api/v1/index/estimate - What a rebuild would cost, and where the documents would be sent
    case GET -> Root / "api" / "v1" / "index" / "estimate" as _ =>
      ragService.indexes.flatMap(_.estimate).flatMap(estimate => Ok(estimate.asJson))

    // POST /api/v1/index/rebuild - Build an index with the configured settings
    case (req @ POST -> Root / "api" / "v1" / "index" / "rebuild") as _ =>
      req.as[RebuildRequest].flatMap(body => ragService.indexes.flatMap(
        _.start(body.acceptMissingDocuments.contains(true), body.embeddingProvider, body.address, body.embeddingModel, body.destination)
      )).flatMap(started => Accepted(started.asJson))

    // PUT /api/v1/index/:id/pause - Stop filling it for now
    case PUT -> Root / "api" / "v1" / "index" / IntVar(id) / "pause" as _ =>
      ragService.indexes.flatMap(_.pause(id, paused = true)).flatMap(now => Ok(now.asJson))

    // PUT /api/v1/index/:id/resume - Go on
    case PUT -> Root / "api" / "v1" / "index" / IntVar(id) / "resume" as _ =>
      ragService.indexes.flatMap(_.pause(id, paused = false)).flatMap(now => Ok(now.asJson))

    // PUT /api/v1/index/:id/activate - Search it from now on: go back to it, or do not wait for the rest
    case (req @ PUT -> Root / "api" / "v1" / "index" / IntVar(id) / "activate") as _ =>
      req.as[ActivateRequest].flatMap(body => ragService.indexes.flatMap(_.activate(id, body.evenIfIncomplete.contains(true)))).flatMap(now => Ok(now.asJson))

    // POST /api/v1/index/:id/retry - Try the documents that failed again now, or one of them
    case (req @ POST -> Root / "api" / "v1" / "index" / IntVar(id) / "retry") as _ =>
      req.as[RetryRequest].flatMap(body => ragService.indexes.flatMap(_.retry(id, body.documentId))).flatMap(now => Ok(now.asJson))

    // DELETE /api/v1/index/:id - Cancel building it, or remove a retired one
    case DELETE -> Root / "api" / "v1" / "index" / IntVar(id) as _ =>
      ragService.indexes.flatMap(_.remove(id)) *> NoContent()
  })
}
