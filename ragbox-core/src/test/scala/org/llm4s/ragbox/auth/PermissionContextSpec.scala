package org.llm4s.ragbox.auth

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.ragbox.service.UnavailableError
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

class PermissionContextSpec extends AnyFlatSpec with Matchers {

  private def person(id: String, groups: Set[String] = Set.empty): Principal =
    Principal(id = s"user:$id", name = id, method = AuthMethod.Oidc, isAdmin = false, externalId = Some(id), groups = groups)

  "withGroups" should "add the groups found to the sign-in's, trimmed and without blank ones" in {
    PermissionContext.withGroups(person("anna", Set("staff")), id => IO.pure(Set(s"of-$id", " eng ", "", "  ", "Eng"))).unsafeRunSync()
      .groups shouldBe Set("staff", "of-anna", "eng", "Eng")
  }

  it should "not look up administrators and access tokens" in {
    val token = Principal(id = "token:1", name = "t", method = AuthMethod.AccessToken, isAdmin = false, scopes = Some(Set(TokenScope.Query)))
    // An administrator by the sign-in's groups, or by a trusted proxy's X-Admin, is a person as well
    val principals = List(Principal.OpenModeAdmin, Principal.ApiKeyAdmin, token, person("root").copy(isAdmin = true))
    principals.foreach(p => PermissionContext.withGroups(p, _ => fail("looked up")).unsafeRunSync() shouldBe p)
  }

  it should "refuse when the lookup fails, throws or answers null" in {
    List[String => IO[Set[String]]](_ => IO.raiseError(new RuntimeException("secret")), _ => throw new RuntimeException("secret"), _ => IO.pure(null))
      .foreach { lookup =>
        val error = PermissionContext.withGroups(person("anna"), lookup(_)).attempt.unsafeRunSync().left.toOption.get
        error shouldBe an[UnavailableError]
        error.getMessage should not include "secret"
      }
  }

  it should "refuse after the limit, also when the lookup blocks and cannot be cancelled" in {
    PermissionContext.withGroups(person("anna"), _ => IO.blocking { Thread.sleep(3000); Set("eng") }, 100.millis)
      .attempt.timed.unsafeRunSync() match {
        case (took, result) =>
          result.left.toOption.get shouldBe an[UnavailableError]
          took should be < 2.seconds
      }
  }
}
