package org.llm4s.ragbox.auth

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

class ClaimMapperSpec extends AsyncWordSpec with AsyncIOSpec with Matchers:

  private val issuer = "https://idp.example.com"

  private def token(
      subject: String = "sub-123",
      email: Option[String] = Some("user@example.com"),
      emailVerified: Boolean = true,
      name: Option[String] = Some("Test User"),
      groups: List[String] = List.empty,
      rawClaims: Map[String, Any] = Map.empty
  ): ValidatedIdToken =
    ValidatedIdToken(
      subject = subject,
      email = email,
      name = name,
      groups = groups,
      issuedAt = System.currentTimeMillis(),
      expiresAt = System.currentTimeMillis() + 3600000,
      rawClaims = rawClaims,
      issuer = issuer,
      emailVerified = emailVerified
    )

  /** The session user `mapper` gives `token`; fails if it rejects the login. */
  private def userId(mapper: ClaimMapperImpl, token: ValidatedIdToken): IO[String] =
    mapper.mapToSessionData(token, sessionId = "s", provider = "p", sessionMaxAge = 60).map(_.userId)

  "ClaimMapper with default (sub) user-id mapping" should {

    "key the user on issuer + subject, not email" in {
      for
        mapper <- ClaimMapperImpl.create()
        user <- userId(mapper, token())
      yield user shouldBe s"$issuer|sub-123"
    }

    "use issuer + subject when email is not available" in {
      for
        mapper <- ClaimMapperImpl.create()
        user <- userId(mapper, token(subject = "sub-456", email = None, emailVerified = false))
      yield user shouldBe s"$issuer|sub-456"
    }

    "not let two users with the same (unverified) email collide" in {
      for
        mapper <- ClaimMapperImpl.create()
        a <- userId(mapper, token(subject = "victim"))
        b <- userId(mapper, token(subject = "attacker", emailVerified = false))
      yield (a, b) shouldBe (s"$issuer|victim", s"$issuer|attacker")
    }

    "map token to session data with issuer-qualified userId" in {
      for
        mapper <- ClaimMapperImpl.create()
        sessionData <- mapper.mapToSessionData(
          token(groups = List("users", "developers")),
          sessionId = "session-abc123",
          provider = "google",
          sessionMaxAge = 86400
        )
      yield
        sessionData.sessionId shouldBe "session-abc123"
        sessionData.userId shouldBe s"$issuer|sub-123"
        sessionData.email shouldBe Some("user@example.com")
        sessionData.name shouldBe Some("Test User")
        sessionData.groups should contain theSameElementsAs List("users", "developers")
        sessionData.provider shouldBe "google"
        sessionData.expiresAt should be > sessionData.createdAt
    }
  }

  "ClaimMapper with email user-id mapping" should {

    "use the email when email_verified is true" in {
      for
        mapper <- ClaimMapperImpl.create(ClaimMappingConfig(userId = "email"))
        user <- userId(mapper, token(emailVerified = true))
      yield user shouldBe "user@example.com"
    }

    "reject the login when email_verified is false" in {
      for
        mapper <- ClaimMapperImpl.create(ClaimMappingConfig(userId = "email"))
        result <- userId(mapper, token(emailVerified = false)).attempt
      yield result.left.toOption.get shouldBe a[OidcError.IdentityError]
    }

    "honour a renamed email claim" in {
      for
        mapper <- ClaimMapperImpl.create(ClaimMappingConfig(userId = "mail", email = "mail"))
        result <- userId(mapper, token(emailVerified = false)).attempt
      yield result.left.toOption.get shouldBe a[OidcError.IdentityError]
    }
  }

  "ClaimMapper with a custom user-id claim" should {

    "use the configured claim value" in {
      for
        mapper <- ClaimMapperImpl.create(ClaimMappingConfig(userId = "oid"))
        user <- userId(mapper, token(rawClaims = Map("oid" -> "object-id-1")))
      yield user shouldBe "object-id-1"
    }

    "reject the login when the configured claim is missing" in {
      for
        mapper <- ClaimMapperImpl.create(ClaimMappingConfig(userId = "oid"))
        result <- userId(mapper, token()).attempt
      yield result.left.toOption.get shouldBe a[OidcError.IdentityError]
    }
  }
