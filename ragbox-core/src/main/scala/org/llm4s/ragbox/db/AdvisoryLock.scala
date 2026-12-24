package org.llm4s.ragbox.db

import cats.effect.{IO, Poll, Resource}
import cats.syntax.all._
import com.zaxxer.hikari.HikariDataSource

import java.sql.Connection
import javax.sql.DataSource
import scala.concurrent.duration.FiniteDuration
import scala.util.Using

/**
 * Session-level PostgreSQL advisory locks (`pg_try_advisory_lock` / `pg_advisory_unlock`), held
 * on one connection for as long as a resource is in use.
 *
 * Every lock here is session-level: it lasts until it is unlocked or the session ends, so a
 * process that dies (or loses its connection) loses its locks with it. If its machine or network
 * goes, PostgreSQL has to notice: [[EndIfPeerIsGone]]. A pooled connection's
 * session outlives `close()`, so the locks are released explicitly; if the unlock fails, the
 * connection is evicted from a Hikari pool so its session, and its locks, end with it.
 *
 * Keys are single `bigint`s. Each user picks keys in its own range (see
 * [[Migrations.LockKey]] and `IngestionLock.key`), so locks of different users never collide.
 */
object AdvisoryLock {

  /**
   * A connection from `dataSource` holding `key` while the resource is in use, waiting for the
   * lock while another session holds it. Waiting polls `pg_try_advisory_lock` every
   * `retryInterval` rather than blocking in `pg_advisory_lock`, so a waiter can be cancelled.
   */
  def waitFor(dataSource: DataSource, key: Long, retryInterval: FiniteDuration): Resource[IO, Connection] =
    connection(dataSource).flatTap(waitOn(dataSource, _, key, retryInterval))

  /** [[waitFor]] one more `key` on `conn`, a connection from `dataSource` in use for another lock. */
  def waitOn(dataSource: DataSource, conn: Connection, key: Long, retryInterval: FiniteDuration): Resource[IO, Unit] =
    waiting(retryInterval)(call(conn, "pg_try_advisory_lock(?)", key))(release(dataSource, conn, Seq(key)))

  /**
   * [[waitOn]] for `key` shared: held together with other shared holders, but not with an exclusive
   * one. It is not taken while another session holds `gate`, so whoever wants `key` exclusively
   * holds `gate` first and then waits only for those who have `key` already, however many more come.
   */
  def waitOnShared(dataSource: DataSource, conn: Connection, key: Long, gate: Long, retryInterval: FiniteDuration): Resource[IO, Unit] =
    waiting(retryInterval)(
      // The gate is a transaction-level lock: free again when the statement ends
      call(conn, "CASE WHEN pg_try_advisory_xact_lock_shared(?) THEN pg_try_advisory_lock_shared(?) ELSE false END", gate, key)
    )(release(dataSource, conn, Seq(key), "pg_advisory_unlock_shared(?)"))

  private def waiting(retryInterval: FiniteDuration)(tryLock: => Boolean)(release: IO[Unit]): Resource[IO, Unit] = {
    // Only the sleep can be cancelled, so a lock that was taken is always released
    def acquire(poll: Poll[IO]): IO[Unit] =
      IO.blocking(tryLock).flatMap { locked =>
        if (locked) IO.unit else poll(IO.sleep(retryInterval)) *> acquire(poll)
      }
    Resource.makeFull[IO, Unit](acquire)(_ => release)
  }

