package org.llm4s.ragbox.ingestion

import cats.effect.{IO, Ref, Resource, SyncIO}
import cats.effect.std.Semaphore
import cats.syntax.all._
import fs2.Stream
import org.llm4s.error.NetworkError
import org.llm4s.rag.loader.{CrawlerConfig, DirectoryLoader, UrlLoader, WebCrawlerLoader, DocumentLoader, LoadResult}
import org.llm4s.rag.loader.internal.UrlNormalizer
import org.llm4s.rag.loader.s3.S3Loader
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.model.{IngestionFailure, IngestionRun}
import org.llm4s.ragbox.registry.SourceBacklog
import org.llm4s.ragbox.service.{DocumentCheck, RAGService}
import org.slf4j.LoggerFactory
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}

import java.sql.{Connection, DriverManager, ResultSet, SQLException}
import java.time.Instant
import java.util.Properties
import scala.concurrent.duration._

/**
 * Result of an ingestion operation.
 */
final case class IngestionResult(
  sourceName: String,
  sourceType: String,
  documentsAdded: Int,
  documentsUpdated: Int,
  documentsDeleted: Int,
  documentsUnchanged: Int,
  documentsFailed: Int,
  startTime: Instant,
  endTime: Instant,
  error: Option[String] = None,
  removalsHeldBack: Int = 0, // documents kept by the removal limit, which an approval can remove
  removalsHeldBackReason: Option[String] = None, // why; also set, with 0 above, if the run cannot tell which are gone
  cancelled: Boolean = false, // through the API; `error` says so
  notStarted: Boolean = false, // `error` says why
  failures: Seq[IngestionFailure] = Seq.empty // the first of the failed documents, up to IngestionService.MaxReportedFailures
) {
  def duration: Long = endTime.toEpochMilli - startTime.toEpochMilli
  def totalProcessed: Int = documentsAdded + documentsUpdated + documentsUnchanged + documentsFailed
  def isSuccess: Boolean = error.isEmpty
}

/**
 * Overall status of ingestion.
 */
final case class IngestionStatus(
  running: Boolean,
  lastRun: Option[Instant],
  lastResults: Seq[IngestionResult],
  nextScheduledRun: Option[Instant],
  sources: Map[String, SourceStatus] = Map.empty // by name
)

/**
 * The status of one configured source.
 *
 * @param lastRun  the last run that is not in progress
 * @param schedule None if the source is disabled
 * @param backlog  which of its documents are stored, but not indexed yet
 */
final case class SourceStatus(
  running: Boolean, lastRun: Option[IngestionRun], schedule: Option[SourceSchedule], scheduleOrigin: Option[String], backlog: SourceBacklog
)

/**
 * Progress notification for one source run, published to [[IngestionService]]'s listener
 * (the server broadcasts them to WebSocket clients as `ingestion_progress`).
 *
 * @param status   `running`, `completed` or `failed`
 * @param progress 0.0 when a run starts, 1.0 when it ends
 */
final case class IngestionEvent(
  source: String,
  status: String,
  progress: Double,
  message: Option[String] = None
)

object IngestionEvent {
  def started(source: String): IngestionEvent = IngestionEvent(source, "running", 0.0)

  def finished(result: IngestionResult): IngestionEvent = result.error match {
    case Some(error) => IngestionEvent(result.sourceName, "failed", 1.0, Some(error))
    case None =>
      IngestionEvent(
        result.sourceName,
        "completed",
        1.0,
        Some(
          s"added=${result.documentsAdded}, updated=${result.documentsUpdated}, " +
            s"deleted=${result.documentsDeleted}, unchanged=${result.documentsUnchanged}, failed=${result.documentsFailed}" +
            result.removalsHeldBackReason.fold("")(reason => s". $reason")
        )
      )
  }
}

/**
 * Raised when an ingestion run is requested while another is still in progress, on this instance
 * or (for a source another instance is syncing) on another one. The ingestion routes map it to
 * 409 Conflict, with this message; startup ingestion skips the run, and the schedule tries again.
 */
final case class IngestionAlreadyRunning(message: String) extends RuntimeException(message)

object IngestionAlreadyRunning {
  /** The failure for a run refused because another run holds `sourceId`'s cluster-wide lock. */
  def elsewhere(sourceId: String): IngestionAlreadyRunning =
    IngestionAlreadyRunning(s"Source '$sourceId' is already being ingested by another run (on this or another instance)")

  /** The failure for a run refused because this instance has no more room for one. */
  def full(limit: Int): IngestionAlreadyRunning =
    IngestionAlreadyRunning(s"This instance is already ingesting as many sources at once as it may ($limit, see INGEST_MAX_CONCURRENT_RUNS)")
}

/** A change that a source does not take, because the configuration disables it. The routes map it to 409 Conflict. */
final case class SourceDisabled(source: String) extends RuntimeException(s"Source '$source' is disabled in the configuration")

/**
 * Service for managing document ingestion from configured sources.
 *
 * Every document is written through [[RAGService.upsertSourceDocument]], not `RAG.sync`. That stores the document and leaves
 * indexing it to the background, so a run ends once everything is stored; what it deletes is gone at once.
 *
 *  - '''Source-scoped sync.''' Each document is recorded in ragbox's persistent registry with
 *    the id of the source that listed it. A source's sync removes only the documents it owns and
 *    no longer lists, so syncing one source never deletes another's documents (`RAG.sync`
 *    removes every registered document the current loader did not list).
 *  - '''Survives restarts.''' Change detection uses the registry's content hashes, which are
 *    in PostgreSQL, so after a restart unchanged documents are not re-embedded, and documents
 *    deleted at the source while the server was down are removed on the next sync (llm4s's
 *    `DocumentRegistry` is in-memory).
 *  - '''Collections.''' Documents go into a collection - the default one unless the
 *    source's metadata names another - so permission-filtered queries can retrieve them.
 *
 * '''One run of a source at a time,''' on all instances together: a run holds `lock`'s cluster-wide
 * lock of its source ([[IngestionLock]]). [[runAll]] takes those that are free before it starts, and
 * reports the other sources as not started. [[runSource]] and [[ingestDirectory]] fail with
 * [[IngestionAlreadyRunning]] if theirs is not. The locks are released however the run ends, and
 * with the session if the instance dies.
 *
 * Different sources run at the same time, up to [[IngestionConfig.maxConcurrentRuns]] on an instance:
 * more sources of [[runAll]] wait for their turn, [[runSource]] fails. One-shot requests do not count.
 *
 * '''Schedules.''' `schedules` has when each source is due and which run waits to begin. [[IngestionScheduler]]
 * starts those, through [[runWaiting]].
 *
 * '''Ingestion policy.''' Directories are read only under the allowed roots
 * ([[IngestionConfig.allowedRoots]]), and the walk never follows a symlink out of the directory.
 * URLs must be http(s), on an allowed host, and resolve to public addresses ([[UrlPolicy]]).
 * The one-shot methods fail with [[IngestionRequestRejected]] when a request breaks the policy.
 *
 * '''History.''' Each run is recorded in `history`, which needs a cluster-wide `lock` to tell which runs are in progress.
 * A failure to write it is logged and changes nothing about the run. Without a history, the status is this instance's own.
 */
