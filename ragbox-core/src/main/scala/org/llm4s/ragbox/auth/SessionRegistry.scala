package org.llm4s.ragbox.auth

/** Registry for OAuth authorization state (PKCE) and sessions */
trait SessionRegistry[F[_]]:
  /** Store PKCE authorization state during login flow */
  def storeAuthState(state: AuthorizationState): F[Unit]

  /** Retrieve and remove auth state (one-time use) */
  def getAndRemoveAuthState(state: String): F[Option[AuthorizationState]]

  /** Create a new session after successful authentication */
  def createSession(session: OAuthSessionData): F[Unit]

  /** Get session by ID */
  def getSession(sessionId: String): F[Option[OAuthSessionData]]

  /** Delete a session (logout) */
  def deleteSession(sessionId: String): F[Unit]

  /** Clean up expired state and sessions, returns count removed */
  def cleanupExpired(): F[Int]
