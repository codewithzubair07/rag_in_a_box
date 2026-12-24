package org.llm4s.ragbox.ingestion

import cats.effect.{IO, Ref, Resource}
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.db.AdvisoryLock
import org.postgresql.ds.PGSimpleDataSource

import javax.sql.DataSource

/**
 * Cluster-wide coordination of ingestion runs between ragbox instances sharing one database
 * (issue #63): a source is synced by at most one instance at a time.
 *
 * The lock is per source: one advisory lock per source id ([[IngestionLock.key]]). A run of all
 * sources takes every lock that is free before it starts, and releases each when its source is done, so
 *
 *  - two instances running all sources at the same moment (at startup) never both run one: the
 *    second finds the first's locks;
 *  - runs of different sources proceed in parallel, on one instance or several.
 */
trait IngestionLock {

  /**
   * Hold the locks of those of `sourceIds` that no other run holds while the resource is in use.
   *
   * @return those sources, each with what releases its lock early
   */
  def tryLock(sourceIds: Seq[String]): Resource[IO, Map[String, IO[Unit]]]
}

object IngestionLock {

  /**
   * Locks of this object alone, without cluster-wide coordination: for a single instance (and tests).
   */
  def inProcess: IngestionLock = {
    val held = Ref.unsafe[IO, Set[String]](Set.empty)
    sourceIds => AdvisoryLock.releasable(held.modify(h => (h ++ sourceIds, sourceIds.filterNot(h))))(id => held.update(_ - id))
  }

  /**
   * Locks held as PostgreSQL session-level advisory locks on a connection from `connections`.
   *
   * Each run, also one of several sources, holds one connection for its whole duration, so `connections` should not be the
   * application's pool: a long run would hold a pooled connection idle the whole time, and runs
   * could starve a small pool. [[forDatabase]] gives each run a dedicated connection instead.
   * Because the lock lives in the connection's session, an instance that crashes or loses its
   * connection loses its locks with it.
   */
  def postgres(connections: DataSource): IngestionLock =
    sourceIds => AdvisoryLock.tryEach(connections, sourceIds.map(id => id -> key(id)).toMap)

  /** [[postgres]] locks, each run on its own connection to `db`, opened outside the pool. */
  def forDatabase(db: DatabaseConfig): IngestionLock = postgres(dedicatedConnections(db))

  /**
   * An unpooled data source over `db`: each connection is opened when a run starts and closed
   * (ending its session, so releasing its locks) when the run ends. TCP keep-alive lets a dead
   * peer's session, and its locks, be noticed and ended.
   */
  def dedicatedConnections(db: DatabaseConfig): PGSimpleDataSource = {
    val ds = new PGSimpleDataSource()
    ds.setURL(db.connectionString)
    ds.setUser(db.effectiveUser)
    ds.setPassword(db.effectivePassword.reveal)
    ds.setApplicationName("ragbox-ingestion-lock")
    ds.setTcpKeepAlive(true)
    ds.setConnectTimeout(ConnectTimeoutSeconds)
    ds
  }

  /** How long opening a lock connection may take. */
  val ConnectTimeoutSeconds: Int = 10

  /** The upper 32 bits of every ingestion lock key: "ragi" in ASCII (migrations use "ragm..."). */
  private val Namespace: Long = 0x72616769L << 32

  /**
   * The advisory lock key of a source: [[Namespace]] plus the source id's `String.hashCode`,
   * which the Java language defines, so every instance and version derives the same key. Two ids
   * that collide only make their runs exclude each other.
   */
  def key(sourceId: String): Long = Namespace | (sourceId.hashCode.toLong & 0xffffffffL)
}
