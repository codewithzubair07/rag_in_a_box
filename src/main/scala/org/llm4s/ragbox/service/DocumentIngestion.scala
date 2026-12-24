package org.llm4s.ragbox.service

import cats.effect.IO
import cats.effect.std.Supervisor
import cats.syntax.all._
import org.llm4s.chunking.{ChunkMetadata, DocumentChunk}
import org.llm4s.error.{ContentFilteredError, ContextLengthError, InvalidInputError, ValidationError}
import org.llm4s.extract.TikaDocumentExtractor
import org.llm4s.rag.permissions._
import org.llm4s.rag.permissions.pg.PgSchemaManager
import org.llm4s.ragbox.config.{AppConfig, ChunkingSettings, RuntimeSettings}
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.ingestion.UrlPolicy
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.registry.{CollectionConfigRegistry, DocumentEntry, DocumentRegistry, IndexRecord, PgDocumentRegistry, PgIndexRegistry, StoredDocument}
import org.llm4s.ragbox.service.RagPipelines.{blockingResult, Llm4sFailure}
import org.llm4s.ragbox.store.ChunkStore
import org.llm4s.types.Result
import org.llm4s.util.RateLimitedLogger

import java.security.MessageDigest
import java.sql.{Connection, ResultSet, SQLException}
import java.time.Instant
import javax.sql.DataSource
import scala.concurrent.duration._
import scala.util.Using

/**
 * Writing documents: ingest, upsert, delete and prune, keeping the llm4s indexes, the chunk store
 * and the document registry in step.
 *
 * Every document lives in an llm4s collection: queries filter on `collection_id`, so a vector
 * written without one could never be retrieved. Ingests that name no collection go to
 * [[RAGService.DefaultCollection]], which is public.
 *
 * '''Chunking.''' Each document is chunked once, with the chunking its collection resolves to
 * (`CollectionConfigRegistry.getEffective`: a file-type override, the collection's config, or the
 * runtime settings), and those chunks are handed to llm4s (`SearchIndex.moveDocument`), which
 * indexes them and returns the id it stored each under. The chunk store keeps the same chunks under
 * those ids, so a search result's id names a chunk in the chunk store.
 *
 * '''Stored first, then indexed.''' A write stores the document in the registry, in one transaction: its text,
 * metadata, collection, readers, hash and a new revision. From then on that is the document. The request goes on to
 * index it, from what was stored: the vectors, the chunk store, and last the record that this revision is indexed. If
 * that fails or stops anywhere, the document waits, and [[indexWaiting]] indexes it later, on any server. Deleting is
 * the same the other way round: the entry and the text go first, then the vectors and chunks.
 *
 * '''Several indexes.''' While an index is rebuilt ([[IndexRebuild]]), and after the switch, there is more than one. A request only
 * writes to the active one. In the others the document waits, whichever server wrote or deleted it (a trigger on
 * `document_registry`), until [[indexWaiting]] has caught up. They get their recorded default chunking, the active one the current.
 *
 * '''Access while a document waits.''' Its vectors can be those of an older version, which searches return only to who
 * may read both that version and the stored one ([[org.llm4s.ragbox.db.VectorIndex.forSearches]]). If indexing fails,
 * vectors that admit anyone whom the document does not are deleted (see [[withdrawVectors]]). A document whose id was deleted before is
 * found only once it is indexed, as the vectors can still be the deleted one's.
 *
 * '''A lost lock.''' If a write loses its lock and another one passes it, it finds the document's revision changed
 * before it writes the vectors, or else when it records them. The document then waits again, and is indexed from the
 * text that is stored.
 *
 * '''Earlier versions''' wrote the vectors first, and the entry last. Documents without a row in `document_index`, which is that of the first index, are
 * theirs. Only their entries are ever repaired from the vectors, at startup. One indexed before texts were stored
 * gets its text with its next write, without being indexed again if it is unchanged.
 *
 * '''One writer per document.''' Every write of a document - ingest, upsert, delete - holds the
 * document's [[DocumentLock]] from its first read to its last write, on every server, so two
 * writes of one document never interleave their steps. The lock is taken once, by the public entry
 * point, and the private steps it calls take none (the lock is not reentrant). What a caller decided
 * before the lock was taken, such as that the document may be written, is checked again under it
 * (see [[DocumentCheck]]). [[clearAll]] runs while no document is written at all.
 */
