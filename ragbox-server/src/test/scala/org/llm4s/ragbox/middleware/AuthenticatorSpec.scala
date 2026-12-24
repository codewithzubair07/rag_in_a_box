package org.llm4s.ragbox.middleware

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.http4s._
import org.http4s.headers.Authorization
import org.llm4s.ragbox.auth._
import org.llm4s.ragbox.config.{AuthConfig, AuthMode, BasicAuthConfig, SecurityConfig}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.{CIString, CIStringSyntax}

import java.time.Instant

class AuthenticatorSpec extends AnyFlatSpec with Matchers {

  private val root = User(7, "root", "hash", UserRole.Admin, Instant.EPOCH)
  private val token = AccessToken("id", "gateway", "rat_x", Set(TokenScope.Admin), None, Some(root.id), None, None, Instant.EPOCH)
  private val session = OAuthSessionData("s", "iss|root", None, None, List("admins"), "p", 0L, 0L)

  private def bearer(value: String) = Request[IO]().putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, value)))

  /** Every administrator credential: how it signs in, the mode, the `API_KEY` if set, and a request with it. */
  private val credentials = List[(AuthMethod, AuthMode, Option[String], Request[IO])](
    (AuthMethod.ApiKey, AuthMode.Basic, Some("key"), Request[IO]().putHeaders(Header.Raw(ci"X-API-Key", "key"))),
    (AuthMethod.AccessToken, AuthMode.Basic, None, bearer("rat_x")),
    (AuthMethod.Password, AuthMode.Basic, None, bearer("a.b.c")),
    (AuthMethod.Oidc, AuthMode.OAuth, None, Request[IO]().addCookie(OAuthSessionConfig().cookieName, "s")),
    (AuthMethod.Open, AuthMode.Open, None, Request[IO]())
  )

  private def principal(mode: AuthMode, apiKey: Option[String], request: Request[IO]): Principal =
    new Authenticator(
      SecurityConfig(
        apiKey = apiKey,
        allowAdminHeader = true,
        auth = AuthConfig(mode, BasicAuthConfig("root", None), None, "secret", true, 3600L, trustedProxyHeaders = true)
      ),
      validateAccessToken = _ => IO.pure(Some(token)),
      validateJwt = _ => TokenValidationResult.Valid(root.id, root.username, root.role, 0L, Some(root.passwordVersion)),
      lookupUser = _ => IO.pure(Some(root)),
      validateSession = Some(_ => IO.pure(Some(session))),
      oauthAdminGroups = Set("admins")
    ).authenticate(request).unsafeRunSync().toOption.get

  "Every administrator credential" should "act for a user as the same principal, which is no access token" in {
    credentials.foreach { case (method, mode, apiKey, request) =>
      def as(headers: (String, String)*) =
        principal(mode, apiKey, request.putHeaders(headers.map(h => Header.Raw(CIString(h._1), h._2))*))
      val bob = Principal("user:bob", "bob", method, isAdmin = false, externalId = Some("bob"), groups = Set("hr"),
        // Access tokens created this way go with the user whose credential it is
        ownerId = Option.when(method == AuthMethod.AccessToken || method == AuthMethod.Password)(root.id))
      withClue(s"$method: ") {
        as().isAdmin shouldBe true
        as().isToken shouldBe method == AuthMethod.AccessToken
        as("X-User-Id" -> "bob", "X-Group-Ids" -> "hr") shouldBe bob
        as("X-User-Id" -> "bob", "X-Group-Ids" -> "hr", "X-Admin" -> "true") shouldBe bob.copy(isAdmin = true)
        bob.isToken shouldBe false
      }
    }
  }
}
