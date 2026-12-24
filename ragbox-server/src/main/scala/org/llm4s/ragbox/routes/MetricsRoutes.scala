package org.llm4s.ragbox.routes

import cats.effect.IO
import org.http4s._
import org.http4s.dsl.io._
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.metrics.AppMetrics

/**
 * Prometheus metrics ([[AppMetrics]]) in the text format at /metrics.
 *
 * [[authedRoutes]] (the default, `METRICS_REQUIRE_AUTH=true`) serve administrators only, e.g.
 * a scraper sending `Authorization: Bearer <API_KEY>`; [[routes]] are public, on the main port or,
 * alone, on the metrics port (`METRICS_PORT`).
 */
object MetricsRoutes {

  /** Public `GET /metrics` (`METRICS_REQUIRE_AUTH=false`, or the metrics port). */
  def routes(metrics: AppMetrics): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "metrics" => respond(metrics)
  }

  /** `GET /metrics` for administrators only. */
  def authedRoutes(metrics: AppMetrics): AuthedRoutes[Principal, IO] = AuthedRoutes.of[Principal, IO] {
    case GET -> Root / "metrics" as principal => Authz.requireAdmin(principal)(respond(metrics))
  }

  private def respond(metrics: AppMetrics): IO[Response[IO]] =
    metrics.scrape.flatMap(Ok(_)).map(_.withContentType(headers.`Content-Type`(MediaType.text.plain)))
}
