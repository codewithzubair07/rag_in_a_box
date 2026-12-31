package org.llm4s.ragbox.ingestion

import cats.effect.IO
import io.circe.parser.decode
import io.circe.syntax._
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.model.{IngestionFailure, IngestionRun}

import java.sql.{Connection, PreparedStatement, ResultSet}
import javax.sql.DataSource
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.util.Using

/** What started a run. */
enum IngestionTrigger(val label: String) {
  case Schedule extends IngestionTrigger("schedule")
  case Startup extends IngestionTrigger("startup")
  /** A request for this source alone, configured or not (`/ingest/directory`, `/ingest/url`). */
  case Manual extends IngestionTrigger("manual")
  /** A request to run all configured sources. */
  case ManualAll extends IngestionTrigger("manual_all")
}

/**
 * The history of ingestion runs, in `ingestion_runs`: one row for each run of one source, with the times of the
 * database's clock.
 *
 * '''Interrupted runs.''' A run holds its source's [[IngestionLock]] from before its row is written until after its end
 * is. So a row without an end is of a run in progress only if it is the source's newest and the lock is held, by
 * whichever server. Any other was interrupted: its server died, or could not write the end. This is found out by
 * each read and never stored, so a server that lost only its lock can still write the end of its run.
 */
final class IngestionHistory(dataSource: DataSource) {
  import IngestionHistory._

  /** Record the start of a run, whose lock is held; returns its id. It is also the run that waits to begin, if one does. */
  def started(source: String, sourceType: String, trigger: IngestionTrigger): IO[Long] =
    ConnectionPool.withTransaction(dataSource) { conn =>
      clearWaiting(conn, source)
      insert(conn, source, sourceType, trigger, 0)
    }

  /**
   * [[started]] for the run that waits to begin: None, and nothing recorded, if none does any more. In one step, so
   * a server that dies leaves it either waiting, for another server, or in the history as interrupted.
   */
  def startedWaiting(source: String, sourceType: String, trigger: IngestionTrigger): IO[Option[Long]] =
    ConnectionPool.withTransaction(dataSource)(conn =>
      Option.when(clearWaiting(conn, source))(insert(conn, source, sourceType, trigger, 0)))

  private def clearWaiting(conn: Connection, source: String): Boolean =
    query(conn, "UPDATE ingestion_schedules SET waiting = NULL WHERE source = ? AND waiting IS NOT NULL RETURNING 1")(_.setString(1, source))(_ => true).nonEmpty

  /** Ask whichever server runs `source` to stop. False if none does. */
  def requestCancel(source: String): IO[Boolean] =
    ConnectionPool.withConnection(dataSource)(conn => query(conn,
      s"""UPDATE ingestion_runs r SET cancel_requested = true
         |WHERE id = (SELECT max(id) FROM ingestion_runs WHERE source = ?) AND state = 'running' AND EXISTS (${held("r.lock_key")})
         |RETURNING 1""".stripMargin
    )(_.setString(1, source))(_ => true).nonEmpty)

  def cancelRequested(id: Long): IO[Boolean] =
    ConnectionPool.withConnection(dataSource)(conn =>
      query(conn, "SELECT cancel_requested FROM ingestion_runs WHERE id = ?")(_.setLong(1, id))(_.getBoolean(1)).contains(true))

  /** Record how the run `id` ended, unless that is recorded already. */
  def ended(id: Long, end: RunEnd): IO[Unit] =
    ConnectionPool.withConnection(dataSource)(update(_, id, end))

  /** Record a run that has just ended, after `duration`, and has no row yet. */
  def add(source: String, sourceType: String, trigger: IngestionTrigger, duration: FiniteDuration, end: RunEnd): IO[Unit] =
    ConnectionPool.withTransaction(dataSource)(conn => update(conn, insert(conn, source, sourceType, trigger, duration.toMillis / 1000.0), end))

  private def insert(conn: Connection, source: String, sourceType: String, trigger: IngestionTrigger, secondsAgo: Double): Long =
    query(conn,
      """INSERT INTO ingestion_runs (source, source_type, trigger, state, lock_key, started_at)
        |VALUES (?, ?, ?, 'running', ?, now() - make_interval(secs => ?)) RETURNING id""".stripMargin
    ) { stmt =>
      stmt.setString(1, source)
      stmt.setString(2, sourceType)
      stmt.setString(3, trigger.label)
      stmt.setLong(4, IngestionLock.key(source))
      stmt.setDouble(5, secondsAgo)
    }(_.getLong(1)).head