class IngestionService(
  ragService: RAGService,
  config: IngestionConfig,
  listener: IngestionEvent => IO[Unit] = _ => IO.unit,
  lock: IngestionLock = IngestionLock.inProcess,
  metrics: Option[AppMetrics] = None,
  history: Option[IngestionHistory] = None,
  schedules: Option[IngestionSchedules] = None
) {

  import IngestionService.{ApiDirectoryLabel, ApiUrlSource}

  private val logger = LoggerFactory.getLogger(getClass)

  private val pathPolicy = new PathPolicy(config.allowedRoots)
  private val urlPolicy = new UrlPolicy(config.policy.url)

  metrics.foreach(m => config.sources.foreach(source => m.ingestionSource(source.name)))

  private val status: Ref[IO, IngestionStatus] = Ref.unsafe(
    IngestionStatus(
      running = false,
      lastRun = None,
      lastResults = Seq.empty,
      nextScheduledRun = None
    )
  )

  // Configured sources this instance is running
  private val active: Ref[IO, Set[String]] = Ref.unsafe(Set.empty)

  private val slots: Semaphore[IO] = Semaphore.in[SyncIO, IO](config.maxConcurrentRuns.toLong).unsafeRunSync()

  /** Run `run` holding the lock of `sourceId`, or fail with [[IngestionAlreadyRunning]]. */
  private def exclusively[A](sourceId: String)(run: IO[A]): IO[A] =
    lock.tryLock(Seq(sourceId)).use { held =>
      if (held.nonEmpty) run
      else
        IO(logger.info(s"Not running ingestion: source '$sourceId' is being ingested by another run")) *>
          IO.raiseError(IngestionAlreadyRunning.elsewhere(sourceId))
    }

  /** Run `run` as one of the runs this instance may do at once, or fail with [[IngestionAlreadyRunning]]. */
  private def inSlot[A](run: IO[A]): IO[A] =
    Resource.make(slots.tryAcquire)(IO.whenA(_)(slots.release))
      .use(acquired => IO.raiseUnless(acquired)(IngestionAlreadyRunning.full(config.maxConcurrentRuns)) *> run)

  /**
   * Run ingestion from all configured sources that no other run is ingesting. At startup, not from those that are paused.
   *
   * @return the result of each enabled source, also of those not started; fails with
   *         [[IngestionAlreadyRunning]] if none could be
   */
  def runAll(trigger: IngestionTrigger = IngestionTrigger.ManualAll): IO[Seq[IngestionResult]] = {
    val paused = schedules.filter(_ => trigger == IngestionTrigger.Startup)
      .fold(IO.pure(Set.empty[String]))(_.read(config.activeSources.map(_.name)).map(_._2.filter(_.paused).map(_.source).toSet))
    paused.map(p => config.activeSources.filterNot(s => p(s.name))).flatMap { sources =>
      if (sources.isEmpty) IO.pure(Seq.empty)
      else lock.tryLock(sources.map(_.name)).use { held =>
        IO.raiseWhen(held.isEmpty)(IngestionAlreadyRunning.elsewhere(sources.head.name)) *> IO.uncancelable { poll =>
          // All at once, so that one that waits for its turn can be cancelled too
          sources.filter(s => held.contains(s.name)).toList.traverseFilter(s => begin(s, trigger).map(_.map(s.name -> _))).map(_.toMap).flatMap { begun =>
            // Started in their order
            poll(Stream.emits(sources).covary[IO].parEvalMap(config.maxConcurrentRuns) { source =>
              held.get(source.name) match {
                case Some(release) => slots.permit.surround(runSourceConfig(source, trigger, begun = begun.get(source.name))).guarantee(release)
                case None => IO.realTimeInstant.map(now =>
                  failedResult(source.name, sourceTypeOf(source), now)(IngestionAlreadyRunning.elsewhere(source.name)).copy(notStarted = true))
              }
            }.compile.toList)
              // Those whose turn had not come
              .onCancel(history.traverse_(h => begun.values.toList.traverse_(h.ended(_, IngestionHistory.RunEnd.cancelled).attempt)))
          }
        }
      }
    }
  }

  /** Record that the run of a source in [[runAll]] begins. At startup, it is also the run that is due now. */
  private def begin(source: SourceConfig, trigger: IngestionTrigger): IO[Option[Long]] = history.flatTraverse { h =>
    schedules.filter(_ => trigger == IngestionTrigger.Startup).traverse_(_.change(source.name)(_.claimed(_, config.runMissed)).void
      .handleErrorWith(e => IO(logger.warn(s"Could not tell the schedule of '${source.name}' about its run at startup: ${e.getMessage}")))) *>
      recordStart(h, source.name, sourceTypeOf(source), trigger)
  }

  /**
   * Run ingestion from a single source by name. Its result replaces the source's previous one in the status.
   *
   * @param maxRemovals an administrator's approval for this run: it may remove up to this many documents,
   *                    in place of the source's removal limit; if there are more, it removes none
   * @return None if there is no such source; fails with [[IngestionAlreadyRunning]] if a run of the source is
   *         already in progress, or this instance has no room for one more
   */
  def runSource(sourceName: String, maxRemovals: Option[Int] = None): IO[Option[IngestionResult]] =
    config.sources.find(_.name == sourceName).traverse { source =>
      inSlot(exclusively(source.name)(runSourceConfig(source, IngestionTrigger.Manual, maxRemovals)))
    }

  /**
   * Begin the run of `sourceName` that waits. None if none does any more, or it cannot begin here now: it goes on waiting.
   */
  def runWaiting(sourceName: String, trigger: IngestionTrigger): IO[Option[IngestionResult]] =
    (config.activeSources.find(_.name == sourceName), history).tupled.fold(IO.none[IngestionResult]) { case (source, h) =>
      val run = inSlot(lock.tryLock(Seq(source.name)).use { held =>
        IO.uncancelable { poll =>
          (if (held.isEmpty) IO.none else h.startedWaiting(source.name, sourceTypeOf(source), trigger)).flatMap(_.traverse { id =>
            // Cancelled before the run could see to its own end
            poll(runSourceConfig(source, trigger, begun = Some(id))).onCancel(h.ended(id, IngestionHistory.RunEnd.cancelled).attempt.void)
          })
        }
      }).recover { case _: IngestionAlreadyRunning => None }
      active.get.map(_(source.name)).ifM(IO.none, run)
    }

  /** The time zone of a schedule for `sourceName` that names none. */
  def configuredTimeZone(sourceName: String): String = config.scheduleOf(sourceName).timeZone

  /** Have the source run once more as soon as it can. Many requests before that run begins lead to one. */
  def requestRun(sourceName: String): IO[Unit] = changeSchedule(sourceName)((s, _) => s.requested).void

  /**
   * Change the schedule of a source, on every instance. Fails with [[SourceDisabled]] if the source is not enabled.
   * None if there is no such source.
   */
  def changeSchedule(sourceName: String)(f: (SourceSchedule, Instant) => SourceSchedule): IO[Option[SourceSchedule]] =
    (config.sources.find(_.name == sourceName), schedules).tupled.traverse { case (source, s) =>
      IO.raiseUnless(config.activeSources.contains(source))(SourceDisabled(sourceName)) *> s.change(sourceName)(f)
    }

  /** Take over the schedules of the configuration. A source whose schedule has not changed keeps its next due time. */
  def registerSchedules: IO[Unit] = schedules.traverse_ { s =>
    config.activeSources.traverse_ { source =>
      s.change(source.name)(_.configuredAs(config.scheduleOf(source.name), _)).flatMap { state =>
        val notes = Option.when(state.changed.isDefined)(", set through the API") ++ Option.when(state.paused)(", paused")
        IO(logger.info(s"Ingestion schedule of '${source.name}': ${state.effective.parsed.fold(identity, _.describe)}${notes.mkString}, " +
          s"next run: ${state.nextDue.getOrElse("none")}"))
      }
    }
  }

  /** Stop the run of a source, configured or not, on whichever instance it is. False if there is none. */
  def cancelRun(sourceName: String): IO[Boolean] = history.fold(IO.pure(false))(_.requestCancel(sourceName))

  /**
   * Run ingestion from a specific source configuration.
   */
  private def runSourceConfig(
    source: SourceConfig,
    trigger: IngestionTrigger,
    maxRemovals: Option[Int] = None,
    begun: Option[Long] = None
  ): IO[IngestionResult] =
    IO.realTimeInstant.flatMap { startTime =>
      val run = source match {
        case dir: DirectorySourceConfig =>
          directoryLoader(dir).flatMap(syncSource(
            dir.name, dir.name, "directory", _, removeUnlisted = true, startTime,
            removalLimit = dir.removalLimit, maxRemovals = maxRemovals
          ))
        case url: UrlSourceConfig =>
          urlSourceLoader(url).flatMap(syncSource(
            url.name, url.name, "url", _, removeUnlisted = false, startTime, secrets = SecretQueryParams(url.secretQueryParams)
          ))
        case db: DatabaseSourceConfig =>
          runDatabaseIngestion(db, startTime)
        case web: WebCrawlerSourceConfig =>
          webLoader(web).flatMap(
            syncSource(
              web.name, web.name, "web", _, removeUnlisted = true, startTime, maxResults = Some(web.maxPages),
              secrets = SecretQueryParams(web.secretQueryParams), removalLimit = web.removalLimit, maxRemovals = maxRemovals
            )
          )
        case s3: S3SourceConfig =>
          syncSource(
            s3.name, s3.name, "s3", IngestionService.s3Loader(s3), removeUnlisted = true, startTime,
            removalLimit = s3.removalLimit, maxRemovals = maxRemovals
          )
      }
      Resource.make(active.update(_ + source.name))(_ => active.update(_ - source.name)).surround(
        reporting(source.name, source.name)(recorded(source.name, sourceTypeOf(source), trigger, begun = begun)(
          run.handleError(failedResult(source.name, sourceTypeOf(source), startTime))
        ))
      ).flatTap(result => IO.realTimeInstant.flatMap(now => status.update(s => s.copy(
        lastRun = Some(now),
        lastResults = config.sources.flatMap(other => if (other.name == source.name) Some(result) else s.lastResults.find(_.sourceName == other.name))
      ))))
    }

  /**
   * Record `run` in the history: its start, if its lock is held, and how it ended. What cannot be written is logged.
   * If that was the start, the whole run is written at its end. If it was the end, the run is shown as interrupted.
   * A run whose start is recorded stops when [[cancelRun]] asks for it.
   *
   * @param begun the run's id, if its start is recorded already
   */
  private def recorded(sourceId: String, sourceType: String, trigger: IngestionTrigger, locked: Boolean = true, begun: Option[Long] = None)(
    run: IO[IngestionResult]
  ): IO[IngestionResult] =
    history.fold(run) { h =>
      // The end must follow the start, also when the run is cancelled in between
      IO.uncancelable { poll =>
        for {
          began <- IO.monotonic
          id <-
            if (begun.isDefined || !locked) IO.pure(begun)
            else recordStart(h, sourceId, sourceType, trigger)
          result <- poll(id.fold(run)(cancellable(h, _, sourceId, sourceType)(run))).guaranteeCase { outcome =>
            for {
              end <- outcome match {
                case cats.effect.Outcome.Succeeded(result) => result.map(IngestionHistory.RunEnd.of(sourceId, _))
                case cats.effect.Outcome.Errored(e) => IO.pure(IngestionHistory.RunEnd.failed(sourceId, e.getMessage))
                case cats.effect.Outcome.Canceled() => IO.pure(IngestionHistory.RunEnd.cancelled)
              }
              now <- IO.monotonic
              write = id.fold(h.add(sourceId, sourceType, trigger, now - began, end))(h.ended(_, end))
              // Once more, as the first can fail on a connection that broke during the run
              _ <- write.handleErrorWith(_ => IO.sleep(1.second) *> write).handleErrorWith(notRecorded(sourceId, s"ended (${end.state})"))
            } yield ()
          }
        } yield result
      }
    }

  private def recordStart(h: IngestionHistory, sourceId: String, sourceType: String, trigger: IngestionTrigger): IO[Option[Long]] =
    h.started(sourceId, sourceType, trigger).map(Option(_)).handleErrorWith(notRecorded(sourceId, "started")(_).as(None))

  private def notRecorded(sourceId: String, what: String)(e: Throwable): IO[Unit] =
    IO(logger.warn(s"Could not write to the ingestion history that the run of '$sourceId' $what: ${e.getMessage}"))

  /** `run`, stopped once the history has a request for it; its result then says so. */
  private def cancellable(h: IngestionHistory, id: Long, sourceId: String, sourceType: String)(run: IO[IngestionResult]): IO[IngestionResult] = {
    val asked = h.cancelRequested(id).handleError(_ => false)
    val requested = (IO.sleep(IngestionService.CancelCheckEvery) *> asked).iterateUntil(identity)
    // It can have been asked for while the run waited for its turn
    val unlessCancelled = asked.ifM(IO.pure(Left(true)), IO.race(requested, run))
    IO.realTimeInstant.flatMap(startTime => unlessCancelled.map(_.left.map(_ =>
      failedResult(sourceId, sourceType, startTime)(new RuntimeException("The run was cancelled by an administrator")).copy(cancelled = true)
    ).merge))
  }

  /**
   * Publish start/finish events around a source run, and record it in the metrics as `label`: the
   * configured source's name or a fixed one, never what a request names. Neither a failing listener
   * nor a metric fails ingestion.
   */
  private def reporting(sourceName: String, label: String)(run: IO[IngestionResult]): IO[IngestionResult] = {
    def publish(event: IngestionEvent): IO[Unit] =
      listener(event).handleError(e => logger.warn(s"Ingestion listener failed: ${e.getMessage}"))
    publish(IngestionEvent.started(sourceName)) *> IO.monotonic.flatMap { started =>
      def ended(outcome: AppMetrics.Outcome, result: Option[IngestionResult] = None): IO[Unit] =
        IO.monotonic.flatMap(now => metrics.traverse_(_.ingestionEnded(label, outcome, now - started, result)))
      run.guaranteeCase {
        case cats.effect.Outcome.Succeeded(result) => result.flatMap { r =>
          ended(if (r.isSuccess) AppMetrics.Outcome.Ok else if (r.cancelled) AppMetrics.Outcome.Cancelled else AppMetrics.Outcome.Error, Some(r)) *> publish(IngestionEvent.finished(r))
        }
        case cats.effect.Outcome.Errored(e) =>
          // A request the policy refuses is not a run
          IO.unlessA(e.isInstanceOf[IngestionRequestRejected])(ended(AppMetrics.Outcome.Error)) *>
            publish(IngestionEvent(sourceName, "failed", 1.0, Option(e.getMessage)))
        case cats.effect.Outcome.Canceled() =>
          ended(AppMetrics.Outcome.Cancelled) *> publish(IngestionEvent(sourceName, "failed", 1.0, Some("cancelled")))
      }
    }
  }

  private def sourceTypeOf(source: SourceConfig): String = source match {
    case _: DirectorySourceConfig => "directory"
    case _: UrlSourceConfig => "url"
    case _: DatabaseSourceConfig => "database"
    case _: WebCrawlerSourceConfig => "web"
    case _: S3SourceConfig => "s3"
  }

  /**
   * A loader for the directory at `path`, if the policy allows it: under an allowed root, with
   * valid patterns. Fails with [[IngestionRequestRejected]] otherwise. llm4s's `DirectoryLoader`
   * stays inside the directory: it follows a symlink only when its target is inside it too.
   */
  private def confinedDirectoryLoader(
    path: String,
    patterns: Set[String],
    recursive: Boolean,
    metadata: Map[String, String],
    maxDepth: Int
  ): IO[DirectoryLoader] =
    IO.blocking {
      for {
        extensions <- PathPolicy.checkPatterns(patterns)
        allowed <- pathPolicy.checkDirectory(path)
      } yield DirectoryLoader(allowed.path, extensions, recursive, metadata, maxDepth)
    }.flatMap(_.fold(reason => IO.raiseError(IngestionRequestRejected(reason)), loader => IO.pure(loader)))

  private def directoryLoader(config: DirectorySourceConfig): IO[DocumentLoader] =
    confinedDirectoryLoader(
      config.path,
      config.patterns,
      config.recursive,
      config.metadata + ("source" -> config.name),
      config.maxDepth
    )

  /** Check each URL against the policy: the allowed ones, and a failure for each refused one. */
  private def partitionUrls(urls: Seq[String]): IO[(Seq[String], Seq[(String, String)])] =
    IO.blocking {
      urls.partitionMap(url => urlPolicy.check(url).left.map(url -> _).map(_ => url)).swap
    }

  private def refusals(refused: Seq[(String, String)], documentIds: Boolean): DocumentLoader =
    FixedResultsLoader(refused.map { case (url, reason) =>
      val error = NetworkError(s"Refused by ingestion policy: $reason", None, "ingestion-policy")
      // Naming the document keeps its previously ingested version
      if (documentIds) LoadResult.failure(url, error, documentId = url) else LoadResult.failure(url, error)
    })

  /** The configured URLs the policy allows; each refused one is reported as a failure. */
  private def urlSourceLoader(config: UrlSourceConfig): IO[DocumentLoader] =
    partitionUrls(config.urls).map { case (allowed, refused) =>
      UrlLoader(urls = allowed, metadata = config.metadata + ("source" -> config.name), urlPolicy = urlPolicy) ++
        refusals(refused, documentIds = true)
    }

  /**
   * Crawls websites from the seed URLs the policy allows; sync is incremental by URL and content
   * hash. The crawler asks the policy for every page, redirect and robots.txt it fetches; a page
   * the policy refuses is skipped (and so removed if previously ingested), not a failed read.
   */
  private def webLoader(config: WebCrawlerSourceConfig): IO[DocumentLoader] =
    partitionUrls(config.seedUrls).flatMap { case (allowed, refused) =>
      if (allowed.isEmpty)
        IO.raiseError(IngestionRequestRejected(
          refused.headOption.fold("No seed URLs configured")(r => s"Seed URL refused by ingestion policy: ${r._2}")
        ))
      else
        IO.pure(MappedLoader(crawler(config, allowed), skipRefused) ++ refusals(refused, documentIds = false))
    }

  private def skipRefused(result: LoadResult): LoadResult = result match {
    case LoadResult.Failure(url, error, _, _) if UrlPolicy.refused(result) => LoadResult.skipped(url, error.message)
    case other => other
  }

  private[ingestion] def crawler(config: WebCrawlerSourceConfig, seedUrls: Seq[String]): DocumentLoader =
    WebCrawlerLoader(
      seedUrls = seedUrls,
      config = CrawlerConfig(
        maxDepth = config.maxDepth,
        maxPages = config.maxPages,
        followPatterns = config.followPatterns,
        excludePatterns = config.excludePatterns,
        respectRobotsTxt = config.respectRobotsTxt,
        delay = config.delayMs.millis,
        timeout = config.timeoutMs.millis,
        // A full queue silently drops links. At this size it holds enough pages to reach maxPages, which syncSource detects
        maxQueueSize = config.maxPages,
        sameDomainOnly = config.sameDomainOnly,
        urlPolicy = urlPolicy
      ),
      metadata = config.metadata + ("source" -> config.name)
    )

  /**
   * Run database ingestion.
   *
   * Fetches rows from a SQL query and upserts each row as a document with id
   * `<source name>:<id column>`. Unchanged rows are not re-embedded. Rows no longer returned by
   * the query are not removed.
   *
   * The query runs in one transaction, open until its last row is ingested. It is committed then,
   * so a query that also writes (`UPDATE ... RETURNING`) takes effect, and rolled back if the run
   * fails or is cancelled, so that such a query finds the same rows again on the next run.
   */
  private def runDatabaseIngestion(
    config: DatabaseSourceConfig,
    startTime: Instant
  ): IO[IngestionResult] = {
    val rows: Resource[IO, (Connection, ResultSet)] =
      for {
        conn <- Resource.fromAutoCloseable(IO.blocking {
          // Load JDBC driver (PostgreSQL is bundled, others need to be on classpath)
          // and stop it logging the URLs it cannot parse, with their passwords: the error quotes them too
          Seq("org.postgresql.Driver", "org.postgresql.util.PGPropertyUtil").foreach { name =>
            Class.forName(name)
            java.util.logging.Logger.getLogger(name).setLevel(java.util.logging.Level.OFF)
          }
          val props = new Properties()
          if (config.user.nonEmpty) props.setProperty("user", config.user)
          if (config.password.nonEmpty) props.setProperty("password", config.password)
          DriverManager.getConnection(config.url, props)
        }.adaptError { case e =>
          // Without `e` as the cause, which would take the password to any log of the stack trace
          new SQLException(config.maskPasswords(String.valueOf(e.getMessage)))
        })
        // Does nothing after a commit
        _ <- Resource.make(IO.blocking(conn.setAutoCommit(false)))(_ => IO.blocking(conn.rollback()).attempt.void)
        stmt <- Resource.fromAutoCloseable(IO.blocking(conn.prepareStatement(config.query)))
        _ <- Resource.eval(IO.blocking(stmt.setFetchSize(IngestionService.DatabaseFetchSize)))
        rs <- Resource.fromAutoCloseable(IO.blocking(stmt.executeQuery()))
      } yield (conn, rs)

    // Rows are ingested as they are read, a batch at a time. The PostgreSQL driver reads in batches
    // only with auto-commit off and a fetch size set; otherwise it holds the whole result in memory.
    rows.use { case (conn, rs) =>
      def loop(state: SyncState): IO[SyncState] =
        IO.blocking {
          if (rs.next()) Some((Option(rs.getString(config.idColumn)), Option(rs.getString(config.contentColumn))))
          else None
        }.flatMap {
          case None => IO.pure(state)
          case Some((Some(docId), Some(content))) if content.nonEmpty =>
            val metadata = config.metadata +
              ("source" -> config.name) +
              ("source_type" -> "database") +
              ("db_id" -> docId)
            val id = s"${config.name}:$docId"
            ragService.upsertSourceDocument(config.name, id, content, metadata).attempt.flatMap {
              case Right(response) => loop(state.record(response.action))
              case Left(e) => recordFailure(config.name, state, id, String.valueOf(e.getMessage)).flatMap(loop)
            }
          case Some((docId, _)) =>
            recordFailure(config.name, state, s"${config.name}:${docId.mkString}", "the row has no id or no content").flatMap(loop)
        }
      loop(SyncState()) <* IO.blocking(conn.commit())
    }.map(_.toResult(config.name, "database", startTime, deleted = 0))
  }

  /**
   * Sync one source: upsert every document its loader lists and, with `removeUnlisted`, remove
   * the documents the source owns that it no longer lists.
   *
   * Like `RAG.sync`, removal never deletes what could still exist: a listing failure fails the
   * run and removes nothing; a document listed but unreadable keeps its indexed version; and a
   * read failure that does not name its document (unless the page is gone), or a loader that may have stopped at its limit,
   * skips removal for the run. So does a run that would remove more than `removalLimit` or `maxRemovals`
   * allows: a listing can succeed and still be empty or much too short.
   *
   * @param sourceId the owner recorded for the documents; removal only considers its documents
   * @param loader   read once, then closed (an S3 loader holds a client)
   * @param maxResults how many results of any kind, skipped pages included, the loader stops after without saying so
   * @param secrets  query parameters to leave out of ids and metadata. The source's documents whose id has them are
   *                 removed once the document that replaces them is stored
   * @param removalLimit when to hold back removals; None for no limit
   * @param maxRemovals  the most documents this run may remove, in place of `removalLimit`
   */
  private[ingestion] def syncSource(
    sourceId: String,
    sourceName: String,
    sourceType: String,
    loader: DocumentLoader,
    removeUnlisted: Boolean,
    startTime: Instant,
    maxResults: Option[Int] = None,
    secrets: SecretQueryParams = SecretQueryParams(Seq.empty),
    removalLimit: Option[RemovalLimit] = None,
    maxRemovals: Option[Int] = None
  ): IO[IngestionResult] =
    (for {
      // Counted before the run: the documents it adds must not raise what it may remove
      ownedBefore <- if (removeUnlisted) ragService.listSourceDocumentIds(sourceId).map(_.size) else IO.pure(0)
      results <- IO.blocking(loader.load().map(secrets.strip))
      resultCount <- IO.ref(0)
      previousOwner <- IO.ref(Option.empty[String]) // of the document that is being stored
      state <- {
        def loop(state: SyncState): IO[SyncState] =
          IO.blocking(Option.when(results.hasNext)(results.next())).flatTap(_.traverse_(_ => resultCount.update(_ + 1))).flatMap {
            case None => IO.pure(state)
            case Some(LoadResult.Success(doc)) if doc.content.trim.isEmpty => loop(state)
            case Some(LoadResult.Success(doc)) =>
              ragService.upsertSourceDocument(
                sourceId, doc.id, doc.content, doc.metadata,
                outdated = _.values.exists(value => secrets.strip(value) != value),
                check = existing => previousOwner.set(existing.flatMap(_.sourceId))
              ).attempt.flatMap {
                case Right(response) => previousOwner.get.flatMap(owner => loop(state.seen(doc.id).stored(doc.id).ownedBefore(owner).record(response.action)))
                // Not ingested, but still at the source: keep its previous version
                case Left(e) => recordFailure(sourceName, state.seen(doc.id), doc.id, String.valueOf(e.getMessage)).flatMap(loop)
              }
            case Some(failure: LoadResult.Failure) =>
              val listed = failure.documentId match {
                case Some(id) => state.seen(id)
                case None if UrlPolicy.answeredGone(failure) => state.copy(goneUrls = state.goneUrls + failure.source)
                case None => state.copy(unnamedFailures = state.unnamedFailures + 1)
              }
              recordFailure(sourceName, listed, failure.source, failure.error.message).flatMap(loop)
            case Some(LoadResult.Unchanged(_, documentId)) => loop(state.seen(documentId).record("unchanged"))
            case Some(_: LoadResult.Skipped) => loop(state)
            case Some(LoadResult.ListingFailure(source, error)) =>
              IO.raiseError(new RuntimeException(s"Could not list $source: ${error.message}"))
          }
        loop(SyncState())
      }
      _ <- warnOfSharing(sourceId, sourceName, state.previousOwners)
      count <- resultCount.get
      replaced <-
        if (secrets.names.isEmpty) IO.pure(0)
        else ownedIds(sourceId) { id =>
          val replacement = secrets.strip(id)
          replacement != id && state.storedIds.contains(replacement)
        }.flatMap(removeOwned(sourceId, _))
      unlisted <- if (removeUnlisted) ownedIds(sourceId)(id => !state.seenIds.contains(id)) else IO.pure(Nil)
      unnamedFailures <- notGone(state.goneUrls, unlisted, secrets).map(_ + state.unnamedFailures)
      // Why unlisted documents may still exist. Approving their removal cannot help then
      incomplete =
        if (!removeUnlisted) None
        else if (maxResults.exists(count >= _))
          Some(s"the crawl reached its limit of ${maxResults.mkString} pages (max-pages), so any unlisted document could be a page beyond it")
        else Option.when(unnamedFailures > 0)(
          s"$unnamedFailures read failure(s) do not name their document, so any unlisted document could be one of them"
        )
      _ <- incomplete.traverse_(why => IO(logger.warn(s"$sourceName: not removing unlisted documents: $why")))
      removable = if (incomplete.isEmpty) unlisted else Nil
      heldBack = heldBackReason(removable.size, ownedBefore, state.seenIds.isEmpty, removalLimit, maxRemovals)
      deleted <- heldBack.fold(removeOwned(sourceId, removable))(reason => IO(logger.warn(s"$sourceName: $reason")).as(0))
    } yield state.toResult(sourceName, sourceType, startTime, replaced + deleted).copy(
      removalsHeldBack = heldBack.fold(0)(_ => removable.size),
      removalsHeldBackReason = heldBack.orElse(incomplete.filter(_ => unlisted.nonEmpty).map(why =>
        s"Removed nothing: ${unlisted.size} document(s) are not listed, but $why"))
    )).guarantee(IO.blocking(loader.close()))

  /**
   * How many of `unlisted` a crawl may have taken for gone although they exist. The crawler gives `/page`, `/page/` and
   * `/page?v=1` one id and fetches only the first it finds. So if a document was indexed from another of these URLs than
   * the one that answered 404 or 410, that URL is asked too.
   */
  private def notGone(goneUrls: Set[String], unlisted: List[String], secrets: SecretQueryParams): IO[Int] = {
    val ids = goneUrls.map(UrlNormalizer.normalize(_)).intersect(unlisted.toSet)
    if (ids.isEmpty) IO.pure(0)
    else ragService.getDocumentEntries(ids.toSeq).flatMap { entries =>
      val others = entries.flatMap(_.metadata.get("url")).filterNot(goneUrls)
      // The stored URL may lack the secret it needs
      if (secrets.names.nonEmpty) IO.pure(others.size)
      else IO.blocking(UrlLoader(urls = others, urlPolicy = urlPolicy).load().count {
        case failure: LoadResult.Failure => !UrlPolicy.answeredGone(failure)
        case _ => true
      })
    }
  }

  /** Sources that share documents take them from each other on every run. */
  private def warnOfSharing(sourceId: String, sourceName: String, previousOwners: Map[String, Int]): IO[Unit] = {
    val others = config.activeSources.map(_.name).filter(_ != sourceId).flatMap(name => previousOwners.get(name).map(count => s"$count of '$name'"))
    IO.whenA(others.nonEmpty)(IO(logger.warn(
      s"$sourceName: this run took over documents of other configured sources (${others.mkString(", ")}). Sources should not share documents: " +
        "if their collections differ, each run moves the documents and embeds them again"
    )))
  }

  /** Why a run may not remove `unlisted` of the `owned` documents its source had; None when it may. */
  private def heldBackReason(
    unlisted: Int,
    owned: Int,
    emptyListing: Boolean,
    limit: Option[RemovalLimit],
    maxRemovals: Option[Int]
  ): Option[String] =
    if (unlisted == 0) None
    else
      maxRemovals match {
        case Some(max) => RemovalLimit.overApproved(unlisted, max)
        case None =>
          limit.flatMap { l =>
            if (emptyListing) Some(s"Removed nothing: the source listed no documents, and has $unlisted in the index")
            else
              Option.when(unlisted >= l.min && unlisted * 100L > l.percent.toLong * owned)(
                s"Removed nothing: the source no longer lists $unlisted of its $owned documents, more than its limit of ${l.percent}%"
              )
          }
      }

  /**
   * Count a document that was not ingested, and say why: in the log up to [[IngestionService.MaxLoggedFailures]] times a
   * run, and in its result up to [[IngestionService.MaxReportedFailures]] times.
   */
  private def recordFailure(sourceName: String, state: SyncState, id: String, reason: String): IO[SyncState] = {
    lazy val failure = IngestionFailure(UrlPolicy.maskError(id, id), UrlPolicy.maskError(id, reason))
    IO {
      if (state.failed < IngestionService.MaxLoggedFailures)
        logger.warn(s"$sourceName: could not ingest '${failure.document}': ${failure.error}")
      else if (state.failed == IngestionService.MaxLoggedFailures)
        logger.warn(s"$sourceName: more than ${IngestionService.MaxLoggedFailures} documents failed; the others are only counted")
    }.as(state.fail(failure))
  }

  /** The documents `sourceId` owns whose id `select` selects. */
  private def ownedIds(sourceId: String)(select: String => Boolean): IO[List[String]] =
    ragService.listSourceDocumentIds(sourceId).map(_.filter(select).toList)

  /** Delete those of `ids` that `sourceId` owns; returns how many were deleted. */
  private def removeOwned(sourceId: String, ids: List[String]): IO[Int] =
    ids.traverse { id =>
      ragService.deleteDocument(id, DocumentCheck.ownedBy(sourceId)).attempt.flatTap {
        case Left(e) =>
          IO(logger.warn(
            s"$sourceId: failed to remove '${UrlPolicy.maskError(id, id)}': ${UrlPolicy.maskError(id, String.valueOf(e.getMessage))}"
          ))
        case Right(_) => IO.unit
      }
    }.map(_.count(_.isRight))

  /**
   * Ingest a single directory (one-shot, not using config).
   *
   * The source ID is `api:directory:` followed by the normalised absolute path. Equivalent
   * paths share a sync history, so each run removes missing files owned by that source, up to the
   * default removal limit or `maxRemovals` (see [[runSource]]).
   * Fails with [[IngestionAlreadyRunning]] while another instance or this one is ingesting
   * the same source. Configured sources can run concurrently.
   */
  def ingestDirectory(
    path: String,
    patterns: Set[String] = Set("*.md", "*.txt", "*.pdf"),
    recursive: Boolean = true,
    metadata: Map[String, String] = Map.empty,
    maxRemovals: Option[Int] = None
  ): IO[IngestionResult] =
    IO.realTimeInstant.flatMap { startTime =>
      confinedDirectoryLoader(path, patterns, recursive, metadata + ("source" -> "api"), maxDepth = 10).attempt.flatMap {
        case Left(error) => reporting(path, ApiDirectoryLabel)(IO.raiseError(error))
        case Right(loader) =>
          val sourceId = s"api:directory:${loader.path.toAbsolutePath.normalize}"
          exclusively(sourceId) {
            reporting(path, ApiDirectoryLabel) {
              recorded(sourceId, "directory", IngestionTrigger.Manual)(
                syncSource(
                  sourceId, path, "directory", loader, removeUnlisted = true, startTime,
                  removalLimit = Some(RemovalLimit()), maxRemovals = maxRemovals
                )
              )
            }
          }
      }
    }

  /**
   * Ingest URLs (one-shot). Unchanged pages are not re-embedded; nothing is removed. Not
   * coordinated with other runs: it only upserts, so overlapping URL ingests are harmless. Without a
   * lock nobody could tell whether it is still running, so the history has it only once it ended.
   */
  def ingestUrls(
    urls: Seq[String],
    metadata: Map[String, String] = Map.empty
  ): IO[IngestionResult] =
    IO.realTimeInstant.flatMap { startTime =>
      for {
        _ <- IO.raiseWhen(urls.isEmpty)(IngestionRequestRejected("At least one URL is required"))
        checked <- partitionUrls(urls)
        _ <- checked._2.headOption.traverse_ { case (url, reason) =>
          IO.raiseError(IngestionRequestRejected(s"URL '${UrlPolicy.maskSecrets(url).take(UrlPolicy.MaxUrlLength)}' refused: $reason"))
        }
        loader = UrlLoader(urls = urls, metadata = metadata + ("source" -> "api"), urlPolicy = urlPolicy)
        result <- reporting("url-ingest", ApiUrlSource)(recorded(ApiUrlSource, "url", IngestionTrigger.Manual, locked = false)(
          syncSource(ApiUrlSource, "url-ingest", "url", loader, removeUnlisted = false, startTime)
        ))
      } yield result
    }

  /** The result of a source run that failed as a whole. */
  private def failedResult(sourceName: String, sourceType: String, startTime: Instant)(e: Throwable): IngestionResult =
    IngestionResult(
      sourceName = sourceName,
      sourceType = sourceType,
      documentsAdded = 0,
      documentsUpdated = 0,
      documentsDeleted = 0,
      documentsUnchanged = 0,
      documentsFailed = 0,
      startTime = startTime,
      endTime = Instant.now(),
      error = Some(e.getMessage)
    )

  /** Progress of one source run: per-document outcomes and the ids the source listed. */
  private final case class SyncState(
    added: Int = 0,
    updated: Int = 0,
    unchanged: Int = 0,
    failed: Int = 0,
    failures: Vector[IngestionFailure] = Vector.empty, // the first of them
    seenIds: Set[String] = Set.empty,
    storedIds: Set[String] = Set.empty,
    unnamedFailures: Int = 0,
    goneUrls: Set[String] = Set.empty, // answered 404 or 410
    previousOwners: Map[String, Int] = Map.empty // how many of the stored documents each source owned before
  ) {
    def seen(id: String): SyncState = copy(seenIds = seenIds + id)

    def stored(id: String): SyncState = copy(storedIds = storedIds + id)

    def ownedBefore(owner: Option[String]): SyncState =
      owner.fold(this)(o => copy(previousOwners = previousOwners.updated(o, previousOwners.getOrElse(o, 0) + 1)))

    def record(action: String): SyncState = action match {
      case "updated" => copy(updated = updated + 1)
      case "unchanged" => copy(unchanged = unchanged + 1)
      case _ => copy(added = added + 1)
    }

    def fail(failure: => IngestionFailure): SyncState =
      copy(failed = failed + 1, failures = if (failures.size < IngestionService.MaxReportedFailures) failures :+ failure else failures)

    def toResult(sourceName: String, sourceType: String, startTime: Instant, deleted: Int): IngestionResult =
      IngestionResult(
        sourceName = sourceName,
        sourceType = sourceType,
        documentsAdded = added,
        documentsUpdated = updated,
        documentsDeleted = deleted,
        documentsUnchanged = unchanged,
        documentsFailed = failed,
        startTime = startTime,
        endTime = Instant.now(),
        failures = failures
      )
  }

  /**
   * What each configured source does and did, and when it is due: on any instance, from the history and the schedules.
   * Without a history, what this instance ran.
   */
  def getStatus: IO[IngestionStatus] = {
    val names = config.sources.map(_.name)
    for {
      planned <- schedules.fold(IO.pure(Seq.empty[SourceSchedule]))(_.read(config.activeSources.map(_.name)).map(_._2))
      own <- status.get
      // In this order, a run that is no longer in progress has its result
      running <- history.fold(active.get)(_.running(names))
      runs <- history.traverse(_.latest(names))
      backlogs <- ragService.getDocumentRegistry.backlogBySource()
    } yield IngestionStatus(
      running = running.nonEmpty,
      lastRun = runs.fold(own.lastRun)(_.flatMap(_.endedAt).maxOption),
      lastResults = runs.fold(own.lastResults)(_.map(toResult)),
      nextScheduledRun = planned.flatMap(_.nextDue).minOption,
      sources = names.map { name =>
        val schedule = planned.find(_.source == name)
        name -> SourceStatus(running(name), runs.flatMap(_.find(_.source == name)), schedule, schedule.flatMap(originOf), backlogs.getOrElse(name, SourceBacklog(0, 0)))
      }.toMap
    )
  }

  /** Where the schedule that applies comes from; None if the source has none. */
  private def originOf(schedule: SourceSchedule): Option[String] =
    if (schedule.changed.isDefined) Some("api")
    else if (config.sourceSchedules.get(schedule.source).exists(_.schedule.isDefined)) Some("source")
    else config.schedule.map(_ => "default")

  private def toResult(run: IngestionRun): IngestionResult = IngestionResult(
    sourceName = run.source,
    sourceType = run.sourceType,
    documentsAdded = run.documentsAdded.getOrElse(0),
    documentsUpdated = run.documentsUpdated.getOrElse(0),
    documentsDeleted = run.documentsDeleted.getOrElse(0),
    documentsUnchanged = run.documentsUnchanged.getOrElse(0),
    documentsFailed = run.documentsFailed.getOrElse(0),
    startTime = run.startedAt,
    endTime = run.endedAt.getOrElse(run.startedAt),
    error = run.error,
    removalsHeldBack = run.removalsHeldBack.getOrElse(0),
    removalsHeldBackReason = run.removalsHeldBackReason,
    cancelled = run.state == IngestionRun.Cancelled,
    failures = run.failures
  )

  /** A page of the history, of one source (configured or not) or all, newest first, and how many runs there are. */
  def listRuns(source: Option[String], limit: Int, offset: Int): IO[(Seq[IngestionRun], Int)] =
    history.fold(IO.pure((Seq.empty[IngestionRun], 0)))(_.list(source, limit, offset))

  /** Read what the metrics show of the last success of each source, whichever instance ran it, and whether it is paused. */
  def refreshMetrics: IO[Unit] =
    (metrics, schedules).tupled.traverse_ { case (m, s) =>
      s.read(config.activeSources.map(_.name)).flatMap(_._2.traverse_(p => m.ingestionPaused(p.source, p.paused)))
        .handleErrorWith(e => IO(logger.warn(s"Could not read the ingestion schedules for the metrics, keeping the last values: ${e.getMessage}")))
    } *> (metrics, history).tupled.traverse_ { case (m, h) =>
      h.latest(config.sources.map(_.name), succeeded = true).flatMap(_.traverse_ { run =>
        m.ingestionSucceeded(run.source, run.endedAt.getOrElse(run.startedAt), run.removalsHeldBack.getOrElse(0))
      }).handleErrorWith(e => IO(logger.warn(s"Could not read the ingestion history for the metrics, keeping the last values: ${e.getMessage}")))
    }

  /**
   * List configured sources.
   */
  def listSources: IO[Seq[SourceConfig]] = IO.pure(config.sources)
}

