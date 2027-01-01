package org.llm4s.ragbox.routes

import cats.effect.IO
import cats.syntax.all._
import io.circe.Decoder
import io.circe.syntax._
import org.http4s._
import org.llm4s.ragbox.auth.{Principal, TokenScope}
import org.http4s.circe._
import org.http4s.circe.CirceEntityCodec._
import org.http4s.dsl.io._
import org.http4s.dsl.impl.{OptionalQueryParamDecoderMatcher, OptionalValidatingQueryParamDecoderMatcher}
import org.http4s.multipart.Multipart
import org.llm4s.rag.permissions.CollectionPath
import org.llm4s.ragbox.ingestion.RemovalLimit
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.registry.DocumentEntry
import org.llm4s.ragbox.routes.Params.{opt, withValid, Page, PageSize, Paging, Since, Validating}
import org.llm4s.ragbox.service.{DocumentCheck, ForbiddenError, RAGService}
import org.llm4s.ragbox.service.RagPipelines.blockingResult
import org.llm4s.ragbox.validation.InputValidation

import java.util.UUID

/**
 * HTTP routes for document management.
 *
 * Documents go into a collection and can name the principals who may read them (`readableBy`).
 */
object DocumentRoutes {

  // Query param matchers
  object CollectionParam extends OptionalQueryParamDecoderMatcher[String]("collection")
  object SearchParam extends OptionalQueryParamDecoderMatcher[String]("search")
  object SourceParam extends OptionalQueryParamDecoderMatcher[String]("source")

  /** Whether a write answers once the document is stored (202), and leaves indexing it to the background. */
  object IndexLater extends Validating[Boolean]("indexLater")

  /** Default and maximum page sizes for GET /api/v1/documents. */
  val DefaultPageSize: Int = 50
  val MaxPageSize: Int = 500

  /**
   * The sync source of documents written with `PUT /api/v1/documents/{id}` without a `source`,
   * and the source `POST /api/v1/sync` prunes when the request names none. Uploads
   * (`POST /documents`, `/documents/upload`) belong to no source; configured ingestion sources
   * own their documents under their own names.
   */
  val DefaultSyncSource: String = "api"

  /** What a sync source name may look like: 1-128 of letters, digits and `._:/-`. */
  private val SourcePattern = "^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$".r

  /** `Some(400)` when `source` is not a valid sync source name. */
  private def invalidSource(source: String): Option[IO[Response[IO]]] =
    Option.when(!SourcePattern.matches(source))(BadRequest(ErrorResponse.badRequest(
      s"Invalid source '$source'",
      Some("A source is 1-128 characters: letters, digits and . _ : / -, starting with a letter or digit")
    ).asJson))

  /**
   * Whether `source` is an ingestion source's name, which an API sync source (`PUT
   * /documents/{id}` `source`, `POST /sync` `source`) may not use: the API sync and the source's
   * own runs would prune each other's documents. Reserved are the configured sources'
   * names (`configured`) and the one-shot ingestion sources, `api:url` and `api:directory:<path>`.
   */
  private[routes] def isIngestionSource(configured: Set[String])(source: String): Boolean =
    configured.contains(source) || source == "api:url" || source.startsWith("api:directory:")

  /** `Some(409)` when `source` is reserved for an ingestion source (see [[isIngestionSource]]). */
  private def reservedSource(configured: Set[String])(source: String): Option[IO[Response[IO]]] =
    Option.when(isIngestionSource(configured)(source))(Conflict(ErrorResponse(
      "conflict",
      s"Source '$source' is the name of an ingestion source; an API sync source must not share it, " +
        "or each would prune the other's documents. Use another source name."
    ).asJson))

  /** Which documents a `POST /sync` with a body prunes. */
  private enum SyncScope {
    /** The documents `source` owns. */
    case Source(source: String)
    /** Every document (admin-only opt-in). */
    case All

    def name: String = this match {
      case Source(_) => "source"
      case All => "all"
    }
    def sourceName: Option[String] = this match {
      case Source(s) => Some(s)
      case All => None
    }
  }

