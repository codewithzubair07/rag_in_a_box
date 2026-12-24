package org.llm4s.ragbox.auth

import cats.effect.IO
import cats.syntax.all.*
import org.llm4s.ragbox.db.ConnectionPool
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.{ResultSet, Timestamp}
import java.util.HexFormat
import javax.sql.DataSource

/**
 * The session registry: OAuth sessions and authorization states are in the database, so every
 * server knows them, and they survive a restart.
 *
 * Tables (created by the Flyway migrations, see [[org.llm4s.ragbox.db.Migrations]]):
 * - oauth_sessions: Stores authenticated user sessions, by the hash of their id
 * - oauth_auth_state: Stores temporary PKCE authorization states
 */
class PgSessionRegistry private (
    pool: DataSource,
    stateTtlSeconds: Int,
    logger: Logger[IO]
) extends SessionRegistry[IO]:
  import PgSessionRegistry.hash

  override def storeAuthState(state: AuthorizationState): IO[Unit] =
    ConnectionPool.withConnection(pool) { conn =>
      val sql = """
        INSERT INTO oauth_auth_state (
          state, code_verifier, redirect_after_login, created_at, expires_at, nonce, browser_binding_hash
        ) VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (state) DO UPDATE SET
          code_verifier = EXCLUDED.code_verifier,
          redirect_after_login = EXCLUDED.redirect_after_login,
          created_at = EXCLUDED.created_at,
          expires_at = EXCLUDED.expires_at,
          nonce = EXCLUDED.nonce,
          browser_binding_hash = EXCLUDED.browser_binding_hash
      """
      val stmt = conn.prepareStatement(sql)
      try
        stmt.setString(1, state.state)
        stmt.setString(2, state.codeVerifier)
        stmt.setString(3, state.redirectAfterLogin.orNull)
        stmt.setTimestamp(4, new Timestamp(state.createdAt))
        stmt.setTimestamp(5, new Timestamp(state.createdAt + stateTtlSeconds * 1000L))
        stmt.setString(6, state.nonce)
        stmt.setString(7, state.browserBindingHash)
        stmt.executeUpdate()
      finally
        stmt.close()
    } *> logger.debug("Stored auth state")

  override def getAndRemoveAuthState(stateKey: String): IO[Option[AuthorizationState]] =
    // Single atomic statement: a state can only ever be consumed once, even under concurrency
    ConnectionPool.withConnection(pool) { conn =>
      val stmt = conn.prepareStatement(
        """DELETE FROM oauth_auth_state WHERE state = ?
          |RETURNING state, code_verifier, redirect_after_login, created_at, nonce, browser_binding_hash""".stripMargin
      )
      try
        stmt.setString(1, stateKey)
        val rs = stmt.executeQuery()
        if rs.next() then
          for
            nonce <- Option(rs.getString("nonce"))
            bindingHash <- Option(rs.getString("browser_binding_hash"))
          yield AuthorizationState(
            state = rs.getString("state"),
            codeVerifier = rs.getString("code_verifier"),
            redirectAfterLogin = Option(rs.getString("redirect_after_login")),
            createdAt = rs.getTimestamp("created_at").getTime,
            nonce = nonce,
            browserBindingHash = bindingHash
          )
        else None
      finally stmt.close()
    }

  override def createSession(session: OAuthSessionData): IO[Unit] =
    ConnectionPool.withConnection(pool) { conn =>
      val sql = """
        INSERT INTO oauth_sessions (
          session_id, user_id, email, name, groups, provider, expires_at, created_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (session_id) DO UPDATE SET
          user_id = EXCLUDED.user_id,
          email = EXCLUDED.email,
          name = EXCLUDED.name,
          groups = EXCLUDED.groups,
          provider = EXCLUDED.provider,
          expires_at = EXCLUDED.expires_at
      """
      val stmt = conn.prepareStatement(sql)
      try
        stmt.setString(1, hash(session.sessionId))
        stmt.setString(2, session.userId)
        stmt.setString(3, session.email.orNull)
        stmt.setString(4, session.name.orNull)
        stmt.setArray(5, conn.createArrayOf("text", session.groups.toArray[AnyRef]))
        stmt.setString(6, session.provider)
        stmt.setTimestamp(7, new Timestamp(session.expiresAt))
        stmt.setTimestamp(8, new Timestamp(session.createdAt))
        stmt.executeUpdate()
      finally
        stmt.close()
    } *> logger.info(s"Created session for user: ${session.userId}")

  override def getSession(sessionId: String): IO[Option[OAuthSessionData]] =
    ConnectionPool.withConnection(pool) { conn =>
      val sql = """
        SELECT user_id, email, name, groups, provider, expires_at, created_at
        FROM oauth_sessions
        WHERE session_id = ?
      """
      val stmt = conn.prepareStatement(sql)
      try
        stmt.setString(1, hash(sessionId))
        val rs = stmt.executeQuery()
        if rs.next() then
          Some(OAuthSessionData(
            sessionId = sessionId,
            userId = rs.getString("user_id"),
            email = Option(rs.getString("email")),
            name = Option(rs.getString("name")),
            groups = readGroups(rs),
            provider = rs.getString("provider"),
            expiresAt = rs.getTimestamp("expires_at").getTime,
            createdAt = rs.getTimestamp("created_at").getTime
          ))
        else
          None
      finally
        stmt.close()
    }

  private def readGroups(rs: ResultSet): List[String] =
    Option(rs.getArray("groups")) match
      case Some(arr) =>
        try arr.getArray.asInstanceOf[Array[AnyRef]].toList.collect { case g: String => g }
        finally arr.free()
      case None => Nil

  override def deleteSession(sessionId: String): IO[Unit] =
    ConnectionPool.withConnection(pool) { conn =>
      val stmt = conn.prepareStatement("DELETE FROM oauth_sessions WHERE session_id = ?")
      try
        stmt.setString(1, hash(sessionId))
        stmt.executeUpdate()
      finally
        stmt.close()
    } *> logger.debug("Deleted session")

  /**
   * Clean up expired sessions and auth states.
   * Should be called periodically (e.g., via a scheduled task).
   */
  def cleanupExpired(): IO[Int] =
    ConnectionPool.withConnection(pool) { conn =>
      val now = new Timestamp(System.currentTimeMillis())

      // Delete expired sessions
      val sessionStmt = conn.prepareStatement("DELETE FROM oauth_sessions WHERE expires_at < ?")
      val sessionCount = try
        sessionStmt.setTimestamp(1, now)
        sessionStmt.executeUpdate()
      finally
        sessionStmt.close()

      // Delete expired auth states
      val stateStmt = conn.prepareStatement("DELETE FROM oauth_auth_state WHERE expires_at < ?")
      val stateCount = try
        stateStmt.setTimestamp(1, now)
        stateStmt.executeUpdate()
      finally
        stateStmt.close()

      sessionCount + stateCount
    }.flatTap(count => logger.info(s"Cleaned up $count expired OAuth records"))

object PgSessionRegistry:
  /** What is stored of a session id. V12 computes the same in SQL. */
  private def hash(sessionId: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sessionId.getBytes(StandardCharsets.UTF_8)))

  /**
   * Create a PostgreSQL session registry.
   *
   * @param stateTtlSeconds lifetime of a login state (`OAuthConfig.stateTtl`)
   */
  def create(pool: DataSource, stateTtlSeconds: Int): IO[PgSessionRegistry] =
    for
      logger <- Slf4jLogger.create[IO]
      _ <- logger.info("Created PostgreSQL session registry")
    yield new PgSessionRegistry(pool, stateTtlSeconds, logger)
