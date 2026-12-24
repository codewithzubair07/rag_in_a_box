package org.llm4s.ragbox.db

import cats.effect.{IO, Resource}
import cats.syntax.all._
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import com.zaxxer.hikari.metrics.MetricsTrackerFactory
import org.llm4s.ragbox.config.DatabaseConfig

import org.postgresql.ds.PGSimpleDataSource
import org.slf4j.LoggerFactory

import java.sql.{Connection, SQLException}
import javax.sql.DataSource
import scala.concurrent.duration._

/**
 * HikariCP-based database connection pool, and the helpers every component uses to run JDBC.
 *
 * The application creates one pool at startup ([[create]]) and passes it, as a `DataSource`, to
 * every database component. Nothing holds a connection between operations: each operation
 * borrows one, uses it and returns it, so a dropped socket or a Postgres restart costs at most
 * the operations in flight, and Hikari replaces broken connections on the next borrow.
 *
 * All JDBC is blocking, so [[withConnection]] and [[withTransaction]] run the borrow, the work
 * and the release on the cats-effect blocking pool (`IO.blocking`), never on the compute pool.
 * The work function must not run other `IO`s (no `unsafeRunSync`): it holds a pooled connection,
 * and waiting for a second one from inside it can deadlock a small pool.
 */
object ConnectionPool {

  /**
   * Configuration for the connection pool.
   */
  final case class PoolConfig(
    maximumPoolSize: Int = DatabaseConfig.DefaultPoolSize,
    minimumIdle: Int = 2,
    connectionTimeoutMs: Long = 30000,
    idleTimeoutMs: Long = 600000,
    maxLifetimeMs: Long = 1800000,
    leakDetectionThresholdMs: Long = 60000
  )

  object PoolConfig {
    val default: PoolConfig = PoolConfig()

    /** Pool settings for `db`: its configured pool size, other settings at their defaults. */
    def forDatabase(db: DatabaseConfig): PoolConfig =
      PoolConfig(maximumPoolSize = db.poolSize, minimumIdle = math.min(2, db.poolSize))
  }

  private val logger = LoggerFactory.getLogger(getClass)

  /** How long [[create]] waits for a database that starts. With the start itself, less than the startup probes in `deploy` allow (160 seconds). */
  val DatabaseStartTimeout: FiniteDuration = 1.minute

  /** SQLSTATEs of a database that is not there (yet): no connection, lost connection, starting up. */
  private val NotAnswering = Set("08001", "08006", "57P03")

  /** SQLSTATE PostgreSQL reports for a unique constraint violation. */
  val UniqueViolation: String = "23505"

  /** SQLSTATE PostgreSQL reports for a foreign key violation. */
  val ForeignKeyViolation: String = "23503"

  /** Whether `e` is (or wraps) a unique constraint violation. */
  def isUniqueViolation(e: Throwable): Boolean = hasSqlState(e, Set(UniqueViolation))

  /** Whether `e` is (or wraps) a foreign key violation. */
  def isForeignKeyViolation(e: Throwable): Boolean = hasSqlState(e, Set(ForeignKeyViolation))

  private def hasSqlState(e: Throwable, states: Set[String]): Boolean = e match {
    case sql: SQLException if states(sql.getSQLState) => true
    case _ if e.getCause != null && (e.getCause ne e) => hasSqlState(e.getCause, states)
    case _ => false
  }

  /** Wait until the database answers, also with a refusal, or `timeout` has passed. Creating the pool tells what is wrong then. */
  private def awaitDatabase(db: DatabaseConfig, timeout: FiniteDuration): IO[Unit] = {
    val answers = IO.blocking {
      val connections = new PGSimpleDataSource()
      connections.setURL(db.connectionString)
      connections.setUser(db.effectiveUser)
      connections.setPassword(db.effectivePassword.reveal)
      connections.setLoginTimeout(10)
      connections.getConnection().close()
    }.as(true).recover { case e => !hasSqlState(e, NotAnswering) }
    val where = s"${db.effectiveHost}:${db.effectivePort}"
    answers.ifM(IO.unit,
      IO(logger.warn(s"The database at $where does not answer. Waiting up to $timeout for it")) *>
        (IO.sleep(1.second) *> answers).iterateUntil(identity).timeoutTo(timeout, IO.pure(false))
          .ifM(IO(logger.info(s"The database at $where answers now")), IO.unit)
    )
  }

  /**
   * Create a connection pool as a cats-effect Resource, once the database answers, or `startTimeout` has passed.
   * The pool is automatically closed when the resource is released.
   */
  def create(
    dbConfig: DatabaseConfig,
    poolConfig: Option[PoolConfig] = None,
    tracker: Option[MetricsTrackerFactory] = None,
    startTimeout: FiniteDuration = DatabaseStartTimeout
  ): Resource[IO, HikariDataSource] = {
    val settings = poolConfig.getOrElse(PoolConfig.forDatabase(dbConfig))
    Resource.eval(awaitDatabase(dbConfig, startTimeout)) *> Resource.make(IO.blocking {
      val config = new HikariConfig()

      // Connection settings
      config.setJdbcUrl(dbConfig.connectionString)
      config.setUsername(dbConfig.effectiveUser)
      config.setPassword(dbConfig.effectivePassword.reveal)
      config.setDriverClassName("org.postgresql.Driver")

      // Pool settings
      config.setMaximumPoolSize(settings.maximumPoolSize)
      config.setMinimumIdle(settings.minimumIdle)
      config.setConnectionTimeout(settings.connectionTimeoutMs)
      config.setIdleTimeout(settings.idleTimeoutMs)
      config.setMaxLifetime(settings.maxLifetimeMs)
      config.setLeakDetectionThreshold(settings.leakDetectionThresholdMs)

      // Pool name for monitoring
      config.setPoolName("ragbox-pool")
      tracker.foreach(config.setMetricsTrackerFactory)

      new HikariDataSource(config)
    })(ds => IO.blocking(ds.close()))
  }

  /**
   * Borrow a connection from the pool for a single operation (auto-commit).
   * The connection is returned to the pool after use, also when `f` throws.
   */
  def withConnection[A](pool: DataSource)(f: Connection => A): IO[A] =
    Resource.make(IO.blocking(pool.getConnection))(conn => IO.blocking(conn.close()))
      .use(conn => IO.blocking(f(conn)))

  /**
   * Borrow a connection and run `f` in a transaction: commit on success, roll back on failure.
   *
   * The connection is always returned to the pool (bracket semantics, so also on cancellation).
   * If `f` or the commit fails - or the fiber is cancelled - the transaction is rolled back
   * before release; a failing rollback is swallowed so the original error is the one re-raised.
   * Auto-commit is restored before release (after the rollback, so restoring it never commits
   * partial work); if that fails Hikari evicts the connection rather than reusing it.
   */
  def withTransaction[A](pool: DataSource)(f: Connection => A): IO[A] = {
    def release(conn: Connection): IO[Unit] =
      IO.blocking(if (!conn.getAutoCommit) conn.rollback()).attempt *>
        IO.blocking(conn.setAutoCommit(true)).attempt *>
        IO.blocking(conn.close()).attempt.void

    Resource.make(IO.blocking(pool.getConnection))(release).use { conn =>
      IO.blocking {
        conn.setAutoCommit(false)
        val result = f(conn)
        conn.commit()
        result
      }
    }
  }
}