  /** The scope a prune request asks for, or the error response (400, or 403 for `all` by a non-admin). */
  private def syncScope(principal: Principal, request: SyncPruneRequest, configuredSources: Set[String]): Either[IO[Response[IO]], SyncScope] =
    (request.scope.map(_.trim.toLowerCase), request.source) match {
      case (Some("all"), Some(_)) =>
        Left(BadRequest(ErrorResponse.badRequest("Give either scope=all or a source, not both").asJson))
      case (Some("all"), None) =>
        if (principal.isAdmin) Right(SyncScope.All)
        else Left(Authz.forbidden("scope=all (pruning every document, whatever its source) is admin-only"))
      case (None | Some("source"), source) =>
        val s = source.getOrElse(DefaultSyncSource)
        invalidSource(s).orElse(reservedSource(configuredSources)(s)).toLeft(SyncScope.Source(s))
      case (Some(other), _) =>
        Left(BadRequest(ErrorResponse.badRequest(s"Invalid scope '$other'", Some("scope is 'source' (the default) or 'all'")).asJson))
    }

  /**
   * Default and maximum page sizes for GET /api/v1/sync/documents. The default is large so that
   * ingesters written before the listing was paged still get every document of a typical
   * installation in one response; `hasMore` says when there are more.
   */
  val DefaultSyncPageSize: Int = 1000
  val MaxSyncPageSize: Int = 10000

  /** `admin`: only administrators are told why it could not be indexed, which can name internals. */
  private[routes] def toDocumentInfo(entry: DocumentEntry, admin: Boolean): DocumentInfo =
    DocumentInfo(
      id = entry.documentId,
      filename = entry.metadata.getOrElse("filename", entry.documentId),
      chunkCount = entry.chunkCount,
      metadata = entry.metadata,
      createdAt = Some(entry.indexedAt),
      collection = Some(entry.collection.getOrElse(RAGService.DefaultCollection)),
      updatedAt = Some(entry.updatedAt),
      indexed = entry.waitingSince.isEmpty,
      waitingSince = entry.waitingSince,
      indexingError = entry.indexingError.filter(_ => admin)
    )

  // Query params for enhanced sync endpoint
  object IncludeParam extends OptionalQueryParamDecoderMatcher[String]("include")

  // Explicit opt-in for clearing every document: DELETE /api/v1/documents?all=true
  object AllParam extends OptionalValidatingQueryParamDecoderMatcher[Boolean]("all")

  /**
   * Decode an optional JSON body.
   *
   * Returns Right(None) for an empty (or whitespace-only) body, Right(Some(a)) when the
   * body decodes, and Left(error) when a body is present but cannot be decoded. This lets
   * callers distinguish "no body" from "malformed body" instead of treating any decode
   * failure as "no body".
   */
  private def decodeOptionalBody[A: Decoder](req: Request[IO]): IO[Either[String, Option[A]]] =
    req.bodyText.compile.string.map { raw =>
      if (raw.trim.isEmpty) Right(None)
      else io.circe.parser.decode[A](raw).map(Some(_)).left.map(_.show)
    }

  private def invalidBody(details: String): IO[Response[IO]] =
    BadRequest(ErrorResponse.badRequest("Invalid request body", Some(details)).asJson)

  private def batchDelete(ragService: RAGService, principal: Principal, batchReq: BatchDeleteRequest): IO[Response[IO]] =
    if (batchReq.dryRun.getOrElse(false)) {
      // Dry run - check which documents exist
      for {
        entries <- ragService.getDocumentEntries(batchReq.documentIds)
        existingIds = entries.map(_.documentId)
        missingIds = batchReq.documentIds.filterNot(existingIds.contains)
        resp <- Ok(BatchDeleteResponse(
          message = s"Dry run: would delete ${existingIds.size} documents",
          deletedCount = existingIds.size,
          deletedIds = Some(existingIds),
          failedIds = if (missingIds.nonEmpty) Some(missingIds) else None,
          dryRun = true
        ).asJson)
      } yield resp
    } else {
      // Actually delete the documents
      for {
        results <- batchReq.documentIds.toList.traverse { id =>
          ragService.deleteDocument(id, mayWrite(ragService, principal)).attempt.map(r => id -> r.isRight)
        }
        deleted = results.filter(_._2).map(_._1)
        failed = results.filterNot(_._2).map(_._1)
        resp <- Ok(BatchDeleteResponse(
          message = s"Deleted ${deleted.size} documents",
          deletedCount = deleted.size,
          deletedIds = Some(deleted),
          failedIds = if (failed.nonEmpty) Some(failed) else None,
          dryRun = false
        ).asJson)
      } yield resp
    }