  private def update(conn: Connection, id: Long, end: RunEnd): Unit =
    Using.resource(conn.prepareStatement(
      """UPDATE ingestion_runs SET state = ?, ended_at = now(), documents_added = ?, documents_updated = ?, documents_deleted = ?,
        |  documents_unchanged = ?, documents_failed = ?, removals_held_back = ?, removals_held_back_reason = ?, error = ?,
        |  failures = ?::jsonb
        |WHERE id = ? AND state = 'running'""".stripMargin
    )) { stmt =>
      stmt.setQueryTimeout(TimeoutSeconds)
      stmt.setString(1, end.state)
      val counts = Seq[IngestionResult => Int](
        _.documentsAdded, _.documentsUpdated, _.documentsDeleted, _.documentsUnchanged, _.documentsFailed, _.removalsHeldBack
      )
      counts.zipWithIndex.foreach { case (count, i) => stmt.setObject(i + 2, end.result.map(r => Int.box(count(r))).orNull, java.sql.Types.INTEGER) }
      stmt.setString(8, end.result.flatMap(_.removalsHeldBackReason).orNull)
      stmt.setString(9, end.error.map(storable).orNull)
      stmt.setString(10, end.result.map(_.failures.map(f => IngestionFailure(storable(f.document), storable(f.error))).asJson.noSpaces).orNull)
      stmt.setLong(11, id)
      stmt.executeUpdate()
    }

  /** A page of the runs, of one source or all, newest first, and how many there are. */
  def list(source: Option[String], limit: Int, offset: Int): IO[(Seq[IngestionRun], Int)] =
    ConnectionPool.withConnection(dataSource) { conn =>
      val where = source.fold("")(_ => "WHERE source = ?")
      val total = query(conn, s"SELECT count(*) FROM ingestion_runs $where")(stmt => source.foreach(stmt.setString(1, _)))(_.getInt(1)).head
      val page = settled(conn, s"SELECT * FROM ($Runs) runs $where ORDER BY id DESC LIMIT ? OFFSET ?") { stmt =>
        source.foreach(stmt.setString(1, _))
        stmt.setInt(source.size + 1, limit)
        stmt.setInt(source.size + 2, offset)
      }
      (page, total)
    }

  /** The newest run of each of `sources`, in their order, that is not in progress; with `succeeded`, that reached its end. */
  def latest(sources: Seq[String], succeeded: Boolean = false): IO[Seq[IngestionRun]] =
    ConnectionPool.withConnection(dataSource) { conn =>
      val condition = if (succeeded) s"state IN ($Successes)" else "shown_state <> 'running'"
      settled(conn,
        s"""SELECT run.* FROM unnest(?::text[]) WITH ORDINALITY AS wanted(name, position)
           |CROSS JOIN LATERAL (SELECT * FROM ($Runs) runs WHERE source = wanted.name AND $condition ORDER BY id DESC LIMIT 1) run
           |ORDER BY wanted.position""".stripMargin
      )(_.setArray(1, conn.createArrayOf("text", sources.toArray[AnyRef])))
    }

  /** Those of `sources` whose lock a server holds, also one that writes no history. */
  def running(sources: Seq[String]): IO[Set[String]] =
    ConnectionPool.withConnection(dataSource) { conn =>
      query(conn, s"SELECT name FROM unnest(?::text[], ?::bigint[]) AS wanted(name, key) WHERE EXISTS (${held("wanted.key")})") { stmt =>
        stmt.setArray(1, conn.createArrayOf("text", sources.toArray[AnyRef]))
        stmt.setArray(2, conn.createArrayOf("bigint", sources.map(s => Long.box(IngestionLock.key(s))).toArray[AnyRef]))
      }(_.getString(1)).toSet
    }

  /**
   * Delete the runs that began more than `days` ago, `batchSize` at a time, and return how many there were. The last run
   * and the last success of each source stay. Several servers may do this at once.
   */
  def deleteOlderThan(days: Int, batchSize: Int = 1000): IO[Int] =
    ConnectionPool.withConnection(dataSource) { conn =>
      Using.resource(conn.prepareStatement(
        s"""DELETE FROM ingestion_runs WHERE id IN (
           |  SELECT id FROM ingestion_runs r WHERE started_at < now() - make_interval(days => ?)
           |    AND EXISTS (SELECT 1 FROM ingestion_runs n WHERE n.source = r.source AND n.id > r.id)
           |    AND (state NOT IN ($Successes)
           |      OR EXISTS (SELECT 1 FROM ingestion_runs n WHERE n.source = r.source AND n.id > r.id AND n.state IN ($Successes)))
           |  ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED)""".stripMargin
      )) { stmt =>
        stmt.setQueryTimeout(TimeoutSeconds)
        stmt.setInt(1, days)
        stmt.setInt(2, batchSize)
        stmt.executeUpdate()
      }
    }.flatMap(deleted => if (deleted < batchSize) IO.pure(deleted) else deleteOlderThan(days, batchSize).map(_ + deleted))

