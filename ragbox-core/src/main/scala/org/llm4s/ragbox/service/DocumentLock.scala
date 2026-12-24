package org.llm4s.ragbox.service

import cats.effect.{IO, Resource}
import cats.effect.std.{Mutex, Semaphore}
import cats.syntax.all._
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import com.zaxxer.hikari.metrics.MetricsTrackerFactory
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.db.AdvisoryLock
import org.llm4s.ragbox.registry.DocumentEntry

import javax.sql.DataSource
import scala.concurrent.duration._

/**
 * A condition on a document's registry entry (`None`: not registered), run once its lock is held
 * and before anything is written. It raises to stop the write: what was true before the write
 * waited for the lock may no longer be.
 */
type DocumentCheck = Option[DocumentEntry] => IO[Unit]

object DocumentCheck {
  val none: DocumentCheck = _ => IO.unit

  /** Stop if the document is no longer the one that was `picked`; that it was indexed meanwhile does not matter. */
  def unchanged(picked: DocumentEntry): DocumentCheck = current => {
    def sameIndex(e: DocumentEntry) =
      e.copy(chunkCount = picked.chunkCount, waitingSince = picked.waitingSince, indexingError = picked.indexingError)
    IO.raiseWhen(current.exists(sameIndex(_) != picked))(ConflictError(s"Document '${picked.documentId}' changed meanwhile"))
  }

  /** Stop if the document now belongs to another source, or to none. */
  def ownedBy(sourceId: String): DocumentCheck = current =>
    IO.raiseWhen(current.exists(!_.sourceId.contains(sourceId)))(ConflictError(s"The document no longer belongs to '$sourceId'"))
}

/**
 * One writer per document at a time, across every server sharing the database (issue #119).
 *
 * A document's vectors, chunk store rows and registry entry are separate writes. Two writes of the
 * same document that overlap can leave the vectors from one and the registry entry from the other,
 * so the registry lists different readers from the ones search uses. Upserts, ingests and deletes
 * of a document therefore run under this lock; writes of different documents stay parallel.
 *
 * Deleting every document changes the same stores, so it runs with no write in progress
 * ([[withAllLocked]], issue #130). Servers from before that do not take part in it.
 *
 * If the lock's connection drops during a write, PostgreSQL releases the lock and the write carries
 * on without it. See `DocumentIngestion` for what keeps an older version from replacing a newer one then.
 *
 * The lock is not reentrant: take it once, at the outermost write, and call the
 * unlocked steps inside (see `DocumentIngestion`).
 */
trait DocumentLock {

  /** Run `work` while holding the lock of `documentId`, waiting for any other writer of it. */
  def withLock[A](documentId: String)(work: IO[A]): IO[A]

  /** Run `work` while holding the lock of `documentId` if nobody else has it, otherwise not at all (`None`). */
  def tryLock[A](documentId: String)(work: IO[A]): IO[Option[A]]

  /** Run `work` while no document is written: after the writes in progress, and before any that come later. */
  def withAllLocked[A](work: IO[A]): IO[A]

  /** Release what the lock holds, such as its connections. */
  def close(): IO[Unit] = IO.unit
}

object DocumentLock {

  /** No coordination, for a single writer (and tests of other things). */
  val none: DocumentLock = new DocumentLock {
    def withLock[A](documentId: String)(work: IO[A]): IO[A] = work
    def tryLock[A](documentId: String)(work: IO[A]): IO[Option[A]] = work.map(Some(_))
    def withAllLocked[A](work: IO[A]): IO[A] = work
  }

  /** How often a waiting writer retries (it polls so that it can be cancelled). */
  val RetryInterval: FiniteDuration = 50.millis

  /** How many in-process queues document ids are spread over. */
  private val Stripes = 256