object IngestionService {

  // No configured source can have these names: AppConfig.validate reserves `api:`
  private val ApiUrlSource = "api:url"
  private val ApiDirectoryLabel = "api:directory"

  /** Failed documents one run of a source logs: a dead embedding service fails every document of it. */
  private[ingestion] val MaxLoggedFailures = 100

  /** Failed documents the result of a run names. Few, as the history keeps them for each run and returns many runs at once. */
  private[ingestion] val MaxReportedFailures = 10

  /** How soon a run notices that it is to be cancelled. */
  private val CancelCheckEvery = 2.seconds

  /** Rows of a database source held in memory at a time. */
  private val DatabaseFetchSize = 500

  def apply(
    ragService: RAGService,
    config: IngestionConfig,
    listener: IngestionEvent => IO[Unit] = _ => IO.unit,
    lock: IngestionLock = IngestionLock.inProcess,
    metrics: Option[AppMetrics] = None,
    history: Option[IngestionHistory] = None,
    schedules: Option[IngestionSchedules] = None
  ): IngestionService =
    new IngestionService(ragService, config, listener, lock, metrics, history, schedules)

  /**
   * The S3 loader for a source. Static credentials, when configured, are passed to the same
   * loader as the default credential chain would be, so the source's extensions and metadata
   * apply either way (`S3Loader.withCredentials` takes neither).
   */
  private[ingestion] def s3Loader(config: S3SourceConfig): DocumentLoader = {
    val credentials = (config.accessKeyId, config.secretAccessKey) match {
      case (Some(keyId), Some(secret)) =>
        Some(StaticCredentialsProvider.create(AwsBasicCredentials.create(keyId.reveal, secret.reveal)))
      case _ => None
    }
    S3Loader(
      bucket = config.bucket,
      prefix = config.prefix,
      region = config.region,
      extensions = config.extensions,
      credentials = credentials,
      metadata = config.metadata + ("source" -> config.name)
    )
  }
}
