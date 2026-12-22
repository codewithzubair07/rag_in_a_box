package org.llm4s.ragbox.auth

import cats.effect.IO
import org.typelevel.log4cats.slf4j.Slf4jLogger

/**
 * Maps OIDC claims from validated ID tokens to the session's user and groups. The user is a stable
 * identity derived from the configured `claimMapping.userId` claim.
 *
 * Identity rules (see docs/oauth-security.md):
 * - `sub` (default): the principal is `"<iss>|<sub>"`; `sub` is only unique per issuer.
 * - the email claim: used only when the token asserts `email_verified = true`,
 *   otherwise the login is rejected with [[OidcError.IdentityError]].
 * - any other claim: its string value is used as-is; a missing claim rejects the login.
 */
trait ClaimMapper[F[_]]:
  /**
   * Map a validated ID token to OAuthSessionData for storage.
   */
  def mapToSessionData(
      token: ValidatedIdToken,
      sessionId: String,
      provider: String,
      sessionMaxAge: Int
  ): F[OAuthSessionData]

/**
 * Default implementation of ClaimMapper.
 */
class ClaimMapperImpl private (claimMapping: ClaimMappingConfig) extends ClaimMapper[IO]:

  /** Derive the principal identifier for a token according to `claimMapping.userId`. */
  private[auth] def resolveUserId(token: ValidatedIdToken): Either[OidcError, String] =
    val claim = claimMapping.userId
    if claim == "sub" then Right(s"${token.issuer}|${token.subject}")
    else if claim == claimMapping.email || claim == "email" then
      token.email match
        case Some(email) if token.emailVerified && email.nonEmpty => Right(email)
        case Some(_) =>
          Left(OidcError.IdentityError("Email is configured as the user id but the provider did not verify it"))
        case None => Left(OidcError.IdentityError(s"ID token is missing the '$claim' claim"))
    else
      token.rawClaims.get(claim) match
        case Some(value) if value != null && value.toString.nonEmpty => Right(value.toString)
        case _ => Left(OidcError.IdentityError(s"ID token is missing the '$claim' claim"))

  override def mapToSessionData(
      token: ValidatedIdToken,
      sessionId: String,
      provider: String,
      sessionMaxAge: Int
  ): IO[OAuthSessionData] =
    IO.fromEither(resolveUserId(token)).flatMap { userId =>
      IO.realTime.map { now =>
        val nowMs = now.toMillis
        OAuthSessionData(
          sessionId = sessionId,
          userId = userId,
          email = token.email,
          name = token.name,
          groups = token.groups,
          provider = provider,
          expiresAt = nowMs + (sessionMaxAge * 1000L),
          createdAt = nowMs
        )
      }
    }

object ClaimMapperImpl:
  def create(claimMapping: ClaimMappingConfig = ClaimMappingConfig()): IO[ClaimMapperImpl] =
    for
      logger <- Slf4jLogger.create[IO]
      _ <- logger.info(s"Created ClaimMapper for OIDC claim mapping (user id claim: ${claimMapping.userId})")
    yield new ClaimMapperImpl(claimMapping)