  /**
   * PostgreSQL session-level advisory locks, each held on a connection from `connections` for the
   * whole write. A writer first queues in this process behind other writers of the document, then
   * waits for one of `permits`, and only then takes a connection, so waiting writers hold none.
   * The connections must not come from the application's pool: a write needs pooled connections
   * of its own, so holding one per write there could starve a small pool.
   *
   * On the same connection, a writer then takes [[AllDocuments]] shared, and [[withAllLocked]] takes
   * it exclusively. Nobody can deadlock: whoever holds [[AllDocuments]] waits for no other lock.
   * [[AllDocumentsGate]] keeps later writers out while [[withAllLocked]] waits for the earlier ones,
   * so that it gets its turn however busy the servers are.
   */
  def postgres(
    connections: DataSource,
    permits: Int,
    onClose: IO[Unit] = IO.unit,
    retryInterval: FiniteDuration = RetryInterval
  ): IO[DocumentLock] =
    (Mutex[IO].replicateA(Stripes).map(_.toVector), Semaphore[IO](permits.toLong)).mapN { (stripes, running) =>
      new DocumentLock {
        def withLock[A](documentId: String)(work: IO[A]): IO[A] =
          stripes(Math.floorMod(documentId.hashCode, Stripes)).lock.surround(
            running.permit.surround(
              AdvisoryLock.waitFor(connections, key(documentId), retryInterval)
                .flatMap(AdvisoryLock.waitOnShared(connections, _, AllDocuments, AllDocumentsGate, retryInterval))
                .surround(work)
            )
          )

        // Not through the queue in this process: writers that wait there hold no lock
        def tryLock[A](documentId: String)(work: IO[A]): IO[Option[A]] =
          Resource.make(running.tryAcquire)(IO.whenA(_)(running.release)).use {
            case false => IO.none
            case true => AdvisoryLock.tryAll(connections, Seq(key(documentId))).use {
              case Left(_) => IO.none
              case Right(conn) =>
                AdvisoryLock.waitOnShared(connections, conn, AllDocuments, AllDocumentsGate, retryInterval).surround(work).map(Some(_))
            }
          }

        def withAllLocked[A](work: IO[A]): IO[A] =
          running.permit.surround(
            AdvisoryLock.waitFor(connections, AllDocumentsGate, retryInterval)
              .flatMap(AdvisoryLock.waitOn(connections, _, AllDocuments, retryInterval))
              .surround(work)
          )

        override def close(): IO[Unit] = onClose
      }
    }

  /** [[postgres]] locks over a pool of their own to `db`, of `db.poolSize` connections. */
  def forDatabase(db: DatabaseConfig, tracker: Option[MetricsTrackerFactory] = None): IO[DocumentLock] =
    IO.blocking(connectionPool(db, tracker)).flatMap(pool => postgres(pool, db.poolSize, IO.blocking(pool.close())))

  private def connectionPool(db: DatabaseConfig, tracker: Option[MetricsTrackerFactory]): HikariDataSource = {
    val config = new HikariConfig()
    config.setJdbcUrl(db.connectionString)
    config.setUsername(db.effectiveUser)
    config.setPassword(db.effectivePassword.reveal)
    config.setDriverClassName("org.postgresql.Driver")
    config.setMaximumPoolSize(db.poolSize)
    config.setMinimumIdle(0)
    config.setIdleTimeout(60000)
    config.setPoolName("ragbox-document-lock")
    tracker.foreach(config.setMetricsTrackerFactory)
    config.addDataSourceProperty("ApplicationName", "ragbox-document-lock")
    config.addDataSourceProperty("tcpKeepAlive", "true")
    new HikariDataSource(config)
  }

  /** The upper 32 bits of every document lock key: "ragd" in ASCII (ingestion uses "ragi", migrations "ragm"). */
  private val Namespace: Long = 0x72616764L << 32

  /**
   * The advisory lock key of a document: [[Namespace]] plus the id's `String.hashCode` (fixed by
   * the Java language, so every server and version derives the same key). Two ids that collide
   * only make their writes wait for each other.
   */
  def key(documentId: String): Long = Namespace | (documentId.hashCode.toLong & 0xffffffffL)

  /** Held shared by every write and exclusively by [[DocumentLock.withAllLocked]]: "raga" in ASCII, then 0. */
  private val AllDocuments: Long = 0x72616761L << 32

  /** Held by [[DocumentLock.withAllLocked]] while it waits for [[AllDocuments]] and has it. */
  private val AllDocumentsGate: Long = AllDocuments | 1
}
