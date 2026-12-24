package org.llm4s.ragbox.ingestion

import cats.effect.IO
import cats.effect.std.Supervisor
import cats.syntax.all._
import org.slf4j.LoggerFactory

import java.time.{Duration => JDuration}
import scala.concurrent.duration._

/**
 * Starts the runs of `sources` that are due or were asked for. Every server has one, over the same `schedules`, and looks
 * when the next run is due, but at least every `checkEvery`, so that it also finds what other servers changed.
 *
 * A due time becomes a waiting run in one step ([[SourceSchedule.claimed]]), so only one server does it. The waiting run
 * begins on whichever server can run it first, and stays until then: also while the source is being run, or if the
 * server that claimed it dies. What else arrives meanwhile is answered by the same run.
 *
 * @param run begin the source's waiting run, if this server can and it still waits
 */
class IngestionScheduler(
  schedules: IngestionSchedules,
  sources: Seq[String],
  run: (String, IngestionTrigger) => IO[Unit],
  runMissed: Boolean = false,
  checkEvery: FiniteDuration = IngestionScheduler.CheckEvery
) {
  private val logger = LoggerFactory.getLogger(classOf[IngestionScheduler])

  /** Start checking, and the runs, as fibers of `supervisor`: they go on until it is released. */
  def start(supervisor: Supervisor[IO]): IO[Unit] =
    supervisor.supervise(
      // A connection that no longer answers must not end the schedule. What is forgotten changes nothing if it ends later
      check(supervisor).timeoutAndForget(2.minutes).handleErrorWith { e =>
        IO(logger.warn(s"Could not check the ingestion schedules, trying again: ${e.getMessage}")).as(checkEvery)
      }.flatMap(IO.sleep).foreverM
    ).void

  /** Start what is to run now; returns how long to wait until the next check. */
  private def check(supervisor: Supervisor[IO]): IO[FiniteDuration] =
    for {
      (now, found) <- schedules.read(sources)
      due = found.filter(_.isDue(now))
      claimed <- due.traverse { s =>
        IO.whenA(s.missed(now) && !runMissed)(IO(logger.warn(
          s"Skipping the ingestion of '${s.source}' that was due at ${s.nextDue.mkString}: no server was running then"
        ))) *> schedules.change(s.source)(_.claimed(_, runMissed)).as(true).handleErrorWith { e =>
          // The other sources go on
          IO(logger.warn(s"Could not claim the ingestion of '${s.source}' that is due, trying again: ${e.getMessage}")).as(false)
        }
      }
      (now, current) <- if (due.isEmpty) IO.pure((now, found)) else schedules.read(sources)
      _ <- current.traverse_(s => s.waiting.traverse_ { trigger =>
        supervisor.supervise(run(s.source, trigger).handleErrorWith { e =>
          IO(logger.error(s"Could not start the ingestion of '${s.source}': ${e.getMessage}", e))
        })
      })
    } yield Option.when(claimed.forall(identity))(current.flatMap(_.nextDue)).toSeq.flatten
      .filter(_.isBefore(now.plusNanos(checkEvery.toNanos))).minOption.fold(checkEvery)(next => JDuration.between(now, next).toNanos.nanos.max(1.milli))
}

object IngestionScheduler {
  private val logger = LoggerFactory.getLogger(getClass)

  /** How soon a server notices a change made on another one. */
  val CheckEvery: FiniteDuration = 5.seconds

  /**
   * Run `runAll` for `trigger` (`startup`), logging the outcome. Never fails: a run refused because
   * others hold all the sources, here or on another instance, is skipped with an info log; any
   * other failure is logged as an error.
   */
  def runLogged(trigger: String, runAll: IO[Seq[IngestionResult]]): IO[Unit] =
    IO(logger.info(s"Starting $trigger ingestion...")) *>
      runAll.attempt.flatMap {
        case Right(results) => logEnded(trigger, results)
        case Left(e: IngestionAlreadyRunning) =>
          IO(logger.info(s"Skipping $trigger ingestion: ${e.getMessage}"))
        case Left(e) =>
          IO(logger.error(s"${trigger.capitalize} ingestion failed: ${e.getMessage}", e))
      }

  private def logEnded(trigger: String, results: Seq[IngestionResult]): IO[Unit] = {
    val summary = results.map { r =>
      s"${r.sourceName}: added=${r.documentsAdded}, updated=${r.documentsUpdated}, " +
        s"deleted=${r.documentsDeleted}, unchanged=${r.documentsUnchanged}" +
        r.error.fold("")(e => s", error=$e")
    }.mkString("; ")
    val message = s"${trigger.capitalize} ingestion complete: $summary"
    IO(if (results.forall(_.isSuccess)) logger.info(message) else logger.warn(message))
  }

  /** Runs the enabled sources of `ingestionService`, on `schedules`. */
  def apply(
    ingestionService: IngestionService,
    schedules: IngestionSchedules,
    config: IngestionConfig,
    checkEvery: FiniteDuration = CheckEvery
  ): IngestionScheduler =
    new IngestionScheduler(
      schedules,
      config.activeSources.map(_.name),
      (source, trigger) => ingestionService.runWaiting(source, trigger).flatMap(_.traverse_(r => logEnded(trigger.label, Seq(r)))),
      config.runMissed,
      checkEvery
    )
}
