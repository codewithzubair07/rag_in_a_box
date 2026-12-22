package org.llm4s.ragbox.service

import cats.effect.IO
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.db.AdvisoryLock
import org.llm4s.ragbox.ingestion.IngestionLock

import javax.sql.DataSource
import scala.concurrent.duration._

/**
 * One writer per document at a time, across every server sharing the database (issue #119).
 *
 * A document's vectors, chunk store rows and registry entry are separate writes. Two writes of the
 * same document that overlap can leave the vectors from one and the registry entry from the other,
 * so the registry lists different readers from the ones search uses. Upserts, ingests and deletes
 * of a document therefore run under this lock; writes of different documents stay parallel.
 *
 * The lock is not reentrant across connections: take it once, at the outermost write, and call the
 * unlocked steps inside (see `DocumentIngestion`).
 */
trait DocumentLock {

  /** Run `work` while holding the lock of `documentId`, waiting for any other writer of it. */
  def withLock[A](documentId: String)(work: IO[A]): IO[A]
}

object DocumentLock {

  /** No coordination, for a single writer (and tests of other things). */
  val none: DocumentLock = new DocumentLock {
    def withLock[A](documentId: String)(work: IO[A]): IO[A] = work
  }

  /** How often a waiting writer retries (it polls so that it can be cancelled). */
  val RetryInterval: FiniteDuration = 50.millis

  /**
   * PostgreSQL session-level advisory locks on a connection from `connections`, held for the whole
   * write. Pass a source outside the application's pool ([[forDatabase]]): a write needs pooled
   * connections of its own, so holding one per write there could starve a small pool.
   */
  def postgres(connections: DataSource, retryInterval: FiniteDuration = RetryInterval): DocumentLock =
    new DocumentLock {
      def withLock[A](documentId: String)(work: IO[A]): IO[A] =
        AdvisoryLock.waitFor(connections, key(documentId), retryInterval).use(_ => work)
    }

  /** [[postgres]] locks, each write on its own connection to `db`, opened outside the pool. */
  def forDatabase(db: DatabaseConfig): DocumentLock = postgres(IngestionLock.dedicatedConnections(db))

  /** The upper 32 bits of every document lock key: "ragd" in ASCII (ingestion uses "ragi", migrations "ragm"). */
  private val Namespace: Long = 0x72616764L << 32

  /**
   * The advisory lock key of a document: [[Namespace]] plus the id's `String.hashCode` (fixed by
   * the Java language, so every server and version derives the same key). Two ids that collide
   * only make their writes wait for each other.
   */
  def key(documentId: String): Long = Namespace | (documentId.hashCode.toLong & 0xffffffffL)
}
