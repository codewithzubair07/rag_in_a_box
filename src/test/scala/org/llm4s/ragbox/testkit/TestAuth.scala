package org.llm4s.ragbox.testkit

import cats.data.Kleisli
import cats.effect.IO
import org.http4s.{AuthedRoutes, ContextRequest, HttpRoutes}
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.routes.ErrorHandling

/**
 * Run protected routes in unit tests without the authenticator, as a fixed principal.
 *
 * Tests of the authenticator itself, and of the whole middleware stack, go through
 * `RagboxApp` instead (see `AuthStackSpec`).
 */
object TestAuth {

  export TestPrincipals.*

  /** `routes` as `principal`, with the application's error handling (see `ErrorHandling`). */
  def as(principal: Principal)(routes: AuthedRoutes[Principal, IO]): HttpRoutes[IO] =
    ErrorHandling(Kleisli(req => routes(ContextRequest(principal, req))))

  extension (routes: AuthedRoutes[Principal, IO]) {
    def asAdmin: HttpRoutes[IO] = as(Admin)(routes)
    def asPrincipal(principal: Principal): HttpRoutes[IO] = as(principal)(routes)
  }
}
