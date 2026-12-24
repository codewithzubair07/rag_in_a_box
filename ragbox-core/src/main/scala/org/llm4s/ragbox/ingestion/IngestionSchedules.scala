package org.llm4s.ragbox.ingestion

import cats.effect.IO
import org.llm4s.ragbox.db.ConnectionPool

import java.sql.{ResultSet, Timestamp}
import java.time.Instant
import javax.sql.DataSource
import scala.util.Using

/** A schedule as it is written, see [[IngestionSchedule.parse]], and the time zone of its cron expression. */
final case class ScheduleSetting(schedule: String, timeZone: String) {
  lazy val parsed: Either[String, IngestionSchedule] =
    IngestionSchedule.zone(timeZone).flatMap(IngestionSchedule.parse(schedule, _))
}

object ScheduleSetting {
  val Off: ScheduleSetting = ScheduleSetting("off", "UTC")
}

/**
 * When a source runs next, and what was asked of it: a row of `ingestion_schedules`. `now` is always the time of the
 * database's clock.
 *
 * @param configured  from the configuration of the server that started last
 * @param changed     set through the API, in place of `configured`
 * @param countedFrom the last due time, or when the source was first seen
 * @param waiting     what started the run that has to begin, if one has
 */
final case class SourceSchedule(
  source: String,
  configured: ScheduleSetting,
  changed: Option[ScheduleSetting],
  paused: Boolean,
  countedFrom: Instant,
  nextDue: Option[Instant],
  waiting: Option[IngestionTrigger]
) {
  def effective: ScheduleSetting = changed.getOrElse(configured)

  def configuredAs(setting: ScheduleSetting, now: Instant): SourceSchedule = rescheduled(copy(configured = setting), now)

  /** With `setting` in place of the configured schedule. None, or the same schedule, goes back to the configured one. */
  def changedTo(setting: Option[ScheduleSetting], now: Instant): SourceSchedule =
    rescheduled(copy(changed = setting.filter(_.parsed != configured.parsed)), now)

  /** Pausing also drops a scheduled run that has not begun, but not one that was asked for. */
  def pausedAs(paused: Boolean, now: Instant): SourceSchedule =
    rescheduled(copy(paused = paused, waiting = waiting.filterNot(_ == IngestionTrigger.Schedule && paused)), now)

  /** With a run to begin as soon as one can. */
  def requested: SourceSchedule = copy(waiting = Some(IngestionTrigger.Manual))

  def isDue(now: Instant): Boolean = nextDue.exists(!_.isAfter(now))

  /** Whether it came due when no server was there to see it: one that is looks every few seconds. */
  def missed(now: Instant): Boolean = nextDue.exists(_.isBefore(now.minusSeconds(SourceSchedule.MissedAfterSeconds)))

  /** If it is due: with a run to begin, unless it was missed and is not to be made up for, and the next due time. */
  def claimed(now: Instant, runMissed: Boolean): SourceSchedule =
    nextDue.filter(_ => isDue(now)).fold(this) { due =>
      val next = copy(countedFrom = due, waiting = waiting.orElse(Option.when(runMissed || !missed(now))(IngestionTrigger.Schedule)))
      next.copy(nextDue = next.nextAfter(now))
    }

  // An unchanged schedule keeps its due time, also one that has passed
  private def rescheduled(next: SourceSchedule, now: Instant): SourceSchedule =
    if (next.effective == effective && next.paused == paused) next else next.copy(nextDue = next.nextAfter(now))

  private def nextAfter(now: Instant): Option[Instant] =
    if (paused) None else effective.parsed.toOption.flatMap(_.nextRun(countedFrom, now))
}

object SourceSchedule {
  val MissedAfterSeconds: Long = 60
}

/** The [[SourceSchedule]] of each source, shared by all servers, and the clock they go by. */
trait IngestionSchedules {

  /** The time, and the schedules of `sources`. */
  def read(sources: Seq[String]): IO[(Instant, Seq[SourceSchedule])]