  /**
   * The runs `sql` selects. A statement sees the rows as they were when it began, but the locks as they are: a run that
   * ends in between looks interrupted. So those that do are looked at again, and all is read anew if one has ended.
   */
  @tailrec private def settled(conn: Connection, sql: String)(set: PreparedStatement => Unit): Seq[IngestionRun] = {
    val runs = query(conn, sql)(set)(read)
    val interrupted = runs.filter(_.state == IngestionRun.Interrupted).map(run => Long.box(run.id))
    val unended =
      if (interrupted.isEmpty) 0
      else query(conn, "SELECT count(*) FROM ingestion_runs WHERE state = 'running' AND id = ANY(?::bigint[])")(
        _.setArray(1, conn.createArrayOf("bigint", interrupted.toArray[AnyRef]))
      )(_.getInt(1)).head
    if (unended == interrupted.size) runs else settled(conn, sql)(set)
  }

  private def query[A](conn: Connection, sql: String)(set: PreparedStatement => Unit)(read: ResultSet => A): Seq[A] =
    Using.resource(conn.prepareStatement(sql)) { stmt =>
      stmt.setQueryTimeout(TimeoutSeconds)
      set(stmt)
      val rs = stmt.executeQuery()
      Iterator.continually(rs).takeWhile(_.next()).map(read).toVector
    }

  private def read(rs: ResultSet): IngestionRun = {
    def int(column: String): Option[Int] = Option(rs.getObject(column)).map(_ => rs.getInt(column))
    val state = rs.getString("shown_state")
    IngestionRun(
      id = rs.getLong("id"),
      source = rs.getString("source"),
      sourceType = rs.getString("source_type"),
      trigger = rs.getString("trigger"),
      state = state,
      startedAt = rs.getTimestamp("started_at").toInstant,
      endedAt = Option(rs.getTimestamp("ended_at")).map(_.toInstant),
      documentsAdded = int("documents_added"),
      documentsUpdated = int("documents_updated"),
      documentsDeleted = int("documents_deleted"),
      documentsUnchanged = int("documents_unchanged"),
      documentsFailed = int("documents_failed"),
      removalsHeldBack = int("removals_held_back"),
      removalsHeldBackReason = Option(rs.getString("removals_held_back_reason")),
      error = if (state == IngestionRun.Interrupted) Some(InterruptedMessage) else Option(rs.getString("error")),
      failures = Option(rs.getString("failures")).flatMap(decode[Seq[IngestionFailure]](_).toOption).getOrElse(Seq.empty)
    )
  }
}

object IngestionHistory {

  /** How a run ended. `result` is None if it did not reach its end; `error` must be fit to show. */
  final case class RunEnd(state: String, result: Option[IngestionResult], error: Option[String])

  object RunEnd {
    def cancelled: RunEnd = RunEnd(IngestionRun.Cancelled, None, Some("The run was cancelled, for example because its server was stopped"))

    def failed(source: String, error: String): RunEnd =
      RunEnd(IngestionRun.Failed, None, Some(UrlPolicy.maskError(source, Option(error).getOrElse("Unknown error"))))

    def of(source: String, result: IngestionResult): RunEnd = result.error match {
      case Some(error) if result.cancelled => RunEnd(IngestionRun.Cancelled, None, Some(error))
      case Some(error) => failed(source, error)
      case None =>
        RunEnd(if (result.documentsFailed > 0) IngestionRun.SucceededWithFailures else IngestionRun.Succeeded, Some(result), None)
    }
  }

  val InterruptedMessage: String =
    "The run was interrupted: its server stopped suddenly, or lost its connection to the database"

  private val TimeoutSeconds = 30

  /** PostgreSQL cannot store U+0000, neither in text nor in JSON. */
  private def storable(text: String): String = text.replace("\u0000", "")

  /** The states of a run that reached its end, as SQL. */
  private val Successes = s"'${IngestionRun.Succeeded}', '${IngestionRun.SucceededWithFailures}'"

  /** SQL: the held ingestion locks whose key equals `key`. PostgreSQL shows a bigint key in two halves, with objsubid 1. */
  private def held(key: String): String =
    s"""SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND granted AND objsubid = 1
       |  AND database = (SELECT oid FROM pg_database WHERE datname = current_database())
       |  AND ((classid::bigint << 32) | objid::bigint) = $key""".stripMargin

  /** SQL: the runs with the state to show. */
  private val Runs: String =
    s"""SELECT r.*, CASE WHEN r.state <> 'running' OR (
       |  NOT EXISTS (SELECT 1 FROM ingestion_runs n WHERE n.source = r.source AND n.id > r.id) AND EXISTS (${held("r.lock_key")})
       |) THEN r.state ELSE '${IngestionRun.Interrupted}' END AS shown_state FROM ingestion_runs r""".stripMargin
}
