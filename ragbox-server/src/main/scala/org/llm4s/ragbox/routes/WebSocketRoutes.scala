package org.llm4s.ragbox.routes

import cats.effect.{IO, Ref, Unique}
import cats.effect.std.Queue
import cats.syntax.all._
import fs2.{Pipe, Stream}
import io.circe.syntax._
import io.circe.{Encoder, Json}
import org.http4s._
import org.http4s.dsl.io._
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.config.CorsConfig
import org.llm4s.ragbox.ingestion.IngestionEvent
import org.llm4s.ragbox.middleware.Authenticator.AuthFailure
import org.typelevel.ci.CIStringSyntax
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger

import scala.concurrent.duration._

/**
 * WebSocket endpoint (`GET /ws`) for real-time updates: ingestion progress and stats.
 *
 * The endpoint is behind the authenticator like every other API route. Browsers cannot set
 * headers on a WebSocket handshake, so besides the OIDC session cookie the authenticator also
 * accepts `?access_token=<token>` on this path only.
 *
 * Browsers send the session cookie on a cross-site WebSocket handshake too, and WebSockets are
 * not subject to CORS, so the handshake's `Origin` is checked here (cross-site WebSocket
 * hijacking): it must be the server's own origin or one allowed by the CORS configuration
 * (`ALLOWED_ORIGINS`), otherwise the handshake is refused with 403. Clients that send no
 * `Origin` (non-browser clients) authenticate with a token like on any other route.
 *
 * Messages are server-to-client JSON `{"type", "payload", "timestamp"}`; client messages are
 * ignored. Every message goes to administrators only, like the endpoints that serve the same data;
 * other clients stay connected and get the heartbeat.
 *
 * With each heartbeat the handshake is authenticated again: an open connection has no more rights
 * than a new one would get.
 */
object WebSocketRoutes {

  private val logger: Logger[IO] = Slf4jLogger.getLoggerFromName[IO]("org.llm4s.ragbox.routes.WebSocketRoutes")

  /** Frames buffered per client; when a slow client's buffer is full, new messages are dropped. */
  val ClientBufferSize: Int = 256

  /** How often a client is pinged and its credentials are checked again. */
  val Heartbeat: FiniteDuration = 30.seconds

  /** Close code for a client whose credentials are no longer valid (IANA registry: "Unauthorized"). */
  val UnauthorizedCode: Int = 3000

  /** How long a check may take before the client gets no more messages until it is answered. */
  private val CheckPatience: FiniteDuration = 10.seconds

  // Message types for WebSocket communication
  case class WSMessage(
    `type`: String,
    payload: Json,
    timestamp: String = java.time.Instant.now().toString
  )

  object WSMessage {
    implicit val encoder: Encoder[WSMessage] = Encoder.forProduct3("type", "payload", "timestamp")(m =>
      (m.`type`, m.payload, m.timestamp)
    )
  }

  /**
   * Fan-out of server messages to the connected clients.
   *
   * Each client has a bounded queue; [[broadcastToAdmins]] never blocks on a slow client (it drops
   * the message for that client instead). A client is removed when its connection closes.
   */
  final class BroadcastHub private (subscribers: Ref[IO, Map[Unique.Token, Subscriber]]) {

    def broadcastToAdmins(message: WSMessage): IO[Unit] = {
      val frame = WebSocketFrame.Text(message.asJson.noSpaces)
      subscribers.get.flatMap(_.values.filter(_.isAdmin).toList.traverse_(_.queue.tryOffer(frame).void))
    }

    /** Whether anybody would get a message. */
    def hasAdmins: IO[Boolean] = subscribers.get.map(_.values.exists(_.isAdmin))

    /** Register a client's queue; returns the key to [[unsubscribe]] it with. */
    def subscribe(queue: Queue[IO, WebSocketFrame], isAdmin: Boolean): IO[Unique.Token] =
      IO.unique.flatTap(token => subscribers.update(_ + (token -> Subscriber(queue, isAdmin))))

    /** Whether the client gets messages from now on; a client that does not also loses those still in its queue. */
    def setAdmin(token: Unique.Token, isAdmin: Boolean): IO[Unit] =
      subscribers.updateAndGet(_.updatedWith(token)(_.map(_.copy(isAdmin = isAdmin))))
        .flatMap(_.get(token).filterNot(_.isAdmin).traverse_(_.queue.tryTakeN(None)))

    def unsubscribe(token: Unique.Token): IO[Unit] =
      subscribers.update(_ - token)

    def subscriberCount: IO[Int] = subscribers.get.map(_.size)
  }

  /** A connected client; `isAdmin` is as of its last check. */
  private final case class Subscriber(queue: Queue[IO, WebSocketFrame], isAdmin: Boolean)

  object BroadcastHub {
    def create: IO[BroadcastHub] =
      Ref.of[IO, Map[Unique.Token, Subscriber]](Map.empty).map(new BroadcastHub(_))
  }

