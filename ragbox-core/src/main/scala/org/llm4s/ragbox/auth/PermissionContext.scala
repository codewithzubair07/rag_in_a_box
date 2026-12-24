package org.llm4s.ragbox.auth

import cats.effect.IO
import cats.syntax.all._
import org.llm4s.rag.permissions.{ExternalPrincipal, PrincipalStore, UserAuthorization}
import org.llm4s.ragbox.api.GroupLookup
import org.llm4s.ragbox.service.UnavailableError
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger

import scala.concurrent.duration._

/**
 * The collection-permission identity (`UserAuthorization`) of an authenticated [[Principal]].
 *
 * Identity always comes from the principal, never from request headers. (With
 * `AUTH_TRUSTED_PROXY_HEADERS=true` the authenticator itself may turn `X-User-Id` /
 * `X-Group-Ids` from an administrator credential into the principal; see
 * `middleware.Authenticator`.)
 *
 *  - administrators: `UserAuthorization.Admin` (every collection)
 *  - users (password, OIDC, trusted-proxy): their user principal and groups, created in the
 *    principal store on first use
 *  - access tokens: `Admin`, because a token's reach is limited by its collection restriction
 *    and scopes instead (both checked by the routes)
 */
object PermissionContext {

  private val logger: Logger[IO] = Slf4jLogger.getLoggerFromName[IO]("org.llm4s.ragbox.auth.PermissionContext")

  /** How long a [[GroupLookup]] may take. Its documentation names this limit. */
  private val GroupLookupLimit: FiniteDuration = 5.seconds

  /**
   * `principal` with the groups `lookup` finds added to its own, if its permissions depend on groups:
   * administrators and access tokens are not looked up. A lookup that fails or takes longer than `limit`
   * is an [[UnavailableError]], as going on without the groups would answer wrongly.
   */
  def withGroups(principal: Principal, lookup: GroupLookup, limit: FiniteDuration = GroupLookupLimit): IO[Principal] =
    principal.externalId.filterNot(_ => principal.isAdmin || principal.isToken).fold(IO.pure(principal)) { userId =>
      IO.defer(lookup.groupsOf(userId))
        .map(found => principal.copy(groups = principal.groups ++ found.map(_.trim).filter(_.nonEmpty)))
        // Not a plain timeout: that would wait for a blocking call that cannot be cancelled
        .timeoutAndForget(limit)
        .handleErrorWith(e =>
          logger.error(e)(s"Looking up the groups of user '$userId' failed; the request is refused") *>
            IO.raiseError(UnavailableError("Your permissions could not be checked. Try again later")))
    }

  def authorization(principal: Principal, principals: PrincipalStore): IO[UserAuthorization] =
    if (principal.isAdmin || principal.isToken) IO.pure(UserAuthorization.Admin)
    else
      principal.externalId match {
        case None => IO.pure(UserAuthorization.Anonymous)
        case Some(userId) =>
          for {
            user <- resolve(principals, ExternalPrincipal.User(userId))
            groups <- principal.groups.toList.sorted.traverse(g => resolve(principals, ExternalPrincipal.Group(g)))
          } yield UserAuthorization.forUser(user, groups.toSet)
      }

  /** The user id recorded with queries (analytics). */
  def userId(principal: Principal): String = principal.externalId.getOrElse(principal.id)

  private def resolve(principals: PrincipalStore, external: ExternalPrincipal) =
    IO.blocking(principals.getOrCreate(external)).flatMap(r =>
      IO.fromEither(r.left.map(e => new RuntimeException(s"Failed to resolve principal $external: ${e.message}")))
    )
}
