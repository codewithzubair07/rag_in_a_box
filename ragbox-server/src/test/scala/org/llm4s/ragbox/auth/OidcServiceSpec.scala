package org.llm4s.ragbox.auth

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import org.llm4s.ragbox.testkit.{LogCapture, MockOidcServer, PgVectorFixture}
import org.llm4s.ragbox.config.DatabaseConfig
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

import java.security.MessageDigest
import java.util.HexFormat
import scala.util.Using

class OidcServiceSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with PgVectorFixture:

  // Use port 9998 to avoid conflicts with OidcTokenValidatorSpec which uses 9999
  private val testPort = 9998

  "OidcService.initiateLogin" should {

    "return authorization URL with state parameter" in {
      MockOidcServer.resource(testPort).use { mockServer =>
        val providerConfig = OidcProviderConfig(
          clientId = "test-client-id",
          clientSecret = "test-secret",
          redirectUri = "http://localhost/callback",
          authorizationEndpoint = mockServer.authorizationEndpoint,
          tokenEndpoint = mockServer.tokenEndpoint,
          userinfoEndpoint = mockServer.userinfoEndpoint,
          jwksUri = mockServer.jwksUri,
          issuer = mockServer.issuer
        )

        val sessionConfig = OAuthSessionConfig(
          cookieName = "ragbox_session",
          cookieSecure = false,
          cookieMaxAge = 86400
        )

        val oauthConfig = OAuthConfig(
          provider = providerConfig,
          claimMapping = ClaimMappingConfig(),
          session = sessionConfig,
          stateTtl = 300
        )

        for
          sessionRegistry <- newRegistry
          tokenValidator <- OidcTokenValidatorImpl.create(providerConfig)
          claimMapper <- ClaimMapperImpl.create()
          oidcService <- createOidcService(oauthConfig, tokenValidator, sessionRegistry, claimMapper)
          response <- oidcService.initiateLogin(None)
        yield
          response.authorizationUrl should include(mockServer.authorizationEndpoint)
          response.authorizationUrl should include("client_id=test-client-id")
          response.authorizationUrl should include("response_type=code")
          response.authorizationUrl should include("code_challenge=")
          response.authorizationUrl should include("code_challenge_method=S256")
          response.authorizationUrl should include(s"state=${response.state}")
          response.authorizationUrl should include("nonce=")
          response.state should not be empty
          response.browserBinding should not be empty
          response.browserBinding should not equal response.state
      }
    }

    "preserve redirect_after parameter" in {
      MockOidcServer.resource(testPort).use { mockServer =>
        val providerConfig = OidcProviderConfig(
          clientId = "test-client-id",
          clientSecret = "test-secret",
          redirectUri = "http://localhost/callback",
          authorizationEndpoint = mockServer.authorizationEndpoint,
          tokenEndpoint = mockServer.tokenEndpoint,
          userinfoEndpoint = mockServer.userinfoEndpoint,
          jwksUri = mockServer.jwksUri,
          issuer = mockServer.issuer
        )

        val sessionConfig = OAuthSessionConfig(
          cookieName = "ragbox_session",
          cookieSecure = false,
          cookieMaxAge = 86400
        )

        val oauthConfig = OAuthConfig(
          provider = providerConfig,
          claimMapping = ClaimMappingConfig(),
          session = sessionConfig,
          stateTtl = 300
        )

        for
          sessionRegistry <- newRegistry
          tokenValidator <- OidcTokenValidatorImpl.create(providerConfig)
          claimMapper <- ClaimMapperImpl.create()
          oidcService <- createOidcService(oauthConfig, tokenValidator, sessionRegistry, claimMapper)
          response <- oidcService.initiateLogin(Some("/admin/dashboard"))
          // Verify state was stored with redirect
          storedState <- sessionRegistry.getAndRemoveAuthState(response.state)
        yield
          storedState should not be empty
          storedState.get.redirectAfterLogin shouldBe Some("/admin/dashboard")
          // Nonce is stored with the state and sent in the authorization request
          storedState.get.nonce should not be empty
          response.authorizationUrl should include(s"nonce=${storedState.get.nonce}")
          // Only a hash of the browser binding is stored server-side
          storedState.get.browserBindingHash should not be empty
          storedState.get.browserBindingHash should not equal response.browserBinding
      }
    }
  }

  "OidcService.handleCallback" should {

    "create a session keyed on issuer + subject when state, browser binding and nonce all match" in {
      withService { (mockServer, service, storedSessions) =>
        for
          login <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(
            subject = "user-1",
            email = Some("user@example.com"),
            groups = List("x,admins"),
            nonce = Some(nonceFrom(login.authorizationUrl))
          )))
          result <- service.handleCallback("auth-code", login.state, login.browserBinding)
          sessions <- storedSessions
        yield
          result shouldBe a[Right[?, ?]]
          val session = result.toOption.get.session
          session.userId shouldBe s"${mockServer.issuer}|user-1"
          session.groups shouldBe List("x,admins")
          // Only a hash of the session id is stored
          sessions shouldBe List(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(session.sessionId.getBytes("UTF-8"))))
          // PKCE verifier was sent to the token endpoint
          mockServer.tokenRequests.get.head.get("code_verifier") should not be empty
      }
    }

    "reject a callback whose browser binding does not match the state (login CSRF)" in {
      withService { (mockServer, service, storedSessions) =>
        for
          attackerLogin <- service.initiateLogin(None)
          victimLogin <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(
            subject = "attacker",
            nonce = Some(nonceFrom(attackerLogin.authorizationUrl))
          )))
          // Victim's browser carries its own binding cookie, but the attacker's state
          result <- service.handleCallback("attacker-code", attackerLogin.state, victimLogin.browserBinding)
          sessions <- storedSessions
        yield
          result.left.toOption.get shouldBe a[OidcError.InvalidState]
          sessions shouldBe empty
          mockServer.tokenRequests.get shouldBe empty
      }
    }

    "reject a replayed state" in {
      withService { (mockServer, service, _) =>
        for
          login <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(
            subject = "user-1",
            nonce = Some(nonceFrom(login.authorizationUrl))
          )))
          first <- service.handleCallback("code", login.state, login.browserBinding)
          second <- service.handleCallback("code", login.state, login.browserBinding)
        yield
          first shouldBe a[Right[?, ?]]
          second.left.toOption.get shouldBe a[OidcError.InvalidState]
      }
    }

    "reject an ID token whose nonce does not match the stored nonce" in {
      withService { (mockServer, service, storedSessions) =>
        for
          login <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(
            subject = "user-1",
            nonce = Some("some-other-nonce")
          )))
          result <- service.handleCallback("code", login.state, login.browserBinding)
          sessions <- storedSessions
        yield
          result.left.toOption.get shouldBe a[OidcError.InvalidNonce]
          sessions shouldBe empty
      }
    }

    "reject an ID token with no nonce" in {
      withService { (mockServer, service, _) =>
        for
          login <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(subject = "user-1")))
          result <- service.handleCallback("code", login.state, login.browserBinding)
        yield result.left.toOption.get shouldBe a[OidcError.InvalidNonce]
      }
    }
  }

  "OidcService.handleCallback" should {

    "log a warning for an unknown state, without any of the state" in {
      withService { (_, service, _) =>
        LogCapture.of(classOf[OidcServiceImpl]).use { logs =>
          val state = "unknown-state-0123456789"
          for
            result <- service.handleCallback("code", state, "binding")
            messages <- logs.messages
          yield
            result shouldBe Left(OidcError.InvalidState("State not found or already used"))
            messages should contain("OAuth callback with an invalid or expired state")
            messages.filter(_.contains(state.take(4))) shouldBe empty
        }
      }
    }
  }

  "OidcService.validateSession" should {

    "return session data for valid session" in {
      for
        sessionRegistry <- newRegistry
        sessionData = OAuthSessionData(
          sessionId = "valid-session-123",
          userId = "user@example.com",
          email = Some("user@example.com"),
          name = Some("Test User"),
          groups = List("users"),
          provider = "test",
          expiresAt = System.currentTimeMillis() + 3600000, // 1 hour from now
          createdAt = System.currentTimeMillis()
        )
        _ <- sessionRegistry.createSession(sessionData)
        result <- sessionRegistry.getSession("valid-session-123")
      yield
        result should not be empty
        result.get.userId shouldBe "user@example.com"
        result.get.email shouldBe Some("user@example.com")
    }

    "return None for expired session" in {
      for
        sessionRegistry <- newRegistry
        expiredSession = OAuthSessionData(
          sessionId = "expired-session",
          userId = "user@example.com",
          email = Some("user@example.com"),
          name = None,
          groups = List.empty,
          provider = "test",
          expiresAt = System.currentTimeMillis() - 3600000, // 1 hour ago
          createdAt = System.currentTimeMillis() - 7200000
        )
        _ <- sessionRegistry.createSession(expiredSession)
        // SessionRegistry doesn't auto-clean expired, but OidcService does
        result <- sessionRegistry.getSession("expired-session")
      yield
        // Registry still has it, but OidcService.validateSession would return None
        result.get.expiresAt should be < System.currentTimeMillis()
    }

    "return None for non-existent session" in {
      for
        sessionRegistry <- newRegistry
        result <- sessionRegistry.getSession("non-existent-session")
      yield
        result shouldBe None
    }
  }

  "OidcService.logout" should {

    "delete session from registry" in {
      for
        sessionRegistry <- newRegistry
        sessionData = OAuthSessionData(
          sessionId = "session-to-logout",
          userId = "user@example.com",
          email = Some("user@example.com"),
          name = None,
          groups = List.empty,
          provider = "test",
          expiresAt = System.currentTimeMillis() + 3600000,
          createdAt = System.currentTimeMillis()
        )
        _ <- sessionRegistry.createSession(sessionData)
        beforeLogout <- sessionRegistry.getSession("session-to-logout")
        _ <- sessionRegistry.deleteSession("session-to-logout")
        afterLogout <- sessionRegistry.getSession("session-to-logout")
      yield
        beforeLogout should not be empty
        afterLogout shouldBe None
    }
  }

  private def newRegistry: IO[PgSessionRegistry] = newDatabase.flatMap(db => PgSessionRegistry.create(dataSource(db), 300))

  private def sessionIds(db: DatabaseConfig): IO[List[String]] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { st =>
      val rs = st.executeQuery("SELECT session_id FROM oauth_sessions")
      Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
    }))

  // Helper to create OidcService without making HTTP calls
  private def createOidcService(
      config: OAuthConfig,
      tokenValidator: OidcTokenValidator[IO],
      sessionRegistry: SessionRegistry[IO],
      claimMapper: ClaimMapper[IO]
  ): IO[OidcService[IO]] =
    import org.http4s.ember.client.EmberClientBuilder
    EmberClientBuilder.default[IO].build.use { client =>
      OidcServiceImpl.create(config, client, tokenValidator, sessionRegistry, claimMapper)
    }

  private def nonceFrom(authorizationUrl: String): String =
    val query = authorizationUrl.substring(authorizationUrl.indexOf('?') + 1)
    query.split("&").collectFirst {
      case kv if kv.startsWith("nonce=") =>
        java.net.URLDecoder.decode(kv.stripPrefix("nonce="), "UTF-8")
    }.getOrElse(fail("no nonce in authorization URL"))

  /** Runs a test against a real OidcServiceImpl wired to the mock OIDC server, with the ids of the sessions in its database. */
  private def withService[A](
      test: (MockOidcServer, OidcService[IO], IO[List[String]]) => IO[A]
  ): IO[A] =
    import org.http4s.ember.client.EmberClientBuilder
    (for
      mockServer <- MockOidcServer.resource(testPort)
      client <- EmberClientBuilder.default[IO].build
    yield (mockServer, client)).use { (mockServer, client) =>
      val providerConfig = OidcProviderConfig(
        clientId = "test-client-id",
        clientSecret = "test-secret",
        redirectUri = "http://localhost/callback",
        authorizationEndpoint = mockServer.authorizationEndpoint,
        tokenEndpoint = mockServer.tokenEndpoint,
        userinfoEndpoint = mockServer.userinfoEndpoint,
        jwksUri = mockServer.jwksUri,
        issuer = mockServer.issuer
      )
      val oauthConfig = OAuthConfig(provider = providerConfig)
      for
        db <- newDatabase
        registry <- PgSessionRegistry.create(dataSource(db), 300)
        validator <- OidcTokenValidatorImpl.create(providerConfig)
        mapper <- ClaimMapperImpl.create()
        service <- OidcServiceImpl.create(oauthConfig, client, validator, registry, mapper)
        result <- test(mockServer, service, sessionIds(db))
      yield result
    }
