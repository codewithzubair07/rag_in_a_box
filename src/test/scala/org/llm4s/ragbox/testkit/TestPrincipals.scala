package org.llm4s.ragbox.testkit

import org.llm4s.ragbox.auth.{AuthMethod, Principal}

/** Principals for tests, without signing in. */
object TestPrincipals {

  /** An administrator (what open mode gives every request). */
  val Admin: Principal = Principal.OpenModeAdmin

  /** A non-admin user. */
  def user(name: String, groups: Set[String] = Set.empty): Principal =
    Principal(
      id = s"user:$name",
      name = name,
      method = AuthMethod.Password,
      isAdmin = false,
      externalId = Some(name),
      groups = groups
    )

  /** A `rat_` access token principal. */
  def token(scopes: Set[String], collections: Option[Set[String]] = None): Principal =
    Principal(
      id = "token:test",
      name = "test-token",
      method = AuthMethod.AccessToken,
      isAdmin = scopes.contains("admin"),
      scopes = Some(scopes),
      collections = collections
    )
}
