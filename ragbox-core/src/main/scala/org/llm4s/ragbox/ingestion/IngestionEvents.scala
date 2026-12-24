package org.llm4s.ragbox.ingestion

import cats.effect.{IO, Resource}
import cats.syntax.all._
import io.circe.Codec
import io.circe.parser.decode
import io.circe.syntax._
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.db.ConnectionPool
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory

import java.sql.{Connection, SQLException}
import java.util.UUID
import javax.sql.DataSource
import scala.concurrent.duration._
import scala.util.Using

/**
 * Passes [[IngestionEvent]]s to the other servers on the same database, with PostgreSQL's `LISTEN` / `NOTIFY`.
 *
 * They are hints, not records: an event is lost for a server that is not connected at that moment, and what a run did
 * is in [[IngestionHistory]]. Any role that may connect to the database can listen and notify, so error messages are
 * masked as in the history, and what arrives is taken for no more than an event to show.
 *
 * @param connections for [[listen]], which holds one all the time: not the application's pool
 * @param server      tells this server's own events from the others'
 */
final class IngestionEvents(pool: DataSource, connections: DataSource, server: String = UUID.randomUUID().toString) {
  import IngestionEvents._

  private val logger = LoggerFactory.getLogger(getClass)

  /** Send `event` to the other servers. Never fails; PostgreSQL refuses one of 8,000 bytes or more, which only a very long name reaches. */
  def publish(event: IngestionEvent): IO[Unit] = {
    val masked = event.copy(
      source = UrlPolicy.maskDocumentId(event.source),
      message = event.message.map(UrlPolicy.maskError(event.source, _))
    )
    ConnectionPool.withConnection(pool) { conn =>
      Using.resource(conn.prepareStatement("SELECT pg_notify(?, ?)")) { stmt =>
        stmt.setString(1, Channel)
        stmt.setString(2, Sent(server, masked).asJson.noSpaces)
        stmt.execute()
      }
    }.void.handleErrorWith(e => warn(s"Could not tell the other servers about an ingestion run (${event.status}): ${e.getMessage}"))
  }

  /**
   * While in use, pass the other servers' events to `receive`, one after the other. A lost connection is opened again
   * every `retryEvery` until that works.
   */
  def listen(receive: IngestionEvent => IO[Unit], retryEvery: FiniteDuration = 5.seconds): Resource[IO, Unit] = {
    def session(conn: Connection): IO[Nothing] = {
      // Short waits, as a cancelled one still has to end
      val next = IO.blocking(Option(conn.unwrap(classOf[PGConnection]).getNotifications(PollMillis)).toList.flatten)
        .flatMap(_.traverse_(n => decode[Sent](n.getParameter).toOption.filter(s => s.server != server && Statuses(s.event.status)).traverse_(s =>
          receive(s.event).handleErrorWith(e => warn(s"Could not pass on an ingestion event of another server: ${e.getMessage}")))))
      // Without it, nobody would notice a connection whose other end is gone
      val alive = IO.blocking(conn.isValid(TimeoutSeconds)).flatMap(IO.raiseUnless(_)(new SQLException("the connection is lost")))
      IO.blocking(Using.resource(conn.createStatement())(_.execute(s"LISTEN $Channel"))) *> (next.replicateA_(PollsPerCheck) *> alive).foreverM
    }
    (Resource.fromAutoCloseable(IO.blocking(connections.getConnection())).use(session)
      .handleErrorWith(e => warn(s"Not receiving the ingestion events of other servers, trying again in $retryEvery: ${e.getMessage}")) *>
      IO.sleep(retryEvery)).foreverM.background.void
  }

  private def warn(message: String): IO[Unit] = IO(logger.warn(message))
}

object IngestionEvents {

  /** Events between servers on `db`, received on a connection of their own. */
  def forDatabase(pool: DataSource, db: DatabaseConfig): IngestionEvents = {
    val connections = IngestionLock.dedicatedConnections(db)
    connections.setApplicationName(ApplicationName)
    connections.setSocketTimeout(TimeoutSeconds)
    new IngestionEvents(pool, connections)
  }

  val ApplicationName: String = "ragbox-events"

  /** The notification channel. Servers of different versions share it, so its payload can only grow. */
  val Channel: String = "ragbox_ingestion_events"

  private val Statuses = Set("running", "completed", "failed")

  private val PollMillis = 500
  private val PollsPerCheck = 20
  private val TimeoutSeconds = 10

  private final case class Sent(server: String, event: IngestionEvent) derives Codec.AsObject
  private given Codec.AsObject[IngestionEvent] = io.circe.generic.semiauto.deriveCodec
}
