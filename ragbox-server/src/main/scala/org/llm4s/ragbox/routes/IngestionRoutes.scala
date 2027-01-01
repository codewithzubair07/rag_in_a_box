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
import org.llm4s.ragbox.ingestion.{IngestionAlreadyRunning, IngestionRequestRejected, IngestionService, IngestionStatus, ScheduleSetting, SourceDisabled, SourceSchedule, DirectorySourceConfig, UrlSourceConfig, DatabaseSourceConfig, WebCrawlerSourceConfig, S3SourceConfig, UrlPolicy}
import org.llm4s.ragbox.model._

import java.time.Instant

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

  private object FollowUp extends Params.Validating[Boolean]("followUp")

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  private object SourceParam extends OptionalQueryParamDecoderMatcher[String]("source")

  /** Default and maximum page sizes of GET /ingest/runs. */
  val DefaultPageSize: Int = 50
  val MaxPageSize: Int = 100

  // Every ingestion endpoint is admin-only: they read server files, fetch URLs or run the configured sources.
  def routes(ingestionService: IngestionService): AuthedRoutes[Principal, IO] = Authz.adminOnlyWhen(Authz.under("/api/v1/ingest"))(AuthedRoutes.of[Principal, IO] {

    // POST /api/v1/ingest/directory - One-shot directory ingestion
    case (req @ POST -> Root / "api" / "v1" / "ingest" / "directory") as _ =>
      req.as[DirectoryIngestRequest].flatMap { body =>
        Params.withMaxRemovals(body.maxRemovals)(ingestionService.ingestDirectory(
          path = body.path,
          patterns = body.patterns.map(_.toSet).getOrElse(Set("*.md", "*.txt", "*.pdf")),
          recursive = body.recursive.getOrElse(true),
          metadata = body.metadata.getOrElse(Map.empty),
          maxRemovals = body.maxRemovals
        ).flatMap(resultResponse).recoverWith(rejected))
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

    // POST /api/v1/ingest/run/:source - Run specific source; ?maxRemovals=N approves up to N removals in this run;
    // ?followUp=true has it run later if it cannot now
    case POST -> Root / "api" / "v1" / "ingest" / "run" / sourceName :? MaxRemovals(maxRemovals) +& FollowUp(followUp) as _ =>
      Params.withValid((Params.opt(maxRemovals), Params.opt(followUp)).tupled) {
        case (Some(_), Some(true)) =>
          BadRequest(ErrorResponse.badRequest("maxRemovals approves removals for one run now: it cannot be combined with followUp").asJson)
        case (approved, followUp) =>
          ingestionService.runSource(sourceName, approved).flatMap {
            case Some(result) => resultResponse(result)
            case None => notFound(sourceName)
          }.recoverWith {
            case _: IngestionAlreadyRunning if followUp.contains(true) =>
              ingestionService.requestRun(sourceName) *>
                Accepted(IngestionAccepted(sourceName, "The source runs once more as soon as it can").asJson)
          }.recoverWith(rejected)
      }

    // POST /api/v1/ingest/run/:source/cancel - Stop the source's run, on whichever server it is
    case POST -> Root / "api" / "v1" / "ingest" / "run" / sourceName / "cancel" as principal =>
      ingestionService.cancelRun(sourceName).flatMap { asked =>
        if (asked)
          IO(logger.info(s"Ingestion of '$sourceName' to be cancelled, by ${principal.id}")) *>
            Accepted(IngestionAccepted(sourceName, "The run stops after the document it is at").asJson)
        else ingestionService.listSources.flatMap { sources =>
          if (sources.exists(_.name == sourceName)) Conflict(ErrorResponse("conflict", s"Source '$sourceName' has no run to cancel").asJson)
          else notFound(sourceName)
        }
      }

    // PUT /api/v1/ingest/sources/:source/schedule - Set the source's schedule, in place of the configured one
    case (req @ PUT -> Root / "api" / "v1" / "ingest" / "sources" / sourceName / "schedule") as principal =>
      req.as[ScheduleRequest].flatMap { body =>
        val setting = ScheduleSetting(body.schedule.trim, body.timeZone.map(_.trim).getOrElse(ingestionService.configuredTimeZone(sourceName)))
        setting.parsed.fold(
          reason => BadRequest(ErrorResponse.badRequest(reason).asJson),
          _ => changeSchedule(ingestionService, sourceName, principal, s"set to '${setting.schedule}' (${setting.timeZone})")(_.changedTo(Some(setting), _))
        )
      }

    // DELETE /api/v1/ingest/sources/:source/schedule - Go back to the configured schedule
    case DELETE -> Root / "api" / "v1" / "ingest" / "sources" / sourceName / "schedule" as principal =>
      changeSchedule(ingestionService, sourceName, principal, "set back to the configured one")(_.changedTo(None, _))

    // POST /api/v1/ingest/sources/:source/pause, /resume - Stop and go on with the source's scheduled runs
    case POST -> Root / "api" / "v1" / "ingest" / "sources" / sourceName / "pause" as principal =>
      changeSchedule(ingestionService, sourceName, principal, "paused")(_.pausedAs(true, _))
    case POST -> Root / "api" / "v1" / "ingest" / "sources" / sourceName / "resume" as principal =>
      changeSchedule(ingestionService, sourceName, principal, "resumed")(_.pausedAs(false, _))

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
          sources = sources.map(sourceInfo(status))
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
        status <- ingestionService.getStatus
        sources <- ingestionService.listSources
        response <- Ok(sources.map(sourceInfo(status)).asJson)
      } yield response
  })

  /** Change the source's schedule, and answer with the source as it is then. */
  private def changeSchedule(ingestionService: IngestionService, sourceName: String, principal: Principal, what: String)(
    f: (SourceSchedule, Instant) => SourceSchedule
  ): IO[Response[IO]] =
    ingestionService.changeSchedule(sourceName)(f).flatMap {
      case None => notFound(sourceName)
      case Some(_) =>
        IO(logger.info(s"Ingestion schedule of '$sourceName' $what, by ${principal.id}")) *>
          (ingestionService.getStatus, ingestionService.listSources).flatMapN((status, sources) =>
            Ok(sources.find(_.name == sourceName).map(sourceInfo(status)).asJson))
    }.recoverWith(rejected)

  private def notFound(sourceName: String): IO[Response[IO]] =
    NotFound(ErrorResponse.notFound(s"Source '$sourceName' not found").asJson)

  /** 200 with the result, or 500 with it when the run failed as a whole. */
  private def resultResponse(result: org.llm4s.ragbox.ingestion.IngestionResult): IO[Response[IO]] = {
    val resp = toIngestResponse(result)
    if (resp.error.isEmpty) Ok(resp.asJson) else InternalServerError(resp.asJson)
  }

  /**
   * A request the ingestion policy refuses (400), or one that cannot be done now (409): a run of a source that is
   * being run or that this instance has no room for, or a change to a disabled source.
   */
  private val rejected: PartialFunction[Throwable, IO[Response[IO]]] = {
    case IngestionRequestRejected(reason) => BadRequest(ErrorResponse.badRequest(reason).asJson)
    case e: IngestionAlreadyRunning => Conflict(ErrorResponse("conflict", e.getMessage).asJson)
    case e: SourceDisabled => Conflict(ErrorResponse("conflict", e.getMessage).asJson)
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
      removalsHeldBackReason = result.removalsHeldBackReason,
      notStarted = result.notStarted,
      cancelled = result.cancelled,
      failures = result.failures
    )

  /** The source, with what `status` says of it. */
  private def sourceInfo(status: IngestionStatus)(source: org.llm4s.ragbox.ingestion.SourceConfig): SourceInfo = {
    val state = status.sources.get(source.name)
    toSourceInfo(source).copy(
      running = state.exists(_.running),
      lastRun = state.flatMap(_.lastRun),
      schedule = for { st <- state; s <- st.schedule } yield SourceScheduleInfo(
        schedule = s.effective.schedule,
        timeZone = s.effective.timeZone,
        origin = st.scheduleOrigin,
        configured = ScheduleRequest(s.configured.schedule, Some(s.configured.timeZone)),
        paused = s.paused,
        nextRun = s.nextDue,
        waiting = s.waiting.isDefined
      ),
      documentsWaiting = state.fold(0L)(_.backlog.waiting),
      documentsFailed = state.fold(0L)(_.backlog.failed)
    )
  }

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
          "urls" -> url.urls.map(UrlPolicy.maskSecrets).mkString(","),
          "secret-query-params-configured" -> url.secretQueryParams.nonEmpty.toString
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
          "max-pages" -> web.maxPages.toString,
          "secret-query-params-configured" -> web.secretQueryParams.nonEmpty.toString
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