  /**
   * Try, without waiting, to take every one of `keys` on one connection from `dataSource`.
   *
   * @return while in use: `Right(connection)` holding all of them, or `Left(key)` naming the first
   *         key another session holds (any taken before it are released at once, so a failed
   *         attempt holds nothing). All are released when the resource is.
   */
  def tryAll(dataSource: DataSource, keys: Seq[Long]): Resource[IO, Either[Long, Connection]] =
    connection(dataSource).flatMap { conn =>
      // Take the keys in order, stopping at the first one held elsewhere
      val attempt = IO.blocking {
        keys.distinct.foldLeft((Vector.empty[Long], Option.empty[Long])) {
          case ((taken, None), key) =>
            if (call(conn, "pg_try_advisory_lock(?)", key)) (taken :+ key, None) else (taken, Some(key))
          case (done, _) => done
        }
      }
      val acquire: IO[Either[Long, Seq[Long]]] = attempt.flatMap {
        case (taken, Some(refused)) => release(dataSource, conn, taken).as(Left(refused))
        case (taken, None) => IO.pure(Right(taken))
      }
      Resource.make(acquire)(_.fold(_ => IO.unit, release(dataSource, conn, _))).map(_.map(_ => conn))
    }

  /**
   * Take, without waiting, each of `keys` that no other session holds, all on one connection from `dataSource`.
   *
   * @return those taken, each with what releases it early; the rest are released when the resource is
   */
  def tryEach[A](dataSource: DataSource, keys: Map[A, Long]): Resource[IO, Map[A, IO[Unit]]] =
    connection(dataSource).flatMap { conn =>
      releasable(IO.blocking(keys.toSeq.collect { case (id, key) if call(conn, "pg_try_advisory_lock(?)", key) => id }))(
        id => release(dataSource, conn, Seq(keys(id)))
      )
    }

  /** What `acquire` took, each with what releases it early, once; the rest are released when the resource is. */
  def releasable[A](acquire: IO[Seq[A]])(release: A => IO[Unit]): Resource[IO, Map[A, IO[Unit]]] =
    Resource.make(acquire.flatMap(ids => IO.ref(ids.toSet).tupleLeft(ids))) { case (_, held) =>
      held.getAndSet(Set.empty).flatMap(_.toSeq.traverse_(release))
    }.map { case (ids, held) =>
      ids.map(id => id -> held.modify(h => (h - id, h(id))).ifM(release(id), IO.unit).uncancelable).toMap
    }

  /**
   * Has PostgreSQL probe the client, and end the session after two minutes without an answer (60 s + 6 x 10 s), where the usual
   * settings take more than two hours. Keeps what is set lower. A statement rather than the connection's `options`, which PgBouncer refuses.
   */
  private val EndIfPeerIsGone =
    """SELECT set_config(name, least(current_setting(name)::int, value)::text, false)
      |FROM (VALUES ('tcp_keepalives_idle', 60), ('tcp_keepalives_interval', 10), ('tcp_keepalives_count', 6)) AS wanted (name, value)""".stripMargin

  private def connection(dataSource: DataSource): Resource[IO, Connection] =
    Resource.make(IO.blocking(dataSource.getConnection()))(conn => IO.blocking(conn.close()))
      .evalTap(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(EndIfPeerIsGone))))

  /**
   * Unlock `keys` on `conn`; if that fails (or a key was not held), evict the connection from a
   * Hikari pool so its session ends.
   */
  private def release(dataSource: DataSource, conn: Connection, keys: Seq[Long], unlock: String = "pg_advisory_unlock(?)"): IO[Unit] =
    if (keys.isEmpty) IO.unit
    else
      IO.blocking(keys.forall(call(conn, unlock, _))).attempt.flatMap {
        case Right(true) => IO.unit
        case _ => IO.blocking(dataSource match {
          case pool: HikariDataSource => pool.evictConnection(conn)
          case _ => ()
        })
      }

  /** Evaluate `expression`, over advisory lock functions of `keys`, on `conn`; its boolean result. */
  private def call(conn: Connection, expression: String, keys: Long*): Boolean =
    Using.resource(conn.prepareStatement(s"SELECT $expression")) { stmt =>
      keys.zipWithIndex.foreach { case (key, i) => stmt.setLong(i + 1, key) }
      Using.resource(stmt.executeQuery()) { rs =>
        rs.next()
        rs.getBoolean(1)
      }
    }
}
