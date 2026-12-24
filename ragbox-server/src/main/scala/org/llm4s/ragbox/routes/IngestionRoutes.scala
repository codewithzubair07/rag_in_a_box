package org.llm4s.ragbox.routes

import cats.effect.IO
import io.circe.syntax._
import org.http4s._
import org.llm4s.ragbox.auth.Principal
import org.http4s.circe._
import org.http4s.circe.CirceEntityCodec._
import org.http4s.dsl.io._
import org.http4s.dsl.impl.OptionalQueryParamDecoderMatcher
import cats.syntax.all._
import org.llm4s.ragbox.ingestion.{IngestionAlreadyRunning, IngestionRequestRejected, IngestionService, DirectorySourceConfig, UrlSourceConfig, DatabaseSourceConfig, WebCrawlerSourceConfig, S3SourceConfig, UrlPolicy}
import org.llm4s.ragbox.model._

/**
 * HTTP routes for document ingestion.
 *
 * The one-shot directory and URL endpoints are checked against the ingestion policy (allowed
 * roots, URL rules; see [[org.llm4s.ragbox.ingestion.PathPolicy]] and
 * [[org.llm4s.ragbox.ingestion.UrlPolicy]]); a refused request gets 400 Bad Request.
 *
 * Every route here is an administrator operation (it reads server files, fetches URLs, or runs
 * configured sources), so non-admin principals get 403 (#13).
 */
object IngestionRoutes {

  private object MaxRemovals extends Params.Validating[Int]("maxRemovals")(using
    QueryParamDecoder[Int].emap(n => Either.cond(n >= 0, n, ParseFailure("Negative number", "Expected 0 or more")))
  )

  private object SourceParam extends OptionalQueryParamDecoderMatcher[String]("source")

  /** Default and maximum page sizes of GET /ingest/runs. */
  val DefaultPageSize: Int = 50
  val MaxPageSize: Int = 100

  // Every ingestion endpoint is admin-only: they read server files, fetch URLs or run the configured sources.
  def routes(ingestionService: IngestionService): AuthedRoutes[Principal, IO] = Authz.adminOnlyWhen(Authz.under("/api/v1/ingest"))(AuthedRoutes.of[Principal, IO] {

    // POST /api/v1/ingest/directory - One-shot directory ingestion
    case (req @ POST -> Root / "api" / "v1" / "ingest" / "directory") as _ =>
      req.as[DirectoryIngestRequest].flatMap { body =>
        ingestionService.ingestDirectory(
          path = body.path,
          patterns = body.patterns.map(_.toSet).getOrElse(Set("*.md", "*.txt", "*.pdf")),
          recursive = body.recursive.getOrElse(true),
          metadata = body.metadata.getOrElse(Map.empty)
        ).flatMap(resultResponse).recoverWith(rejected)
      }

    // POST /api/v1/ingest/url - One-shot URL ingestion
    case (req @ POST -> Root / "api" / "v1" / "ingest" / "url") as _ =>
      req.as[UrlIngestRequest].flatMap { body =>
        ingestionService.ingestUrls(urls = body.urls, metadata = body.metadata.getOrElse(Map.empty))
          .flatMap(resultResponse).recoverWith(rejected)
      }

    // POST /api/v1/ingest/run - Run all configured sources
    case POST -> Root / "api" / "v1" / "ingest" / "run" as _ =>
      ingestionService.runAll().flatMap(results => Ok(results.map(toIngestResponse).asJson)).recoverWith(rejected)

    // POST /api/v1/ingest/run/:source - Run specific source; ?maxRemovals=N approves up to N removals in this run
    case POST -> Root / "api" / "v1" / "ingest" / "run" / sourceName :? MaxRemovals(maxRemovals) as _ =>
      Params.withValid(Params.opt(maxRemovals)) { approved =>
        ingestionService.runSource(sourceName, approved).flatMap {
          case Some(result) => resultResponse(result)
          case None => NotFound(ErrorResponse.notFound(s"Source '$sourceName' not found").asJson)
        }.recoverWith(rejected)
      }

    // GET /api/v1/ingest/status - Get ingestion status
    case GET -> Root / "api" / "v1" / "ingest" / "status" as principal =>
      for {
        status <- ingestionService.getStatus
        sources <- ingestionService.listSources
        response <- Ok(IngestionStatusResponse(
          running = status.running,
          lastRun = status.lastRun,
          lastResults = status.lastResults.map(toIngestResponse),
          nextScheduledRun = status.nextScheduledRun,
          sources = sources.map(toSourceInfo)
        ).asJson)
      } yield response

    // GET /api/v1/ingest/runs - The history of runs, newest first; ?source= for one source
    case GET -> Root / "api" / "v1" / "ingest" / "runs"
        :? SourceParam(source) +& Params.Page(page) +& Params.PageSize(pageSize) as _ =>
      Params.withValid((Params.opt(page), Params.opt(pageSize)).tupled) { case (page, pageSize) =>
        val paging = Params.Paging(page, pageSize, DefaultPageSize, MaxPageSize)
        ingestionService.listRuns(source, paging.pageSize, paging.offset).flatMap { case (runs, total) =>
          Ok(IngestionRunListResponse(runs, total, paging.page, paging.pageSize).asJson)
        }
      }

    // GET /api/v1/ingest/sources - List configured sources
    case GET -> Root / "api" / "v1" / "ingest" / "sources" as principal =>
      for {
        sources <- ingestionService.listSources
        response <- Ok(sources.map(toSourceInfo).asJson)
      } yield response
  })

