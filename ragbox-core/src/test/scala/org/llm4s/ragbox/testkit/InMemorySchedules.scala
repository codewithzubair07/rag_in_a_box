package org.llm4s.ragbox.testkit

import cats.effect.{IO, Ref}
import org.llm4s.ragbox.ingestion.{IngestionSchedules, IngestionTrigger, ScheduleSetting, SourceSchedule}

import java.time.Instant

/** Schedules in memory, shared by the "servers" of a test, for the virtual clock. `now` is the "database's" clock. */
final class InMemorySchedules(now: IO[Instant]) extends IngestionSchedules {
  private val rows = Ref.unsafe[IO, Map[String, SourceSchedule]](Map.empty)

  /** While true, every call fails. */
  @volatile var down = false

  /** Changes of this source fail; `refused` counts them. */
  @volatile var broken: Option[String] = None
  val refused = new java.util.concurrent.atomic.AtomicInteger

  private def up: IO[Unit] = IO.raiseWhen(down)(new java.sql.SQLException("connection lost"))

  def read(sources: Seq[String]): IO[(Instant, Seq[SourceSchedule])] = up *> now.flatMap(at => rows.get.map(r => (at, sources.flatMap(r.get))))

  def change(source: String)(f: (SourceSchedule, Instant) => SourceSchedule): IO[SourceSchedule] = up *> IO(broken.contains(source) && refused.incrementAndGet() > 0)
    .flatMap(IO.raiseWhen(_)(new java.sql.SQLException("connection lost"))) *> now.flatMap(at => rows.modify { r =>
    val changed = f(r.getOrElse(source, SourceSchedule(source, ScheduleSetting.Off, None, paused = false, at, None, None)), at)
    (r.updated(source, changed), changed)
  })

  /** What `IngestionHistory.startedWaiting` does: whether a run waited; none does then. */
  def begin(source: String): IO[Boolean] =
    rows.modify(r => (r.updatedWith(source)(_.map(_.copy(waiting = None))), r.get(source).exists(_.waiting.isDefined)))

  def configure(source: String, schedule: String, zone: String = "UTC"): IO[Unit] = change(source)(_.configuredAs(ScheduleSetting(schedule, zone), _)).void
}