  /** Change a source's schedule, given the time, in one step: no other change, on any server, comes in between. */
  def change(source: String)(f: (SourceSchedule, Instant) => SourceSchedule): IO[SourceSchedule]
}

final class PgIngestionSchedules(dataSource: DataSource) extends IngestionSchedules {

  def read(sources: Seq[String]): IO[(Instant, Seq[SourceSchedule])] =
    ConnectionPool.withConnection(dataSource) { conn =>
      Using.resource(conn.prepareStatement(
        """SELECT clock.now, s.* FROM (SELECT now() AS now) clock
          |LEFT JOIN ingestion_schedules s ON s.source = ANY(?) ORDER BY s.source""".stripMargin
      )) { stmt =>
        stmt.setQueryTimeout(PgIngestionSchedules.TimeoutSeconds)
        stmt.setArray(1, conn.createArrayOf("text", sources.toArray[AnyRef]))
        val rs = stmt.executeQuery()
        val rows = Iterator.continually(rs).takeWhile(_.next())
          .map(r => (instant(r, "now").get, Option(r.getString("source")).map(_ => read(r)))).toVector
        (rows.head._1, rows.flatMap(_._2))
      }
    }

  def change(source: String)(f: (SourceSchedule, Instant) => SourceSchedule): IO[SourceSchedule] =
    ConnectionPool.withTransaction(dataSource) { conn =>
      def statement[A](sql: String)(use: java.sql.PreparedStatement => A): A = Using.resource(conn.prepareStatement(sql)) { stmt =>
        stmt.setQueryTimeout(PgIngestionSchedules.TimeoutSeconds)
        use(stmt)
      }
      statement("INSERT INTO ingestion_schedules (source) VALUES (?) ON CONFLICT DO NOTHING") { stmt =>
        stmt.setString(1, source)
        stmt.executeUpdate()
      }
      val (old, now) = statement("SELECT *, now() AS now FROM ingestion_schedules WHERE source = ? FOR UPDATE") { stmt =>
        stmt.setString(1, source)
        val rs = stmt.executeQuery()
        rs.next()
        (read(rs), instant(rs, "now").get)
      }
      val changed = f(old, now)
      if (changed != old) statement(
        """UPDATE ingestion_schedules SET configured_schedule = ?, configured_time_zone = ?, changed_schedule = ?, changed_time_zone = ?,
          |  paused = ?, counted_from = ?, next_due_at = ?, waiting = ? WHERE source = ?""".stripMargin
      ) { stmt =>
        stmt.setString(1, changed.configured.schedule)
        stmt.setString(2, changed.configured.timeZone)
        stmt.setString(3, changed.changed.map(_.schedule).orNull)
        stmt.setString(4, changed.changed.map(_.timeZone).orNull)
        stmt.setBoolean(5, changed.paused)
        stmt.setTimestamp(6, Timestamp.from(changed.countedFrom))
        stmt.setTimestamp(7, changed.nextDue.map(Timestamp.from).orNull)
        stmt.setString(8, changed.waiting.map(_.label).orNull)
        stmt.setString(9, source)
        stmt.executeUpdate()
      }
      changed
    }

  private def instant(rs: ResultSet, column: String): Option[Instant] = Option(rs.getTimestamp(column)).map(_.toInstant)

  private def read(rs: ResultSet): SourceSchedule = SourceSchedule(
    source = rs.getString("source"),
    configured = ScheduleSetting(rs.getString("configured_schedule"), rs.getString("configured_time_zone")),
    changed = Option(rs.getString("changed_schedule")).map(ScheduleSetting(_, rs.getString("changed_time_zone"))),
    paused = rs.getBoolean("paused"),
    countedFrom = instant(rs, "counted_from").get,
    nextDue = instant(rs, "next_due_at"),
    waiting = Option(rs.getString("waiting")).flatMap(label => IngestionTrigger.values.find(_.label == label))
  )
}

object PgIngestionSchedules {
  private val TimeoutSeconds = 30
}