  /**
   * Ingest a new document under a fresh id, into its collection (or the default one) with its
   * access list. Responds 201 with the upload response, or 202 if it is stored but not indexed yet.
   */
  private def createDocument(
    ragService: RAGService,
    content: String,
    filenameOpt: Option[String],
    userMetadata: Map[String, String],
    collection: Option[String],
    readableByIds: Option[Seq[String]],
    indexLater: Boolean
  ): IO[Response[IO]] = {
    val documentId = UUID.randomUUID().toString
    // Filename is optional (e.g. pasted text); fall back to a stable placeholder
    val filename = filenameOpt.map(_.trim).filter(_.nonEmpty)
      .getOrElse(s"untitled-${documentId.take(8)}.txt")
    val metadata = userMetadata + ("filename" -> filename)
    ragService.createDocument(documentId, content, metadata, collection, readableByIds, indexLater).flatMap(r =>
      if (r.indexed) Created(r.asJson) else Accepted(r.asJson))
  }

  /** Entries a (possibly collection-restricted) access token may see. */
  private def visibleTo(principal: Principal, entries: Seq[DocumentEntry]): Seq[DocumentEntry] =
    if (principal.isCollectionRestricted) entries.filter(e => principal.canAccessCollection(Access.collectionOf(e)))
    else entries

  /**
   * Run `operation` only if `principal` may use `collection` (the one it writes to, if any) and every
   * one of the documents `ids` that exists (see [[Access.of]]). The 403 does not say whether a
   * document's collection or its readers excluded the caller.
   */
  private def requireWriteAccess(
    ragService: RAGService,
    principal: Principal,
    collection: Option[String] = None,
    ids: Seq[String] = Nil
  )(operation: => IO[Response[IO]]): IO[Response[IO]] =
    if (principal.isAdmin) operation
    else
      Access.of(ragService, principal).flatMap { access =>
        collection.filterNot(access.collection) match {
          case Some(c) => Authz.forbidden(s"Not allowed to use collection '$c'")
          case None =>
            ragService.getDocumentEntries(ids).flatMap(_.find(e => !access.document(e)) match {
              case Some(e) => Authz.forbidden(s"Not allowed to use document '${e.documentId}'")
              case None => operation
            })
        }
      }

  /**
   * [[requireWriteAccess]]'s check of an existing document, run again once the write holds the
   * document's lock: the document can change while the write waits.
   */
  private def mayWrite(ragService: RAGService, principal: Principal): DocumentCheck = entry =>
    if (principal.isAdmin) IO.unit
    else
      entry.traverse_ { e =>
        Access.of(ragService, principal).flatMap(access =>
          IO.raiseUnless(access.document(e))(ForbiddenError(s"Not allowed to use document '${e.documentId}'")))
      }

  /**
   * Run `write` with the collection a document goes to and its metadata naming that collection, if
   * `principal` may use it and the existing documents `ids` (see [[requireWriteAccess]]).
   *
   * The collection is the request's `collection` or else the metadata's; `None` is the default one.
   * A metadata value that is no collection holding documents means the default one.
   */
  private def writeInto(
    ragService: RAGService,
    principal: Principal,
    collection: Option[String],
    metadata: Map[String, String],
    ids: Seq[String] = Nil
  )(write: (Option[String], Map[String, String]) => IO[Response[IO]]): IO[Response[IO]] = {
    val target = collection.orElse(metadata.get("collection").filter(_.trim.nonEmpty))
    requireWriteAccess(ragService, principal, Some(target.getOrElse(RAGService.DefaultCollection)), ids) {
      // Only after the check above, so that a caller cannot learn which collections exist
      val usable = if (collection.isDefined) IO.pure(true) else target.forallM(holdsDocuments(ragService, _))
      usable.ifM(
        write(target, metadata - "collection" ++ target.map("collection" -> _)),
        writeInto(ragService, principal, Some(RAGService.DefaultCollection), metadata, ids)(write)
      )
    }
  }

  /** Whether documents can go into `collection`: it must exist and be a leaf. */
  private def holdsDocuments(ragService: RAGService, collection: String): IO[Boolean] =
    CollectionPath.create(collection).toOption.existsM(path => blockingResult(ragService.collections.get(path)).map(_.exists(_.isLeaf)))