  /** 200 with the result, or 500 with it when the run failed as a whole. */
  private def resultResponse(result: org.llm4s.ragbox.ingestion.IngestionResult): IO[Response[IO]] = {
    val resp = toIngestResponse(result)
    if (resp.error.isEmpty) Ok(resp.asJson) else InternalServerError(resp.asJson)
  }

  /**
   * A request the ingestion policy refuses (400), or a run while one is in progress (409): on this
   * instance, or for a source another instance is syncing.
   */
  private val rejected: PartialFunction[Throwable, IO[Response[IO]]] = {
    case IngestionRequestRejected(reason) => BadRequest(ErrorResponse.badRequest(reason).asJson)
    case e: IngestionAlreadyRunning => Conflict(ErrorResponse("conflict", e.getMessage).asJson)
  }

  private def toIngestResponse(result: org.llm4s.ragbox.ingestion.IngestionResult): IngestResponse =
    IngestResponse(
      sourceName = result.sourceName,
      sourceType = result.sourceType,
      documentsAdded = result.documentsAdded,
      documentsUpdated = result.documentsUpdated,
      documentsDeleted = result.documentsDeleted,
      documentsUnchanged = result.documentsUnchanged,
      documentsFailed = result.documentsFailed,
      durationMs = result.duration,
      error = result.error,
      removalsHeldBack = result.removalsHeldBack,
      removalsHeldBackReason = result.removalsHeldBackReason
    )

  private def toSourceInfo(source: org.llm4s.ragbox.ingestion.SourceConfig): SourceInfo = source match {
    case dir: DirectorySourceConfig =>
      SourceInfo(
        name = dir.name,
        sourceType = "directory",
        enabled = dir.enabled,
        config = Map(
          "path" -> dir.path,
          "patterns" -> dir.patterns.mkString(","),
          "recursive" -> dir.recursive.toString
        )
      )
    case url: UrlSourceConfig =>
      SourceInfo(
        name = url.name,
        sourceType = "url",
        enabled = url.enabled,
        config = Map(
          "urls" -> url.urls.map(UrlPolicy.maskSecrets).mkString(",")
        )
      )
    case db: DatabaseSourceConfig =>
      SourceInfo(
        name = db.name,
        sourceType = "database",
        enabled = db.enabled,
        config = Map(
          "url" -> db.maskPasswords(db.url),
          "query" -> (db.query.take(50) + (if (db.query.length > 50) "..." else ""))
        )
      )
    case web: WebCrawlerSourceConfig =>
      SourceInfo(
        name = web.name,
        sourceType = "web",
        enabled = web.enabled,
        config = Map(
          "seed-urls" -> web.seedUrls.map(UrlPolicy.maskSecrets).mkString(","),
          "max-depth" -> web.maxDepth.toString,
          "max-pages" -> web.maxPages.toString
        )
      )
    case s3: S3SourceConfig =>
      SourceInfo(
        name = s3.name,
        sourceType = "s3",
        enabled = s3.enabled,
        config = Map(
          "bucket" -> s3.bucket,
          "prefix" -> s3.prefix,
          "region" -> s3.region,
          "patterns" -> s3.patterns.mkString(",")
        )
      )
  }
}
