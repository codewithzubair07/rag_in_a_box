package org.llm4s.ragbox.middleware

import cats.data.Kleisli
import cats.effect.IO
import fs2.Stream
import org.http4s.{HttpApp, Method, Request, Status}
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.metrics.AppMetrics.record
import org.llm4s.ragbox.routes.RouteTemplates

/**
 * Counts and times requests, by route template, method and status.
 *
 * The duration of a request ends when its response is ready. A streamed response (one without a
 * length, such as an answer's Server-Sent Events) ends with its stream: sent, failed, or cancelled
 * because the client is gone. It is in progress until then. A WebSocket counts as its handshake.
 */
object HttpMetrics {

  // Anything can be sent as a method, so it is a label only when it is one of these
  private val methods: Set[Method] =
    Set(Method.GET, Method.HEAD, Method.POST, Method.PUT, Method.PATCH, Method.DELETE, Method.OPTIONS)

  def apply(metrics: AppMetrics)(app: HttpApp[IO]): HttpApp[IO] =
    Kleisli { (request: Request[IO]) =>
      val route = RouteTemplates.of(request.method, request.uri.path)
      val method = if (methods(request.method)) request.method.name else "other"
      val enter = record(metrics.httpInProgress.labelValues(route, method).inc())
      val leave = record(metrics.httpInProgress.labelValues(route, method).dec())
      def count(status: Status) = record(metrics.httpRequests.labelValues(route, method, status.code.toString).inc())

      IO.monotonic.flatMap { started =>
        val observe = IO.monotonic.flatMap { now =>
          record(metrics.httpDuration.labelValues(route, method).observe((now - started).toNanos / 1e9))
        }
        enter.bracket(_ => app(request))(_ => leave)
          // The server answers an error that gets this far with a 500
          .onError { case _ => count(Status.InternalServerError) *> observe }
          .flatMap { response =>
            // http4s marks an accepted WebSocket with this status; the server sends 101
            val webSocket = response.status == Status.NotImplemented
            val streamed = response.contentLength.isEmpty && response.status.isEntityAllowed && !webSocket
            count(if (webSocket) Status.SwitchingProtocols else response.status) *> (
              // Entered again by the stream itself: the server may never start it, if the client is gone by then
              if (streamed) IO.pure(response.withBodyStream(Stream.bracket(enter)(_ => leave *> observe) >> response.body))
              else observe.as(response)
            )
          }
      }
    }
}