  private def syncState(entry: DocumentEntry, includeHash: Boolean = true, includeUpdatedAt: Boolean = true): DocumentSyncState =
    DocumentSyncState(
      id = entry.documentId,
      hash = Option.when(includeHash)(entry.contentHash),
      updatedAt = Option.when(includeUpdatedAt)(entry.updatedAt),
      collection = entry.collection,
      source = entry.sourceId
    )

  /**
   * Document, sync and stats endpoints.
   *
   * Access tokens need `documents:read` / `documents:write` / `sync:read` / `sync:write` as
   * appropriate, and a token restricted to collections only sees and changes documents in them.
   * Other non-admin users only see and change documents they can find by searching: in
   * collections they can query, and naming them in `readableBy` if it names anyone. The sync
   * API is for ingesters: access tokens (with the sync scopes) and administrators. Clearing
   * every document is admin-only.
   */
  def routes(ragService: RAGService, ingestionSources: Set[String] = Set.empty): AuthedRoutes[Principal, IO] = AuthedRoutes.of[Principal, IO] {

    // GET /api/v1/collections - Names of the collections that have documents (those the caller may
    // see). This is the one GET /api/v1/collections; the collection objects with
    // their access lists are GET /api/v1/collections/accessible (CollectionPermissionRoutes).
    case GET -> Root / "api" / "v1" / "collections" as principal =>
      Authz.requireScope(principal, TokenScope.DocumentsRead) {
        (ragService.listCollections, Access.of(ragService, principal)).flatMapN { (collections, access) =>
          Ok(Map("collections" -> collections.filter(access.collection)).asJson)
        }
      }

    // POST /api/v1/documents - Upload document
    case (req @ POST -> Root / "api" / "v1" / "documents" :? IndexLater(indexLater)) as principal =>
      Authz.requireScope(principal, TokenScope.DocumentsWrite) { withValid(opt(indexLater)) { later => for {
        body <- req.as[DocumentUploadRequest]
        // Validate inputs
        validation = InputValidation.all(
          InputValidation.validateDocumentContent(body.content),
          body.filename.map(InputValidation.validateFilename(_)).getOrElse(InputValidation.Valid),
          body.metadata.map(InputValidation.validateMetadata(_)).getOrElse(InputValidation.Valid)
        )
        response <- InputValidation.toResponse(validation) match {
          case Some(errorResponse) => errorResponse
          case None =>
            writeInto(ragService, principal, body.collection, body.metadata.getOrElse(Map.empty)) { (collection, metadata) =>
              createDocument(ragService, body.content, body.filename, metadata, collection, body.readableBy, later.contains(true))
            }
        }
      } yield response } }

    // POST /api/v1/documents/upload - Upload a file (multipart/form-data)
    // Fields: file (required; PDF, DOCX, HTML, Markdown, plain text - anything Apache Tika reads),
    // collection, metadata (a JSON object of strings), readableBy (comma-separated principals).
    // The text is extracted with llm4s's TikaDocumentExtractor and ingested like POST /documents.
    case POST -> Root / "api" / "v1" / "documents" / "upload" as principal if !principal.hasScope(TokenScope.DocumentsWrite) =>
      Authz.requireScope(principal, TokenScope.DocumentsWrite)(IO.never)
    case (req @ POST -> Root / "api" / "v1" / "documents" / "upload" :? IndexLater(indexLater)) as principal =>
      withValid(opt(indexLater)) { later => req.as[Multipart[IO]].attempt.flatMap {
        case Left(_) =>
          BadRequest(ErrorResponse.badRequest("Expected a multipart/form-data body").asJson)
        case Right(multipart) =>
          def field(name: String): IO[Option[String]] =
            multipart.parts.find(_.name.contains(name)).traverse(_.bodyText.compile.string).map(_.map(_.trim).filter(_.nonEmpty))

          multipart.parts.find(_.name.contains("file")) match {
            case None =>
              BadRequest(ErrorResponse.badRequest("A 'file' part is required").asJson)
            case Some(filePart) =>
              val filename = filePart.filename.map(_.trim).filter(_.nonEmpty).getOrElse("upload")
              for {
                bytes <- filePart.body.compile.to(Array)
                collection <- field("collection")
                metadataField <- field("metadata")
                readableBy <- field("readableBy").map(_.map(_.split(",").toSeq.map(_.trim).filter(_.nonEmpty)))
                metadata = metadataField.map(io.circe.parser.decode[Map[String, String]](_)).getOrElse(Right(Map.empty[String, String]))
                validation = InputValidation.all(
                  InputValidation.validateFilename(filename),
                  metadata.fold(_ => InputValidation.Valid, InputValidation.validateMetadata(_))
                )
                response <- (metadata, InputValidation.toResponse(validation)) match {
                  case (Left(error), _) =>
                    BadRequest(ErrorResponse.badRequest("'metadata' must be a JSON object of strings", Some(error.show)).asJson)
                  case (_, Some(errorResponse)) => errorResponse
                  case (Right(_), None) if bytes.isEmpty =>
                    BadRequest(ErrorResponse.badRequest(s"'$filename' is empty").asJson)
                  case (Right(userMetadata), None) =>
                    ragService.extractText(bytes, filename).flatMap { case (text, extracted) =>
                      InputValidation.toResponse(InputValidation.validateDocumentContent(text)) match {
                        case Some(errorResponse) => errorResponse
                        case None =>
                          writeInto(ragService, principal, collection, extracted ++ userMetadata) { (target, metadata) =>
                            createDocument(ragService, text, Some(filename), metadata, target, readableBy, later.contains(true))
                          }
                      }
                    }
                }
              } yield response
          }
      } }

    // GET /api/v1/documents - List documents (paginated, filterable)
    // Query params:
    //   - page: 1-based page number (default 1)
    //   - pageSize: items per page (default 50, max 500)
    //   - collection: exact collection match
    //   - search: case-insensitive substring of id, filename or title
    case GET -> Root / "api" / "v1" / "documents"
        :? Page(pageOpt) +& PageSize(pageSizeOpt) +& CollectionParam(collectionOpt) +& SearchParam(searchOpt) as principal =>
      Authz.requireScope(principal, TokenScope.DocumentsRead) {
        withValid((opt(pageOpt), opt(pageSizeOpt)).tupled) { case (page, pageSize) =>
          val paging = Paging(page, pageSize, DefaultPageSize, MaxPageSize)
          val collection = collectionOpt.map(_.trim).filter(_.nonEmpty)
          val search = searchOpt.map(_.trim).filter(_.nonEmpty)
          Access.of(ragService, principal)
            .flatMap(a => ragService.listReadablePage(a.collection, a.auth, collection, search, paging.offset, paging.pageSize))
            .flatMap { result =>
              Ok(DocumentListResponse(
                documents = result.entries.map(toDocumentInfo(_, principal.isAdmin)),
                total = result.total,
                page = paging.page,
                pageSize = paging.pageSize,
                hasMore = paging.offset + result.entries.size < result.total
              ).asJson)
            }
        }
      }

    // PUT /api/v1/documents/:id - Upsert document (idempotent)
    case (req @ PUT -> Root / "api" / "v1" / "documents" / id :? IndexLater(indexLater)) as principal =>
      Authz.requireScope(principal, TokenScope.DocumentsWrite) { withValid(opt(indexLater)) { later => for {
        body <- req.as[DocumentUpsertRequest]
        // Validate inputs
        validation = InputValidation.all(
          InputValidation.validateDocumentId(id),
          InputValidation.validateDocumentContent(body.content),
          body.metadata.map(InputValidation.validateMetadata(_)).getOrElse(InputValidation.Valid)
        )
        source = body.source.getOrElse(DefaultSyncSource)
        response <- InputValidation.toResponse(validation).orElse(invalidSource(source)).orElse(reservedSource(ingestionSources)(source)) match {
          case Some(errorResponse) => errorResponse
          // The target collection must be allowed, and so must the document if it exists
          case None => writeInto(ragService, principal, body.collection, body.metadata.getOrElse(Map.empty), Seq(id)) { (collection, metadata) =>
            // The document belongs to `source` (default `api`), so that source's sync prunes it
            ragService.upsertAs(id, body.content, metadata, collection, body.readableBy, body.contentHash, Some(source), mayWrite(ragService, principal), later.contains(true)).flatMap { upserted =>
              if (!upserted.indexed) Accepted(upserted.asJson)
              else if (upserted.action == "created") Created(upserted.asJson) else Ok(upserted.asJson)
            }
          }
        }
      } yield response } }

    // GET /api/v1/documents/:id - Get document details
    // Returns registry metadata; chunk content is served by /api/v1/visibility/chunks/:id
    case GET -> Root / "api" / "v1" / "documents" / id as principal =>
      Authz.requireScope(principal, TokenScope.DocumentsRead) {
        (ragService.getDocumentEntries(Seq(id)), Access.of(ragService, principal)).flatMapN { (entries, access) =>
          entries.find(access.document) match {
            case Some(entry) => Ok(toDocumentInfo(entry, principal.isAdmin).asJson)
            case None => NotFound(ErrorResponse.notFound(s"Document $id not found").asJson)
          }
        }
      }

    // DELETE /api/v1/documents/:id - Delete document
    case DELETE -> Root / "api" / "v1" / "documents" / id as principal =>
      Authz.requireScope(principal, TokenScope.DocumentsWrite) {
        requireWriteAccess(ragService, principal, ids = Seq(id)) {
          ragService.deleteDocument(id, mayWrite(ragService, principal)) *> NoContent()
        }
      }

    // GET /api/v1/sync/status - Get sync status (a restricted token's counts cover its collections)
    case GET -> Root / "api" / "v1" / "sync" / "status" as principal =>
      Authz.requireIngester(principal, TokenScope.SyncRead) {
        Access.of(ragService, principal).flatMap { access =>
          if (access == Access.All) ragService.getSyncStatus else ragService.getSyncStatusFor(access.collection, access.auth)
        }.flatMap(s => Ok(s.asJson))
      }

    // POST /api/v1/sync - Mark sync complete and optionally prune
    // Pruning is scoped: by default only the documents of one sync source (`source`, default
    // `api`) that are not in keepDocumentIds; `scope: "all"` (admin-only) prunes every document.
    // Supports dryRun to preview what would be deleted. With more orphans than `maxRemovals`, nothing is
    // pruned and the sync is not marked complete.
    case (req @ POST -> Root / "api" / "v1" / "sync") as principal =>
      Authz.requireIngester(principal, TokenScope.SyncWrite) { for {
        body <- decodeOptionalBody[SyncPruneRequest](req)
        response <- body match {
          case Left(err) => invalidBody(err)
          case Right(Some(pruneReq)) => syncScope(principal, pruneReq, ingestionSources) match {
            case Left(errorResponse) => errorResponse
            case Right(scope) => Params.withMaxRemovals(pruneReq.maxRemovals) {
            val isDryRun = pruneReq.dryRun.getOrElse(false)
            // In scope: the source's documents (or all), and for a collection-restricted token
            // only those in its collections
            val keep = pruneReq.keepDocumentIds.toSet
            ragService.findOrphanedDocuments(keep, principal.collectionScope, scope.sourceName).flatMap { orphans =>
              val heldBack = pruneReq.maxRemovals.flatMap(RemovalLimit.overApproved(orphans.size, _))
              val toPrune = if (heldBack.isEmpty) orphans else Seq.empty
              def response(message: String, count: Int, ids: Option[Seq[String]]) = SyncPruneResponse(
                message = message, prunedCount = count, prunedIds = ids, dryRun = isDryRun,
                scope = Some(scope.name), source = scope.sourceName,
                removalsHeldBack = pruneReq.maxRemovals.map(_ => orphans.size - toPrune.size), removalsHeldBackReason = heldBack
              )
              if (isDryRun) IO.pure(response(s"Dry run: would delete ${toPrune.size} documents", toPrune.size, Some(toPrune.map(_.documentId))))
              else if (heldBack.isDefined) IO.pure(response("Sync not completed: removals held back", 0, None))
              else ragService.pruneDocuments(toPrune).flatMap(deleted => ragService.markSyncComplete().as(response("Sync completed", deleted, None)))
            }.flatMap(r => Ok(r.asJson))
            }
          }
          case Right(None) =>
            // No body - just mark sync complete
            ragService.markSyncComplete().as(SyncPruneResponse(
              message = "Sync completed",
              prunedCount = 0,
              prunedIds = None,
              dryRun = false
            )).flatMap(r => Ok(r.asJson))
        }
      } yield response }

    // GET /api/v1/sync/documents - List registered document states, a page at a time
    // Query params:
    //   - include=hash,updatedAt - Include additional fields
    //   - since=2024-01-01T00:00:00Z - Only documents modified since this time
    //   - page (default 1), pageSize (default 1000, max 10000)
    //   - source=docs-sync - Only the documents that sync source owns
    case GET -> Root / "api" / "v1" / "sync" / "documents"
        :? IncludeParam(includeOpt) +& Since(sinceOpt) +& Page(pageOpt) +& PageSize(pageSizeOpt) +& SourceParam(sourceOpt) as principal =>
      Authz.requireIngester(principal, TokenScope.SyncRead) {
        withValid((opt(sinceOpt), opt(pageOpt), opt(pageSizeOpt)).tupled) { case (since, page, pageSize) =>
          sourceOpt.flatMap(invalidSource).getOrElse {
            val paging = Paging(page, pageSize, DefaultSyncPageSize, MaxSyncPageSize)
            val includeFields = includeOpt.map(_.split(",").map(_.trim.toLowerCase).toSet).getOrElse(Set.empty)
            ragService.listDocumentEntriesPage(since, principal.collectionScope, paging.offset, paging.pageSize, sourceOpt).flatMap { result =>
              Ok(DocumentSyncListResponse(
                documents = result.entries.map(e => syncState(e, includeFields.contains("hash"), includeFields.contains("updatedat"))),
                total = result.total,
                page = paging.page,
                pageSize = paging.pageSize,
                hasMore = paging.offset + result.entries.size < result.total
              ).asJson)
            }
          }
        }
      }

    // GET /api/v1/sync/documents/:id - Get single document state
    case GET -> Root / "api" / "v1" / "sync" / "documents" / id as principal =>
      Authz.requireIngester(principal, TokenScope.SyncRead) {
        ragService.getDocumentEntries(Seq(id)).flatMap { entries =>
          visibleTo(principal, entries).headOption match {
            case Some(entry) => Ok(syncState(entry).asJson)
            case None => NotFound(ErrorResponse.notFound(s"Document $id not found").asJson)
          }
        }
      }

    // POST /api/v1/sync/check - Batch check document states
    case (req @ POST -> Root / "api" / "v1" / "sync" / "check") as principal =>
      Authz.requireIngester(principal, TokenScope.SyncRead) { for {
        body <- req.as[SyncCheckRequest]
        entries <- ragService.getDocumentEntries(body.documentIds).map(visibleTo(principal, _))
        foundIds = entries.map(_.documentId).toSet
        missing = body.documentIds.filterNot(foundIds.contains)
        response <- Ok(SyncCheckResponse(found = entries.map(e => syncState(e)), missing = missing).asJson)
      } yield response }

    // DELETE /api/v1/documents - Batch delete documents or clear all
    // With a BatchDeleteRequest body: delete the listed documents
    // With ?all=true and no body: clear all documents (explicit opt-in)
    // Anything else (no body, malformed body, all=true plus a body) is a 400.
    case (req @ DELETE -> Root / "api" / "v1" / "documents" :? AllParam(allParam)) as principal =>
      for {
        bodyOpt <- decodeOptionalBody[BatchDeleteRequest](req)
        clearAll = allParam.map(_.toEither.left.map(_.head.sanitized))
        response <- (clearAll, bodyOpt) match {
          case (Some(Left(err)), _) =>
            BadRequest(ErrorResponse.badRequest("Invalid 'all' query parameter", Some(err)).asJson)
          case (_, Left(err)) =>
            invalidBody(err)
          case (Some(Right(true)), Right(Some(_))) =>
            BadRequest(ErrorResponse.badRequest(
              "Specify either ?all=true or a documentIds body, not both"
            ).asJson)
          case (Some(Right(true)), Right(None)) =>
            Authz.requireAdmin(principal)(ragService.clearAll *> Ok(Map("message" -> "All documents cleared").asJson))
          case (_, Right(None)) =>
            BadRequest(ErrorResponse.badRequest(
              "Request body with documentIds is required. To delete every document use DELETE /api/v1/documents?all=true"
            ).asJson)
          case (_, Right(Some(batchReq))) =>
            InputValidation.withValidation(InputValidation.validateBatchSize(batchReq.documentIds.size)) {
              Authz.requireScope(principal, TokenScope.DocumentsWrite) {
                requireWriteAccess(ragService, principal, ids = batchReq.documentIds)(batchDelete(ragService, principal, batchReq))
              }
            }
        }
      } yield response

    // GET /api/v1/stats - Statistics, of the documents the caller may read
    case GET -> Root / "api" / "v1" / "stats" as principal =>
      Authz.requireScope(principal, TokenScope.DocumentsRead) {
        Access.of(ragService, principal).flatMap { access =>
          if (access == Access.All) ragService.getStats else ragService.getStatsFor(access.collection, access.auth)
        }.flatMap(s => Ok(s.asJson))
      }
  }
}