  /**
   * Whether a handshake's `Origin` may open the WebSocket: no `Origin` (not a browser), the
   * server's own origin (the `Origin` host and port equal the `Host`, or `X-Forwarded-Host` set
   * by a reverse proxy; a page cannot set either on a handshake), or an origin `cors` allows.
   * The scheme is not compared, so a TLS-terminating proxy in front of the server still counts as
   * same-origin.
   */
  def originAllowed(req: Request[IO], cors: CorsConfig): Boolean =
    req.headers.get(ci"Origin").map(_.head.value.trim) match {
      case None => true
      case Some(origin) =>
        val originAuthority = Option.when(origin.contains("://"))(origin.split("://", 2)(1).stripSuffix("/"))
        val requestAuthorities =
          (req.headers.get(ci"X-Forwarded-Host").toList.flatMap(_.toList.flatMap(_.value.split(','))) ++
            req.headers.get(ci"Host").toList.flatMap(_.toList.map(_.value))).map(_.trim).filter(_.nonEmpty)
        val secure = origin.toLowerCase.startsWith("https://") || origin.toLowerCase.startsWith("wss://")
        val sameOrigin = originAuthority.exists { o =>
          val expected = normaliseAuthority(o, secure)
          // The request side's scheme is unknown behind a TLS-terminating proxy: accept either default port
          requestAuthorities.exists(h =>
            normaliseAuthority(h, secure = false) == expected || normaliseAuthority(h, secure = true) == expected
          )
        }
        sameOrigin || cors.allows(origin)
    }

  /** Lower-cased `host[:port]` without the scheme's default port. */
  private def normaliseAuthority(authority: String, secure: Boolean): String = {
    val a = authority.trim.toLowerCase
    a.stripSuffix(if (secure) ":443" else ":80")
  }

  /** @param authenticate checks a handshake's credentials ([[org.llm4s.ragbox.middleware.Authenticator.authenticate]]) */
  def routes(
    wsb: WebSocketBuilder2[IO],
    hub: BroadcastHub,
    cors: CorsConfig,
    authenticate: Request[IO] => IO[Either[AuthFailure, Principal]]
  ): AuthedRoutes[Principal, IO] = AuthedRoutes.of[Principal, IO] {
    case authed @ GET -> Root / "ws" as _ if !originAllowed(authed.req, cors) =>
      Authz.forbidden("WebSocket origin not allowed")

    case authed @ GET -> Root / "ws" as principal =>
      for {
        clientQueue <- Queue.bounded[IO, WebSocketFrame](ClientBufferSize)
        token <- hub.subscribe(clientQueue, principal.isAdmin)

        pause = hub.setAdmin(token, isAdmin = false)
        check = (IO.sleep(CheckPatience) *> pause).background.surround(authenticate(authed.req).attempt).flatMap {
          case Right(Right(current)) => hub.setAdmin(token, current.isAdmin) *> clientQueue.tryOffer(WebSocketFrame.Ping()).void
          case Right(Left(_)) => pause *> hub.unsubscribe(token) *> clientQueue.offer(UnauthorizedClose)
          // Most likely the database is down. Closing would only make every client reconnect to that
          case Left(e) =>
            pause *> clientQueue.tryOffer(WebSocketFrame.Ping()) *>
              logger.warn(s"Could not check a WebSocket client's credentials; it gets no messages until that works: ${e.getMessage}")
        }

        // The checks run beside the messages, so a client that stops reading cannot hold them up.
        // Leaving the hub however the stream ends
        sendStream = Stream.fromQueueUnterminated(clientQueue)
          .takeThrough(_ != UnauthorizedClose)
          .concurrently(Stream.repeatEval(IO.sleep(Heartbeat) *> check))
          .onFinalize(hub.unsubscribe(token))

        // Client messages are not used
        receiveStream: Pipe[IO, WebSocketFrame, Unit] = _.drain

        response <- wsb
          .withOnClose(hub.unsubscribe(token))
          .build(sendStream, receiveStream)
      } yield response
  }

  private val UnauthorizedClose: WebSocketFrame =
    WebSocketFrame.Close(UnauthorizedCode, "Unauthorized").fold(throw _, identity)

  // Helper to create stats update message
  def statsUpdate(documentCount: Int, chunkCount: Int, collectionCount: Int): WSMessage =
    WSMessage(
      "stats_update",
      Json.obj(
        "documentCount" -> Json.fromInt(documentCount),
        "chunkCount" -> Json.fromInt(chunkCount),
        "collectionCount" -> Json.fromInt(collectionCount)
      )
    )

  // Helper to create ingestion progress message
  def ingestionProgress(source: String, status: String, progress: Double, message: Option[String] = None): WSMessage =
    WSMessage(
      "ingestion_progress",
      Json.obj(
        "source" -> Json.fromString(source),
        "status" -> Json.fromString(status),
        "progress" -> Json.fromDoubleOrNull(progress),
        "message" -> message.map(Json.fromString).getOrElse(Json.Null)
      )
    )

  def ingestionProgress(event: IngestionEvent): WSMessage =
    ingestionProgress(event.source, event.status, event.progress, event.message)
}