final class DocumentIngestion(
  config: AppConfig,
  pipelines: RagPipelines,
  documentRegistry: DocumentRegistry,
  chunkStore: ChunkStore,
  dataSource: Option[DataSource],
  collectionConfigs: Option[CollectionConfigRegistry],
  documentLock: DocumentLock = DocumentLock.none
) {
  import RAGService.DefaultCollection

  /**
   * The chunking a document gets: its collection's file-type override or config when it has
   * one (and a collection config registry is attached), otherwise `default` or the runtime settings.
   */
  def effectiveChunking(collection: Option[String], filename: Option[String], default: Option[ChunkingSettings] = None): IO[EffectiveCollectionConfig] = {
    val current = default.getOrElse(ChunkingSettings(pipelines.current.chunkingStrategy, pipelines.current.chunkSize, pipelines.current.chunkOverlap))
    val defaultMaxSize = RuntimeSettings.defaultMaxSize(current.size)
    (collection, collectionConfigs) match {
      case (Some(c), Some(registry)) =>
        registry.getEffective(c, filename, current.strategy, current.size, defaultMaxSize, current.overlap)
      case _ =>
        IO.pure(CollectionConfigRegistry.resolveEffective(
          None, filename, current.strategy, current.size, defaultMaxSize, current.overlap
        ))
    }
  }

  /**
   * Extract the text of an uploaded file (PDF, DOCX, HTML, plain text, ... - anything Apache Tika
   * reads) with llm4s's `TikaDocumentExtractor`, the extractor behind `RAG.ingestBytes`.
   *
   * ragbox extracts and then ingests the text itself rather than calling `RAG.ingestBytes`, so an
   * upload goes through the same path as any other document: chunked once into the chunk store,
   * registered with its content hash and put in its collection.
   *
   * @return the text and the metadata worth keeping: the detected format and, when Tika found
   *         them, title and author
   */
  def extractText(content: Array[Byte], filename: String): IO[(String, Map[String, String])] =
    IO.blocking(TikaDocumentExtractor.extract(content, filename)).flatMap {
      case Left(error) =>
        IO.raiseError(InvalidRequestError(s"Could not extract text from '$filename': ${error.message}"))
      case Right(extracted) if extracted.text.trim.isEmpty =>
        IO.raiseError(InvalidRequestError(s"'$filename' contains no extractable text"))
      case Right(extracted) =>
        val kept = extracted.metadata.collect {
          case (key, value) if DocumentIngestion.ExtractedMetadataKeys.contains(key.toLowerCase) && value.trim.nonEmpty =>
            key.toLowerCase.replace("dc:", "") -> value.trim.take(500)
        }
        IO.pure((extracted.text, kept + ("format" -> extracted.format.name)))
    }

  /**
   * Delete a document by ID: its entry with its text first, from when on it is gone. If its vectors
   * or chunks cannot be deleted now, they wait for [[indexWaiting]].
   */
  def deleteDocument(documentId: String, check: DocumentCheck = DocumentCheck.none): IO[Unit] =
    documentLock.withLock(documentId) {
      documentRegistry.get(documentId).flatMap(check) *>
        documentRegistry.remove(documentId) *>
        inActive(documentId)(deleteIndexed(_, documentId)).void
    }

  /** Do `work` on the active index. If it fails, the document waits. */
  private def inActive[A](documentId: String)(work: IndexRecord => IO[A]): IO[Option[A]] =
    pipelines.active.flatMap(on => work(on).map(Option(_)).handleErrorWith(indexingFailed(on, documentId, _).as(None)))
      // Not even the index could be read. It waits already, and is due
      .handleErrorWith(warn(documentId, "waits, but the failure could not be recorded")(_).as(None))

  /** Delete what is indexed of a deleted document. llm4s's `RAG.deleteDocument` removes it from every collection. */
  private def deleteIndexed(on: IndexRecord, documentId: String): IO[Unit] =
    chunkStore.deleteByDocument(on.id, documentId) *>
      (if (on.isActive) pipelines.withIndex(on)(r => blockingResult(r.deleteDocument(documentId)))
       else blockingResult(pipelines.searchIndex(on).deleteDocumentFromAllCollections(documentId)).void) *>
      documentRegistry.removed(on.id, Some(documentId)) *>
      // Only if the lock was lost, and the document was written again: these may have been its vectors
      documentRegistry.contains(documentId).flatMap(IO.raiseWhen(_)(changed(documentId)))

  private def changed(documentId: String): ConflictError = ConflictError(s"Document '$documentId' changed while it was indexed")

  /**
   * Delete every document. llm4s refuses `RAG.clear()` with a [[SearchIndex]] (it would bypass the
   * permission API), so each collection is cleared through the index; the collections and
   * their permissions stay. It waits for the writes in progress, and later ones wait for it.
   */
  def clearAll: IO[Unit] = {
    def clear(on: IndexRecord): IO[Unit] = {
      val index = pipelines.searchIndex(on)
      chunkStore.clear(on.id) *>
        blockingResult(index.collections.list()).flatMap(_.toList.traverse_(c => blockingResult(index.clearCollection(c.path)))) *>
        documentRegistry.removed(on.id, None)
    }
    def warn(e: Throwable): IO[Unit] =
      IO(DocumentIngestion.logger.warn(s"Every document is deleted, but not yet all that is indexed of them (${DocumentIngestion.describe(e)}); trying again", e))
    documentLock.withAllLocked(documentRegistry.clear() *> pipelines.indexes.flatMap(_.traverse_(clear(_).handleErrorWith(warn))).handleErrorWith(warn))
  }

  /**
   * Upsert a document on behalf of an ingestion source, recording the source as its owner.
   *
   * Change detection uses the persistent registry's content hash, so an unchanged document is
   * not re-embedded - also after a restart. The owner is what lets a source's sync remove only
   * its own documents (see [[listSourceDocumentIds]]).
   *
   * @param outdated whether the stored metadata must be replaced: the document is then indexed again
   *                 even if its content is unchanged
   */
  def upsertSourceDocument(
    sourceId: String,
    documentId: String,
    content: String,
    metadata: Map[String, String],
    outdated: Map[String, String] => Boolean = _ => false
  ): IO[DocumentUpsertResponse] =
    upsertWithPermissions(
      metadata.getOrElse("collection", DefaultCollection), documentId, content, metadata, sourceId = Some(sourceId), outdated = outdated
    )

  /** IDs of the documents an ingestion source owns. */
  def listSourceDocumentIds(sourceId: String): IO[Seq[String]] =
    documentRegistry.listIdsBySource(sourceId)

  /**
   * Chunk a document once, with the chunking its collection and file name resolve to (see
   * [[effectiveChunking]]), on the blocking pool (the semantic chunker calls the embedding
   * provider).
   */
  private def chunkContent(
    documentId: String,
    content: String,
    metadata: Map[String, String],
    collection: Option[String],
    on: IndexRecord
  ): IO[Seq[DocumentChunk]] =
    for {
      effective <- effectiveChunking(collection, RAGService.sourceName(documentId, metadata), on.chunking.filterNot(_ => on.isActive))
      chunker <- pipelines.chunkerFor(on, effective.strategy)
      chunks <- IO.blocking {
        val chunks = chunker.chunk(content, RAGService.chunkingConfig(effective))
        metadata.get("filename").fold(chunks)(f => chunks.map(ch => ch.copy(metadata = ch.metadata.withSource(f))))
      }
    } yield chunks

  /** Refuse a text over the limit, before anything is embedded or written. */
  private def checkTextSize(content: String): IO[Unit] = {
    val size = content.getBytes("UTF-8").length
    IO.raiseWhen(size > config.documents.maxTextBytes)(InvalidRequestError(
      s"Document text too large: $size bytes, the limit is ${config.documents.maxTextMb} MB (MAX_DOCUMENT_TEXT_MB)"
    ))
  }

  /** The chunks llm4s indexed, as the chunk store keeps them: each under the id llm4s gave it. */
  private def chunkInfos(documentId: String, collection: Option[String], chunks: Seq[DocumentChunk], ids: Seq[String]): Seq[ChunkInfo] =
    chunks.zip(ids).map { case (chunk, id) => toChunkInfo(id, documentId, chunk.index, collection, chunk) }

  /**
   * A chunk as the chunk store keeps it, under the id llm4s indexed it as. Chunks of documents
   * without a collection have no `collection` metadata (stored as NULL), which is what the
   * default-collection statistics query for.
   */
  private def toChunkInfo(id: String, documentId: String, index: Int, collection: Option[String], chunk: DocumentChunk): ChunkInfo =
    ChunkInfo(
      id = id,
      documentId = documentId,
      index = index,
      content = chunk.content,
      contentLength = chunk.length,
      metadata = collection.map("collection" -> _).toMap,
      chunkMetadata = ChunkMetadataInfo(
        headings = chunk.metadata.headings,
        isCodeBlock = chunk.metadata.isCodeBlock,
        language = chunk.metadata.language,
        startOffset = chunk.metadata.startOffset,
        endOffset = chunk.metadata.endOffset
      )
    )

  /**
   * Ingest a document with permission controls.
   *
   * @param collectionPath collection for the document; [[RAGService.DefaultCollection]] for
   *                       documents that name none
   * @param readableBy     principals who can read it (empty: inherit from the collection)
   */
  def ingestWithPermissions(
    collectionPath: String,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): IO[DocumentUploadResponse] =
    checkTextSize(content) *> documentLock.withLock(documentId) {
      DocumentIngestion.parsePath(collectionPath).flatMap { path =>
        storeAndIndex(path, documentId, content, metadata, readableBy, DocumentIngestion.contentHash(content), None).map { indexed =>
          DocumentUploadResponse(documentId, indexed.getOrElse(0), ingested(path, indexed), indexed.isDefined)
        }
      }
    }

  private def ingested(path: CollectionPath, indexed: Option[Int]): String =
    indexed.fold(DocumentIngestion.NotIndexed)(chunks => s"Successfully indexed $chunks chunks in ${path.value}")

  /**
   * Store a document in the collection `path`, and index it.
   *
   * @return how many chunks were indexed, or `None` if that failed: then the document waits
   */
  private def storeAndIndex(
    path: CollectionPath,
    documentId: String,
    content: String,
    metadata: Map[String, String],
    readableBy: Set[PrincipalId],
    contentHash: String,
    sourceId: Option[String]
  ): IO[Option[Int]] = {
    // The registry records documents in the default collection with no collection, which is
    // how it has always represented "default" (see PgDocumentRegistry.listIdsByCollection).
    val collection = Option.when(path.value != DefaultCollection)(path.value)
    val now = Instant.now()
    for {
      _ <- blockingResult(pipelines.searchIndex.collections.get(path)).flatMap {
        case None => IO.raiseError(InvalidRequestError(s"Collection not found: ${path.value}"))
        case Some(found) => IO.raiseUnless(found.isLeaf)(InvalidRequestError(s"Collection '${path.value}' cannot hold documents: it is not a leaf"))
      }
      stored <- documentRegistry.store(DocumentEntry(
        documentId, contentHash, chunkCount = 0, metadata ++ collection.map("collection" -> _), collection, now, now, readableBy.map(_.value), sourceId
      ), content)
      indexed <- indexOrWait(stored)
    } yield indexed
  }

  private def indexOrWait(document: StoredDocument): IO[Option[Int]] =
    inActive(document.entry.documentId)(on => embedded(on, document).flatMap(write(on, document, _)))

  /**
   * Index a document in `on` from what is stored: chunk it once (with its collection's chunking, see
   * [[chunkContent]]), embed the chunks, and hand them to llm4s's `SearchIndex.moveDocument` ([[write]]), which
   * in one transaction writes them and deletes the document's old chunks from every collection.
   * `RAG.ingestChunksWithPermissions` would keep the copies in other collections.
   */
  private def embedded(on: IndexRecord, document: StoredDocument): IO[Seq[(DocumentChunk, ChunkWithEmbedding)]] = {
    val entry = document.entry
    for {
      chunks <- chunkContent(entry.documentId, document.text, entry.metadata, Some(entry.collection.getOrElse(DefaultCollection)), on)
      embeddings <- pipelines.embed(on, chunks.map(_.content))
    } yield chunks.zip(embeddings).map { case (chunk, embedding) =>
      chunk -> ChunkWithEmbedding(
        content = chunk.content,
        embedding = embedding,
        chunkIndex = chunk.index,
        metadata = ChunkMetadata.toRecordMetadata(chunk.metadata)
      )
    }
  }

  /** The second half of [[embedded]], under the document's lock. @return how many chunks were indexed */
  private def write(on: IndexRecord, document: StoredDocument, chunks: Seq[(DocumentChunk, ChunkWithEmbedding)]): IO[Int] = {
    val entry = document.entry
    val documentId = entry.documentId
    for {
      path <- DocumentIngestion.parsePath(entry.collection.getOrElse(DefaultCollection))
      _ <- pipelines.index.filter(_ => on.isActive).traverse_(_.followChunking(on))
      // Of the active index, only if the lock was lost
      _ <- documentRegistry.get(documentId).flatMap(now => IO.raiseUnless(now.exists(_.revision == entry.revision))(changed(documentId)))
      ids <- blockingResult(pipelines.searchIndex(on).moveDocument(path, documentId, chunks.map(_._2), entry.metadata, entry.readableBy.map(PrincipalId(_))))
      _ <- chunkStore.store(on.id, documentId, chunkInfos(documentId, entry.collection, chunks.map(_._1), ids))
      recorded <- entry.revision.existsM(documentRegistry.indexed(on.id, documentId, _, ids.size))
      _ <- IO.raiseUnless(recorded)(changed(documentId))
    } yield ids.size
  }

  private def warn(documentId: String, what: String)(e: Throwable): IO[Unit] =
    IO(DocumentIngestion.failures.warn(s"Document '${UrlPolicy.maskDocumentId(documentId)}' $what: ${DocumentIngestion.forLog(documentId, e)}")).void

  /** What could not be indexed, or deleted, waits for the next attempt. */
  private def indexingFailed(on: IndexRecord, documentId: String, error: Throwable): IO[Unit] = {
    val reason = DocumentIngestion.describe(error)
    val maxDelay = if (DocumentIngestion.isOwnFault(error)) DocumentIngestion.MaxDelayOfDocument else DocumentIngestion.MaxDelay
    val where = if (on.isActive) "" else s" in the ${on.state} index ${on.id}"
    warn(documentId, s"could not be indexed$where, and will be tried again")(error) *>
      withdrawVectors(on, documentId).handleErrorWith(warn(documentId, s"may have outdated vectors$where, which could not be deleted")(_).as(false))
        .flatMap(documentRegistry.indexingFailed(on.id, documentId, reason, maxDelay, _))
        // It waits already, and is due
        .handleErrorWith(warn(documentId, "waits, but the failure could not be recorded"))
  }

  /**
   * Delete a waiting document's vectors and chunks if they are in another collection than the document, admit
   * someone it does not, or are those of a deleted document with its id. Searches leave them out anyway; this is so
   * that access does not depend on one check.
   *
   * @return whether they were deleted
   */
  private def withdrawVectors(on: IndexRecord, documentId: String): IO[Boolean] =
    dataSource.existsM { ds =>
      ConnectionPool.withConnection(ds) { conn =>
        Using.resource(conn.prepareStatement(
          s"""SELECT EXISTS (
             |  SELECT 1 FROM document_registry r JOIN ${on.vectors} v ON v.metadata @> jsonb_build_object('docId', r.document_id)
             |  LEFT JOIN llm4s_collections c ON c.id = v.collection_id
             |  WHERE r.document_id = ? AND (c.path IS DISTINCT FROM COALESCE(r.collection, '$DefaultCollection')
             |    OR r.readable_by <> '{}' AND (COALESCE(v.readable_by, '{}') = '{}' OR NOT v.readable_by <@ r.readable_by)
             |    OR ${PgDocumentRegistry.nothingIndexed(on.id, "r.document_id")})
             |)""".stripMargin
        )) { stmt =>
          stmt.setString(1, documentId)
          Using.resource(stmt.executeQuery()) { rs => rs.next(); rs.getBoolean(1) }
        }
      }.flatTap(IO.whenA(_)(
        blockingResult(pipelines.searchIndex(on).deleteDocumentFromAllCollections(documentId)) *> chunkStore.deleteByDocument(on.id, documentId)
      ))
    }

  // Whether the last round on the active index met an outage. Otherwise the other indexes wait while anything is due in it
  @volatile private var activeInOutage = false

  /**
   * Index what waits, forever, in every index: documents whose indexing failed or was interrupted, or that were written
   * while the index was not the active one, and the vectors of deleted ones. Every server does this. They share the work, as
   * each document is skipped by those that do not get its lock, or its claim.
   *
   * One document at a time in each index. A failure that is not due to the document itself ends the round, so that an outage
   * of the provider costs one call each time, after a pause that doubles. Each index has its own pause.
   *
   * @param switched makes an index that is being built and has nothing due the active one, if nothing waits in it
   */
  def indexWaiting(poll: FiniteDuration, pause: FiniteDuration, switched: IndexRecord => IO[Boolean]): IO[Nothing] = {
    /** Until the index is removed. */
    def keepUp(id: Int, outages: Int): IO[Unit] = {
      val round: IO[Option[Boolean]] = pipelines.indexes.map(_.find(_.id == id)).flatMap(_.traverse { on =>
        if (on.isActive) pipelines.index.traverse_(_.report) *>
          documentRegistry.due(id, DocumentIngestion.BatchSize).flatMap(ids => attemptEach(on, ids.toList, progress = false)) <*
          IO { activeInOutage = false }
        else pipelines.index.fold(IO.pure(false))(attemptNext(on, _, switched))
      })
      round.attempt.flatMap {
        case Right(None) => IO.unit
        case Right(Some(progress)) => IO.unlessA(progress)(IO.sleep(poll)) *> keepUp(id, 0)
        case Left(e) =>
          pipelines.indexes.map(_.find(_.id == id)).handleError(_ => None).flatMap(on => IO.whenA(on.exists(_.isActive))(IO { activeInOutage = true })) *>
            IO(DocumentIngestion.failures.warn(s"Indexing the waiting documents pauses: ${DocumentIngestion.forLog("", e)}")) *>
            IO.sleep((pause * (1L << math.min(outages, 10))).min(DocumentIngestion.MaxPause)) *> keepUp(id, outages + 1)
      }
    }
    Supervisor[IO].use { supervisor =>
      def start(running: Set[Int]): IO[Nothing] = pipelines.indexes.map(_.map(_.id).toSet).handleError(_ => running).flatMap { now =>
        (now -- running).toList.traverse_(id => supervisor.supervise(keepUp(id, 0))) *> IO.sleep(poll) *> start(now)
      }
      start(Set.empty)
    }
  }

  /** @return whether anything was indexed or deleted; fails with an error that others would meet too */
  private def attemptEach(on: IndexRecord, documentIds: List[String], progress: Boolean): IO[Boolean] = documentIds match {
    case Nil => IO.pure(progress)
    case id :: rest => documentLock.tryLock(id)(finish(on, id)).flatMap {
      case Some(Left(e)) if !DocumentIngestion.isOwnFault(e) => if (progress) IO.pure(false) else IO.raiseError(e)
      case done => attemptEach(on, rest, progress || done.exists(_.contains(true)))
    }
  }

  /** Under the document's lock: index it, or delete what is left of it, if that is still due. */
  private def finish(on: IndexRecord, documentId: String): IO[Either[Throwable, Boolean]] = {
    val work = documentRegistry.get(documentId).flatMap {
      case None => deleteIndexed(on, documentId)
      // Registered again by a server of an earlier version whose write then stopped
      case Some(entry) if entry.contentHash == DocumentIngestion.IncompleteHash && entry.revision.isEmpty =>
        documentRegistry.remove(documentId) *> deleteIndexed(on, documentId)
      case Some(_) => stored(documentId).flatMap(document => embedded(on, document).flatMap(write(on, document, _)).void)
    }
    documentRegistry.due(on.id, 1, Some(documentId)).flatMap { due =>
      if (due.isEmpty) IO.pure(Right(false))
      else work.as(true).attempt.flatTap(_.left.toOption.traverse_(indexingFailed(on, documentId, _)))
    }
  }

  private def stored(documentId: String): IO[StoredDocument] =
    documentRegistry.stored(documentId).flatMap(_.fold(IO.raiseError(DocumentIngestion.NoText))(IO.pure))

  /**
   * Bring the next document up to date in an index that is not active. Its text is embedded without its lock, so that no request
   * ever waits for the provider of this index: a claim keeps other servers from doing the same, and what
   * was written meanwhile is found by its revision, and embedded again.
   */
  private def attemptNext(on: IndexRecord, indexes: ActiveIndex, switched: IndexRecord => IO[Boolean]): IO[Boolean] = {
    def attempt(documentId: String): IO[Unit] = documentRegistry.get(documentId).flatMap {
      case None => documentLock.withLock(documentId)(documentRegistry.contains(documentId).flatMap(IO.unlessA(_)(deleteIndexed(on, documentId))))
      case Some(_) => stored(documentId).flatMap(document =>
        embedded(on, document).flatMap(chunks => documentLock.withLock(documentId)(write(on, document, chunks))).void)
    }
    def failed(documentId: String)(e: Throwable): IO[Unit] = indexes.records.get(on.id).flatMap {
      case Some(_) if !e.isInstanceOf[ConflictError] =>
        documentLock.withLock(documentId)(indexingFailed(on, documentId, e)) *> IO.raiseUnless(DocumentIngestion.isOwnFault(e))(e)
      // Written again meanwhile, and so due again
      case Some(_) => IO.unit
      // The index was removed, perhaps before these chunks were written
      case None => chunkStore.clear(on.id)
    }
    // It has no text of a document, and is all that is needed to delete
    val onlyDeleted = indexes.embedding(on).isLeft
    val first = if (activeInOutage) IO.pure(false) else indexes.records.activeIsBehind
    if (on.paused) IO.pure(false)
    else first.ifM(IO.pure(false), indexes.records.claim(on.id, onlyDeleted).flatMap {
      case Some(id) => attempt(id).handleErrorWith(failed(id)).onCancel(indexes.records.release(on.id, id).handleError(_ => ())).as(true)
      case None => if (on.state == IndexRecord.Building) switched(on) else IO.pure(false)
    })
  }

  /**
   * Upsert a document with permission controls (idempotent create/update).
   *
   * The document is unchanged - and not re-indexed - only when its content hash, collection and
   * access list all match the registry. Otherwise it is re-ingested, which replaces it in
   * whichever collection holds it (see [[index]]). A client that provides the hash
   * vouches that it changes with the content. An unchanged document that waits is indexed now.
   *
   * @param sourceId the ingestion source upserting the document, recorded as its owner
   * @param outdated see [[upsertSourceDocument]]
   */
  def upsertWithPermissions(
    collectionPath: String,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty,
    providedHash: Option[String] = None,
    sourceId: Option[String] = None,
    check: DocumentCheck = DocumentCheck.none,
    outdated: Map[String, String] => Boolean = _ => false
  ): IO[DocumentUpsertResponse] = {
    val contentHash = providedHash.getOrElse(DocumentIngestion.contentHash(content))

    // An unchanged document a source lists becomes that source's, so the source's sync removes it
    // once it is gone. Upserts not from a source change no owner
    def keep(existing: DocumentEntry): IO[DocumentUpsertResponse] = {
      val owned = existing.copy(sourceId = sourceId.orElse(existing.sourceId))
      val waits = existing.waitingSince.isDefined
      for {
        // One that an earlier version wrote may have no text yet
        _ <- if (existing.textStored) IO.unlessA(owned == existing)(documentRegistry.put(owned))
          else documentRegistry.store(owned, content, indexed = !waits)
        indexed <- if (waits) documentRegistry.stored(documentId).flatMap(_.flatTraverse(indexOrWait)) else IO.pure(Some(existing.chunkCount))
      } yield DocumentUpsertResponse(
        documentId, indexed.getOrElse(0), "unchanged",
        if (indexed.isDefined) s"Document unchanged (hash: ${contentHash.take(8)}...)" else DocumentIngestion.NotIndexed, indexed.isDefined
      )
    }

    // One lock covers the registry read that decides "unchanged" and the writes that follow it
    checkTextSize(content) *> documentLock.withLock(documentId) {
      (DocumentIngestion.parsePath(collectionPath), documentRegistry.get(documentId).flatTap(check)).flatMapN {
        case (path, Some(existing))
            if existing.contentHash == contentHash && !outdated(existing.metadata) &&
              existing.collection.getOrElse(DefaultCollection) == path.value &&
              existing.readableBy == readableBy.map(_.value) =>
          keep(existing)

        case (path, existing) =>
          // Register the caller's hash, so the next upsert with the same hash is unchanged
          storeAndIndex(path, documentId, content, metadata, readableBy, contentHash, sourceId).map { indexed =>
            DocumentUpsertResponse(
              documentId, indexed.getOrElse(0), if (existing.isDefined) "updated" else "created", ingested(path, indexed), indexed.isDefined
            )
          }
      }
    }
  }

  /**
   * At startup: make sure the default collection exists, and move vectors that have no collection into
   * the one their document names, or else the default one. Earlier versions could run without
   * permissions and wrote such vectors, which no query can return (`collection_id = NULL`). Later ones
   * moved them to the default collection, which is public, whatever they named: those are moved on.
   *
   * The default collection is llm4s's: public, and a leaf. A named collection that does not exist is
   * created for administrators only, as nothing says who may read it. Fails, changing nothing, if one
   * cannot be created.
   *
   * @return the number of vectors moved
   */
  def ensureDefaultCollection: IO[Long] =
    for {
      first <- firstVectors
      ds <- IO.fromOption(dataSource)(new IllegalStateException("The collections need the application's connection pool"))
      existing <- blockingResult(pipelines.searchIndex.collections.get(CollectionPath.unsafe(DefaultCollection)))
      // llm4s migrates into a leaf only; failing here would keep the server from starting
      takesDocuments = existing.forall(_.isLeaf)
      _ <- IO.unlessA(takesDocuments)(IO(DocumentIngestion.logger.warn(
        s"Collection '$DefaultCollection' has sub-collections, so it takes no documents: vectors without a " +
          "collection were not migrated, and ingests that name no collection will fail"
      )))
      moved <- ConnectionPool.withTransaction(ds) { conn =>
        def orThrow[A](result: Result[A]): A = result.fold(e => throw new RuntimeException(e.message), identity)
        // First: its row stays locked until the commit, so servers starting together take turns
        val defaultId = orThrow(PgSchemaManager.createDefaultCollection(conn))
        first.fold(0L) { vectors =>
          // Before reading them: another server's llm4s may alter the table now, and a lock taken only to write would deadlock with it
          Using.resource(conn.createStatement())(_.execute(s"LOCK TABLE $vectors IN ROW EXCLUSIVE MODE"))
          val named = moveToNamedCollections(conn, vectors)
          named + (if (takesDocuments) orThrow(PgSchemaManager.migrateExistingVectors(conn, vectors, defaultId)) else 0L)
        }
      }
    } yield moved

  /** The vectors of the first index, the only one that earlier versions wrote to; none if it was removed. */
  private def firstVectors: IO[Option[String]] = pipelines.indexes.map(_.find(_.id == PgIndexRegistry.First).map(_.vectors))

  /** Repair what earlier versions left in the first index, if there still is one. */
  private def repairFirst[A](nothing: A)(repair: (Connection, String) => A): IO[A] =
    (dataSource.pure[IO], firstVectors).flatMapN {
      case (Some(ds), Some(vectors)) => ConnectionPool.withTransaction(ds)(repair(_, vectors))
      case _ => IO.pure(nothing)
    }

  /**
   * Move the vectors written without permissions to the collection their document names, if it is not the
   * default one: the one of its registry entry, or else of the vectors' metadata.
   */
  private def moveToNamedCollections(conn: Connection, vectors: String): Long = {
    def named(column: String) = s"NULLIF(NULLIF(btrim($column), ''), '$DefaultCollection')"
    // Without a collection, except the rows of a permission index that lost its collections, which llm4s leaves alone
    // too; or since moved to the default one, or without an entry to any other than they name
    val unplaced =
      s"""WITH unplaced AS (
         |  SELECT v.id, v.metadata->>'docId' AS doc, n.name
         |  FROM $vectors v LEFT JOIN llm4s_collections c ON c.id = v.collection_id
         |  LEFT JOIN document_registry r ON r.document_id = v.metadata->>'docId'
         |  CROSS JOIN LATERAL (SELECT COALESCE(NULLIF(${named("r.collection")}, '${DocumentIngestion.MovingCollection}'), ${named("v.metadata->>'collection'")}) AS name) n
         |  WHERE ${DocumentIngestion.byEarlierVersion("v.metadata->>'docId'")} AND ((v.collection_id IS NULL AND NOT v.id ~ '^coll-[0-9]+-.*-chunk-[0-9]+$$')
         |    OR (n.name <> c.path AND (c.path = '$DefaultCollection' OR r.document_id IS NULL) AND NOT ${DocumentIngestion.writtenToCollection("v")}))
         |) """.stripMargin

    def update(sql: String, paths: Iterable[String]*): Int = Using.resource(conn.prepareStatement(sql)) { stmt =>
      paths.zipWithIndex.foreach { case (p, i) => stmt.setArray(i + 1, conn.createArrayOf("text", p.toArray[AnyRef])) }
      stmt.executeUpdate()
    }
    def query[A](sql: String, paths: Iterable[String]*)(row: ResultSet => A): List[A] = Using.resource(conn.prepareStatement(sql)) { stmt =>
      paths.zipWithIndex.foreach { case (p, i) => stmt.setArray(i + 1, conn.createArrayOf("text", p.toArray[AnyRef])) }
      Using.resource(stmt.executeQuery())(rs => Iterator.continually(rs).takeWhile(_.next()).map(row).toList)
    }

    // Registry entries that name no collection are written again from the vectors, by repairIncomplete. So that
    // the next upsert removes it, also mark documents of which an older copy was left in a collection.
    update(
      s"""${unplaced}UPDATE document_registry r SET content_hash = '${DocumentIngestion.IncompleteHash}',
         |  collection = CASE WHEN r.collection IS DISTINCT FROM v.name THEN '${DocumentIngestion.MovingCollection}' ELSE r.collection END
         |FROM unplaced v WHERE r.document_id = v.doc AND (r.collection IS DISTINCT FROM v.name OR EXISTS (
         |  SELECT 1 FROM $vectors o WHERE ${DocumentIngestion.writtenToCollection("o")} AND o.metadata @> jsonb_build_object('docId', r.document_id)
         |))""".stripMargin
    )

    val names = query(s"${unplaced}SELECT DISTINCT name FROM unplaced WHERE name IS NOT NULL")(_.getString(1))
    def ancestors(path: String): List[String] =
      path.split('/').toList.inits.toList.drop(1).filter(_.nonEmpty).map(_.mkString("/"))
    val wanted = (names ++ names.flatMap(ancestors)).distinct
    // (is a leaf, holds documents); the default one is about to
    val existing = query(
      s"""SELECT path, is_leaf, path = '$DefaultCollection' OR EXISTS (SELECT 1 FROM $vectors v WHERE v.collection_id = c.id)
         |FROM llm4s_collections c WHERE path = ANY(?)""".stripMargin, wanted
    )(rs => rs.getString(1) -> (rs.getBoolean(2), rs.getBoolean(3))).toMap

    val impossible = names.filter { path =>
      CollectionPath.create(path).isLeft || existing.get(path).exists(!_._1) || names.exists(_.startsWith(path + "/")) ||
        (!existing.contains(path) && ancestors(path).exists(existing.get(_).contains((true, true))))
    }
    if (impossible.nonEmpty)
      throw new IllegalStateException(DocumentIngestion.unusableCollections(impossible.sorted, vectors))

    val created = wanted.filterNot(existing.contains)
    update(
      s"""INSERT INTO llm4s_collections (path, parent_path, queryable_by, is_leaf)
         |SELECT path, NULLIF(regexp_replace(path, '/?[^/]+$$', ''), ''), '{${DocumentIngestion.Nobody.mkString}}', path = ANY(?)
         |FROM unnest(?) path""".stripMargin, names, created
    )
    update("UPDATE llm4s_collections SET is_leaf = FALSE WHERE is_leaf AND path = ANY(?)", created.flatMap(ancestors))
    if (created.nonEmpty)
      DocumentIngestion.logger.warn(
        s"Documents indexed without permissions name collections that did not exist: ${created.sorted.mkString("'", "', '", "'")}. " +
          "They were created, and only administrators may use them until you set who may query them (PUT /api/v1/collections/{path}/permissions)"
      )
    if (names.isEmpty) 0L
    else update(s"${unplaced}UPDATE $vectors v SET collection_id = c.id FROM unplaced u JOIN llm4s_collections c ON c.path = u.name WHERE v.id = u.id").toLong
  }

  /**
   * At startup, after [[ensureDefaultCollection]]: register the documents that ingestion sources of early versions
   * indexed without a registry entry, from their vectors. They are marked incomplete, so that [[repairIncomplete]]
   * adds the rest and the next upsert indexes them again.
   *
   * Vectors written into a collection always had an entry. Without one their document was deleted while the
   * server ran without permissions, which left them, or its first ingest did not finish. Those are only
   * logged, so from here on no entry means deleted. So are documents registered in another collection than all their
   * vectors are in: nothing says which is right, and searches leave them out.
   */
  def registerUnregistered: IO[Unit] =
    repairFirst((Seq.empty[String], Seq.empty[String], Seq.empty[String])) { (conn, vectors) =>
      // One statement, so that it scans the vectors once, and sees them and the entries at the same moment
      Using.resource(conn.prepareStatement(
        s"""WITH held AS MATERIALIZED (
           |  SELECT DISTINCT v.metadata->>'docId' AS doc, NULLIF(c.path, '$DefaultCollection') AS collection,
           |    COALESCE(v.readable_by, '{${DocumentIngestion.Nobody.mkString}}') AS readable_by,
           |    ${DocumentIngestion.writtenToCollection("v")} AS by_collection
           |  FROM $vectors v JOIN llm4s_collections c ON c.id = v.collection_id
           |  WHERE ${DocumentIngestion.byEarlierVersion("v.metadata->>'docId'")}
           |), missing AS (
           |  SELECT * FROM held WHERE doc IS NOT NULL AND NOT EXISTS (SELECT 1 FROM document_registry WHERE document_id = doc)
           |), registered AS (
           |  INSERT INTO document_registry (document_id, content_hash, collection, readable_by)
           |  SELECT DISTINCT ON (doc) doc, '${DocumentIngestion.IncompleteHash}', collection, readable_by
           |  FROM missing WHERE NOT by_collection ORDER BY doc
           |  ON CONFLICT DO NOTHING RETURNING document_id
           |) SELECT ARRAY(SELECT document_id FROM registered),
           |  ARRAY(SELECT doc FROM missing EXCEPT SELECT document_id FROM registered),
           |  ARRAY(SELECT document_id FROM document_registry r
           |    WHERE r.collection IS DISTINCT FROM '${DocumentIngestion.MovingCollection}' AND r.document_id IN (SELECT doc FROM held)
           |    AND NOT EXISTS (SELECT 1 FROM held
           |      WHERE doc = r.document_id AND collection IS NOT DISTINCT FROM NULLIF(r.collection, '$DefaultCollection')))""".stripMargin
      )) { stmt =>
        Using.resource(stmt.executeQuery()) { rs =>
          rs.next()
          def ids(column: Int): Seq[String] = rs.getArray(column).getArray.asInstanceOf[Array[String]].toSeq
          (ids(1), ids(2), ids(3))
        }
      }
    }.flatMap { case (registered, deleted, elsewhere) =>
      def log(ids: Seq[String], what: String) =
        IO.whenA(ids.nonEmpty)(IO(DocumentIngestion.logger.warn(s"${ids.size} documents $what: ${ids.sorted.take(10).mkString(", ")}")))
      log(registered, "were indexed by an earlier version without being registered, and are registered now") *>
        log(deleted, "have vectors but are not registered: they were deleted, or their first ingest did not finish. Searches do not " +
          "find them. Delete them by id to remove the vectors, or send them again") *>
        log(elsewhere, "are registered in another collection than their vectors are in. Searches do not find them. Delete them by " +
          "id and send them again: sent again only, they can count as unchanged")
    }

  /**
   * At startup: give registry entries with no readers the ones their vectors have,
   * and repair the entries of interrupted ingests ([[repairIncomplete]]). Servers from before the
   * registry recorded readers left entries without them, and the document endpoints would take
   * those as readable by anyone in the collection.
   */
  def restoreReaders: IO[Int] =
    (fillEmptyReaders, repairIncomplete).mapN(_ + _)

  /**
   * Make the registry entries of ingests by earlier versions that did not finish describe the
   * vectors that are there: their collection, readers and metadata, whether the ingest stopped
   * before or after writing them. The hash stays incomplete, so the next upsert indexes the
   * document again. An entry registered for a new document that got no vectors is removed. One
   * whose vectors do not all agree stays restricted, and so does one that names another collection than
   * its vectors are in without being marked as moving: no ingest leaves that, and the vectors' may admit more people.
   *
   * An ingest that a server of an earlier version runs at this moment
   * is not detected, so its entry may admit the old readers until it finishes.
   */
  private def repairIncomplete: IO[Int] =
    repairFirst(0) { (conn, vectors) =>
      val entries = s"r.content_hash = '${DocumentIngestion.IncompleteHash}' AND ${DocumentIngestion.byEarlierVersion("r.document_id")}"
      // What moveDocument adds to each chunk's metadata is left out: docId, chunkIndex and chunk.*
      val repair =
        s"""UPDATE document_registry r SET
           |  collection = NULLIF(v.path, '$DefaultCollection'),
           |  readable_by = v.readable_by,
           |  chunk_count = v.chunks,
           |  metadata = (SELECT COALESCE(jsonb_object_agg(m.key, m.value), '{}') FROM jsonb_each(v.metadata) m
           |              WHERE m.key NOT IN ('docId', 'chunkIndex') AND NOT starts_with(m.key, 'chunk.'))
           |             || CASE v.path WHEN '$DefaultCollection' THEN '{}' ELSE jsonb_build_object('collection', v.path) END
           |FROM document_registry i CROSS JOIN LATERAL (
           |  SELECT MIN(c.path) AS path, MIN(e.readable_by) AS readable_by, COUNT(*) AS chunks, (array_agg(e.metadata))[1] AS metadata
           |  FROM $vectors e JOIN llm4s_collections c ON c.id = e.collection_id
           |  WHERE e.metadata @> jsonb_build_object('docId', i.document_id)
           |  HAVING MIN(c.path) = MAX(c.path) AND MIN(e.readable_by) = MAX(e.readable_by)
           |) v
           |WHERE i.document_id = r.document_id AND i.content_hash = r.content_hash AND $entries
           |  AND COALESCE(r.collection, '$DefaultCollection') IN (v.path, '${DocumentIngestion.MovingCollection}')""".stripMargin
      val removeUnindexed =
        s"""DELETE FROM document_registry r WHERE r.chunk_count = 0 AND $entries
           |  AND NOT EXISTS (SELECT 1 FROM $vectors e WHERE e.metadata @> jsonb_build_object('docId', r.document_id))""".stripMargin
      Seq(repair, removeUnindexed).map(sql => Using.resource(conn.createStatement())(_.executeUpdate(sql))).sum
    }

  private def fillEmptyReaders: IO[Int] =
    repairFirst(0) { (conn, vectors) =>
      Using.resource(conn.createStatement())(_.executeUpdate(
        s"""UPDATE document_registry r SET readable_by = v.readable_by
           |FROM $vectors v
           |WHERE r.document_id = v.metadata->>'docId' AND r.readable_by = '{}'
           |  AND cardinality(v.readable_by) > 0 AND ${DocumentIngestion.byEarlierVersion("r.document_id")}""".stripMargin
      ))
    }
}

