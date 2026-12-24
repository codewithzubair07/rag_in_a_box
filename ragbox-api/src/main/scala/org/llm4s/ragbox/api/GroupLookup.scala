package org.llm4s.ragbox.api

import cats.effect.IO

/**
 * The groups of a user, from a system outside the sign-in: a directory, an HR system.
 *
 * '''What the groups do.''' They are added to those from the sign-in (the OIDC claim, or `X-Group-Ids` of a
 * trusted proxy), and never replace or remove one. They decide which collections and documents the user
 * may use. They never make anyone an administrator: `OAUTH_ADMIN_GROUPS` looks at the sign-in's groups only.
 *
 * '''When it is called.''' Once for each authenticated HTTP request of a user, before the request is handled,
 * and all of the request uses the result. ragbox keeps nothing for the next request, so a removed group
 * counts from then on; an answer that is being streamed is finished. An implementation that is slow or
 * expensive should cache, and by that decides how late a removal counts. It is called concurrently.
 *
 * It is not called for administrators, access tokens and anonymous requests, whose rights do not depend
 * on groups, nor for the WebSocket `/ws`, which sends users nothing that does.
 *
 * '''When it fails.''' If it raises an error, or has not answered within 5 seconds, the request is refused
 * with a 503. It is never treated as "no groups". The error is logged and not shown to the client. So raise
 * an error when the other system cannot be asked, and return an empty set only for a user who has no groups
 * there, or whom it does not know. After 5 seconds the lookup is cancelled, but a blocking call in
 * `IO.blocking` keeps its thread until it returns: use `IO.interruptible`, or give the client a timeout.
 */
trait GroupLookup {

  /**
   * The names of the groups `userId` is in.
   *
   * @param userId the user as document permissions name them, without the `user:` in front
   *               (`readableBy: ["user:anna"]` is `anna`):
   *                - signed in with a password: the username
   *                - signed in with OIDC: what `OAUTH_CLAIM_USER_ID` selects, by default
   *                  `<issuer>|<subject>`, or the verified e-mail address
   *                - named by a trusted proxy: the value of `X-User-Id`
   * @return names as permissions use them, without the `group:` in front. Spaces around a name are removed
   *         and blank names ignored, as in `X-Group-Ids`. Otherwise a name is taken as it is, and must be
   *         spelled like the one in the permissions, upper and lower case included. ragbox records each name
   *         as a principal, so return the groups that matter for documents rather than hundreds
   */
  def groupsOf(userId: String): IO[Set[String]]
}
