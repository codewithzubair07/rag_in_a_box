package org.llm4s.ragbox.testkit

import cats.effect.{IO, Resource}
import io.circe.Json
import io.circe.parser.parse
import org.http4s.server.Server

import java.net.URI
import java.net.http.{HttpClient, WebSocket}
import java.util.concurrent.{CompletableFuture, CompletionStage, ConcurrentLinkedQueue}
import scala.jdk.CollectionConverters._

/** A client of `/ws` over a real socket: the messages it got, and the code it was closed with. */
final class WebSocketClient private extends WebSocket.Listener {
  private val received = new ConcurrentLinkedQueue[String]
  private val closed = new CompletableFuture[Int]

  override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = {
    received.add(data.toString)
    ws.request(1)
    null
  }
  override def onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage[?] = {
    closed.complete(statusCode)
    null
  }

  def messages: List[Json] = received.asScala.toList.map(parse(_).fold(throw _, identity))

  /** The ingestion events of `source`: their status and message. */
  def events(source: String): List[(String, Option[String])] = messages.map(_.hcursor.downField("payload"))
    .filter(_.get[String]("source") == Right(source))
    .map(payload => (payload.get[String]("status").fold(throw _, identity), payload.get[String]("message").toOption))

  def got(source: String): Boolean = events(source).nonEmpty
  def closeCode: Option[Int] = Option.when(closed.isDone)(closed.get)
}

object WebSocketClient {
  def connect(server: Server, query: String = "", cookie: Option[String] = None): Resource[IO, WebSocketClient] =
    Resource.make(IO.fromCompletableFuture(IO {
      val client = new WebSocketClient
      val builder = HttpClient.newHttpClient().newWebSocketBuilder()
      cookie.foreach(builder.header("Cookie", _))
      builder
        .buildAsync(URI.create(s"ws://127.0.0.1:${server.address.getPort}/ws$query"), client)
        .thenApply(ws => (ws, client))
    }))((ws, _) => IO(ws.abort())).map(_._2)
}