object DocumentIngestion {

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[DocumentIngestion])

  /** Tika metadata kept on an uploaded document (lower-cased keys; `dc:` is dropped). */
  private val ExtractedMetadataKeys: Set[String] = Set("dc:title", "title", "dc:creator", "author")

  /**
   * The registered hash of a document of which an earlier version was changing the vectors when it stopped.
   * No content hashes to it, so the next upsert indexes the document again.
   */
  val IncompleteHash: String = "incomplete"

  /**
   * The registered collection of a document that an earlier version was moving to another one when it stopped: its
   * vectors are in one of the two. Not a valid collection path, so neither a user nor a collection-restricted token has
   * access to it.
   */
  val MovingCollection: String = "(moving)"

  /** What a client is told whose document is stored and waits. */
  val NotIndexed: String = "Stored, but not searchable yet: it could not be indexed now, and will be tried again"

  /** How many waiting documents are read at once. */
  private val BatchSize = 20

  /** The longest time until the next attempt, and between the rounds of [[DocumentIngestion.indexWaiting]] in an outage. */
  private val MaxDelay = 10.minutes
  private val MaxPause = 5.minutes

  /** The longest time until the next attempt if the document itself is refused: only another configuration can help. */
  private val MaxDelayOfDocument = 6.hours

  private val NoText = InvalidRequestError("the text of this version is not stored: send the document again")

  /** Failures to index, which an outage makes many of. */
  private val failures = RateLimitedLogger(logger, throttle = 10.seconds, throttleCount = Int.MaxValue)

  /** Whether indexing failed because of the document, so that others may work. */
  private def isOwnFault(error: Throwable): Boolean = error match {
    case e: Llm4sFailure => e.error.httpStatus.exists(Set(400, 413, 422)) || (e.error match {
      case _: ValidationError | _: InvalidInputError | _: ContextLengthError | _: ContentFilteredError => true
      case _ => false
    })
    case _: ServiceError => true
    case _ => false
  }

  /** The error in a few words. Not its message, which can quote the document or a credential. */
  private def describe(error: Throwable): String = error match {
    case e: Llm4sFailure => e.error.getClass.getSimpleName + e.error.httpStatus.orElse(e.error.code).fold("")(code => s" ($code)")
    case e: ServiceError => e.message
    case e: ActiveIndex.EmbeddingUnavailable => e.getMessage
    case e: SQLException => s"database error (${e.getSQLState})"
    case e => e.getClass.getSimpleName
  }

  /** [[describe]], and the first line of the message: PostgreSQL quotes the row that it refuses in the second. */
  private def forLog(documentId: String, error: Throwable): String =
    s"${describe(error)}: ${UrlPolicy.maskError(documentId, String.valueOf(error.getMessage).linesIterator.nextOption().mkString)}"

  /** SQL: whether the document `id` was last written by an earlier version, so that its entry can be repaired from its vectors. */
  private def byEarlierVersion(id: String): String =
    s"NOT EXISTS (SELECT 1 FROM index_documents i WHERE i.index_id = ${PgIndexRegistry.First} AND i.document_id = $id)"

  /** SQL: whether the vector `v` (an alias) has the id llm4s gives it when it is written into its collection. */
  private def writtenToCollection(v: String): String =
    s"($v.id = concat('coll-', $v.collection_id, '-', $v.metadata->>'docId', '-chunk-', $v.metadata->>'chunkIndex'))"

  private def unusableCollections(names: Seq[String], vectors: String): String = {
    val name = names.head.replace("'", "''")
    val unplaced = s"id !~ '^coll-[0-9]+-.*-chunk-[0-9]+$$' AND (collection_id IS NULL OR collection_id = " +
      s"(SELECT id FROM llm4s_collections WHERE path = '${RAGService.DefaultCollection}'))"
    s"Documents indexed without permissions name collections that cannot hold documents: ${names.mkString("'", "', '", "'")}. " +
      "A path consists of letters, digits, '_' and '-', with '/' between levels, and a collection with sub-collections holds no " +
      "documents. Nothing was changed. Give these documents another collection and start again; for example, to move those of one " +
      s"collection to '${RAGService.DefaultCollection}', which everybody may read: UPDATE $vectors SET metadata = metadata - 'collection' " +
      s"WHERE metadata->>'collection' = '$name' AND $unplaced; " +
      s"UPDATE document_registry SET collection = NULL, content_hash = '$IncompleteHash' " +
      s"WHERE collection = '$name' AND document_id IN (SELECT metadata->>'docId' FROM $vectors WHERE $unplaced)"
  }

  /** What llm4s stores for "nobody but an administrator" (`Visibility.Nobody`): no principal has id 0. */
  private val Nobody: Set[Int] = Set(0)

  /** SHA-256 of the content, for change detection. */
  def contentHash(content: String): String =
    MessageDigest.getInstance("SHA-256").digest(content.getBytes("UTF-8")).map("%02x".format(_)).mkString

  def parsePath(path: String): IO[CollectionPath] =
    IO.fromEither(
      CollectionPath.create(path).left.map(e => InvalidRequestError(s"Invalid collection path '$path': ${e.message}"))
    )
}
