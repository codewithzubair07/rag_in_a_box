package org.llm4s.ragbox.routes

import cats.effect.IO
import org.llm4s.rag.permissions.{CollectionPattern, UserAuthorization}
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.registry.{CollectionScope, DocumentEntry}
import org.llm4s.ragbox.service.RAGService
import org.llm4s.ragbox.service.RagPipelines.blockingResult

/**
 * What a caller may see and change: the collections `collection` admits and, in them, the
 * documents whose `readableBy` admits `auth`.
 */
final case class Access(collection: CollectionScope, auth: UserAuthorization) {
  def document(entry: DocumentEntry): Boolean = collection(Access.collectionOf(entry)) && entry.readableTo(auth)
}

object Access {

  /** Every document of every collection. */
  val All: Access = Access(CollectionScope.All, UserAuthorization.Admin)

  /** Collection of a registered document (documents without one live in the default collection). */
  def collectionOf(entry: DocumentEntry): String =
    entry.collection.getOrElse(RAGService.DefaultCollection)

  /**
   * Which collections and documents `principal` may see and change:
   *  - administrators: all
   *  - access tokens: every document in their collection restriction
   *  - other users: what a search as them can find, within the collection restriction of an admin
   *    token acting for them
   */
  def of(ragService: RAGService, principal: Principal): IO[Access] =
    if (principal.isAdmin) IO.pure(All)
    else if (principal.isToken) IO.pure(Access(principal.collectionScope, UserAuthorization.Admin))
    else
      for {
        auth <- ragService.authorizationFor(principal)
        accessible <- blockingResult(ragService.collections.findAccessible(auth, CollectionPattern.All))
      } yield Access(CollectionScope.Exactly(accessible.map(_.path.value).filter(principal.canAccessCollection).toSet), auth)
}
