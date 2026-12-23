package org.llm4s.ragbox.service

import cats.effect.{IO, Outcome}
import cats.syntax.all._
import org.llm4s.chunking.{ChunkMetadata, DocumentChunk}
import org.llm4s.extract.TikaDocumentExtractor
import org.llm4s.rag.permissions._
import org.llm4s.rag.permissions.pg.PgSchemaManager
import org.llm4s.ragbox.config.{AppConfig, RuntimeSettings}
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.registry.{CollectionConfigRegistry, DocumentEntry, DocumentRegistry}
import org.llm4s.ragbox.service.RagPipelines.blockingResult
import org.llm4s.ragbox.store.ChunkStore
import org.llm4s.types.Result

import java.security.MessageDigest
import java.sql.{Connection, ResultSet}
import java.time.Instant
import javax.sql.DataSource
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
 * '''Replacing a document.''' Nothing of the old version is deleted before the new one is embedded;
 * llm4s then replaces its vectors, rolling back if that fails. The vectors, the chunk store and the
 * registry are separate writes, so the registered hash is set to
 * [[DocumentIngestion.IncompleteHash]] before the first and to the new content's hash after the
 * last: an update that stops in between is indexed again by the next upsert, whatever its content.
 * A delete that stops part way leaves its documents marked the same way.
 *
 * '''The stored text.''' The registry keeps each document's full text, written with the final entry, so
 * that hash, text and revision change together: a write that fails or stops before leaves
 * the old text, marked as not that of the entry (see [[DocumentEntry.textStored]]). A document indexed before texts were
 * stored gets its text with its next write, without being indexed again if it is unchanged.
 *
 * '''Access while a document is replaced.''' Search follows the vectors, the document endpoints the
 * registry, so the registry never admits anyone the vectors would not: from before the vectors
 * change until the last write, the entry admits only who may read both the old and the new version
 * (see [[restrictWhileIncomplete]]). If the ingest fails, or the server stops and restarts, the
 * entry is made to describe the vectors again (see [[repairIncomplete]]).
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
   * one (and a collection config registry is attached), otherwise the runtime settings.
   */
  def effectiveChunking(collection: Option[String], filename: Option[String]): IO[EffectiveCollectionConfig] = {
    val current = pipelines.current
    val defaultMaxSize = RuntimeSettings.defaultMaxSize(current.chunkSize)
    (collection, collectionConfigs) match {
      case (Some(c), Some(registry)) =>
        registry.getEffective(c, filename, current.chunkingStrategy, current.chunkSize, defaultMaxSize, current.chunkOverlap)
      case _ =>
        IO.pure(CollectionConfigRegistry.resolveEffective(
          None, filename, current.chunkingStrategy, current.chunkSize, defaultMaxSize, current.chunkOverlap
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
   * Delete a document by ID: its stored text first, then its vectors, its visible chunks and its
   * registry entry. llm4s's `RAG.deleteDocument` removes it from every collection.
   */
  def deleteDocument(documentId: String, check: DocumentCheck = DocumentCheck.none): IO[Unit] =
    documentLock.withLock(documentId) {
      documentRegistry.get(documentId).flatMap(check) *>
        documentRegistry.removeText(Some(documentId), DocumentIngestion.IncompleteHash) *>
        deleteVectors(documentId) *> chunkStore.deleteByDocument(documentId) *> documentRegistry.remove(documentId)
    }

  private def deleteVectors(documentId: String): IO[Unit] =
    pipelines.withCurrent(r => blockingResult(r.deleteDocument(documentId)))

  /**
   * Delete every document. llm4s refuses `RAG.clear()` with a [[SearchIndex]] (it would bypass the
   * permission API), so each collection is cleared through the index; the collections and
   * their permissions stay. It waits for the writes in progress, and later ones wait for it.
   */
  def clearAll: IO[Unit] = {
    val index = pipelines.searchIndex
    val clearVectors = blockingResult(index.collections.list()).flatMap(_.toList.traverse_(c => blockingResult(index.clearCollection(c.path))))
    documentLock.withAllLocked(documentRegistry.removeText(None, DocumentIngestion.IncompleteHash) *> clearVectors *> chunkStore.clear() *> documentRegistry.clear())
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

  private def unchanged(documentId: String, chunks: Int, contentHash: String): DocumentUpsertResponse =
    DocumentUpsertResponse(
      documentId = documentId,
      chunks = chunks,
      action = "unchanged",
      message = s"Document unchanged (hash: ${contentHash.take(8)}...)"
    )

  /**
   * An unchanged document a source lists becomes that source's, so the source's sync removes it
   * once it is gone - without re-embedding anything. Upserts not from a source change no owner.
   * Its text is stored if it is not yet.
   */
  private def updateUnchanged(existing: DocumentEntry, sourceId: Option[String], content: String): IO[Unit] = {
    val updated = existing.copy(sourceId = sourceId.orElse(existing.sourceId))
    IO.unlessA(updated == existing && existing.textStored)(documentRegistry.put(updated, Option.when(!existing.textStored)(content)))
  }

  /**
   * Chunk a document once, with the chunking its collection and file name resolve to (see
   * [[effectiveChunking]]), on the blocking pool (the semantic chunker calls the embedding
   * provider).
   */
  private def chunkContent(
    documentId: String,
    content: String,
    metadata: Map[String, String],
    collection: Option[String]
  ): IO[Seq[DocumentChunk]] =
    for {
      effective <- effectiveChunking(collection, RAGService.sourceName(documentId, metadata))
      chunker <- pipelines.chunkerFor(effective.strategy)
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

  /**
   * Before a document's stores change: make sure its registered hash matches no content until
   * [[recordIngest]] sets the new one, and narrow who may use the document to those whom both
   * the version `next` replaces and `next` admit, as its vectors are the one's or the other's until
   * `next` is registered. A new document is registered first, so that its id is protected.
   */
  private def restrictWhileIncomplete(next: DocumentEntry): IO[Unit] =
    documentRegistry.get(next.documentId).flatMap { existing =>
      documentRegistry.put(existing.fold(next)(old => old.copy(
        collection = if (old.collection == next.collection) old.collection else Some(DocumentIngestion.MovingCollection),
        readableBy = DocumentIngestion.readersOfBoth(old.readableBy, next.readableBy)
      )).copy(contentHash = DocumentIngestion.IncompleteHash))
    }

  /** After a successful ingest: store the document's indexed chunks and register the document, with its text. */
  private def recordIngest(
    documentId: String,
    content: String,
    chunks: Seq[ChunkInfo],
    contentHash: String,
    chunkCount: Int,
    metadata: Map[String, String],
    collection: Option[String],
    readableBy: Set[Int],
    sourceId: Option[String]
  ): IO[Unit] = {
    val now = Instant.now()
    chunkStore.store(documentId, chunks) *>
      documentRegistry.put(DocumentEntry(
        documentId = documentId,
        contentHash = contentHash,
        chunkCount = chunkCount,
        metadata = metadata,
        collection = collection,
        indexedAt = now,
        updatedAt = now,
        readableBy = readableBy,
        sourceId = sourceId
      ), Some(content))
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
      ingestIntoCollection(collectionPath, documentId, content, metadata, readableBy, DocumentIngestion.contentHash(content), None)
    }

  /**
   * Ingest into a collection: chunk the document once (with its collection's chunking, see
   * [[chunkContent]]), embed the chunks, and hand them to llm4s's `SearchIndex.moveDocument`, which
   * in one transaction writes them and deletes the document's old chunks from every collection.
   * `RAG.ingestChunksWithPermissions` would keep the copies in other collections.
   *
   * Written in this order: the registry entry, incomplete and restricted; the vectors; the chunk
   * store; the final registry entry, with the text.
   */
  private def ingestIntoCollection(
    collectionPath: String,
    documentId: String,
    content: String,
    metadata: Map[String, String],
    readableBy: Set[PrincipalId],
    contentHash: String,
    sourceId: Option[String]
  ): IO[DocumentUploadResponse] =
    for {
      path <- DocumentIngestion.parsePath(collectionPath)
      index = pipelines.searchIndex
      // llm4s refuses these too, but only after the document is embedded, and not as the caller's mistake
      _ <- blockingResult(index.collections.get(path)).flatMap {
        case None => IO.raiseError(InvalidRequestError(s"Collection not found: ${path.value}"))
        case Some(found) => IO.raiseUnless(found.isLeaf)(InvalidRequestError(s"Collection '${path.value}' cannot hold documents: it is not a leaf"))
      }
      chunks <- chunkContent(documentId, content, metadata, Some(path.value))
      embeddings <- pipelines.embed(chunks.map(_.content))
      embedded = chunks.zip(embeddings).map { case (chunk, embedding) =>
        ChunkWithEmbedding(
          content = chunk.content,
          embedding = embedding,
          chunkIndex = chunk.index,
          metadata = ChunkMetadata.toRecordMetadata(chunk.metadata)
        )
      }
      // The registry records documents in the default collection with no collection, which is
      // how it has always represented "default" (see PgDocumentRegistry.listIdsByCollection).
      registeredCollection = Option.when(path.value != DefaultCollection)(path.value)
      registeredMetadata = metadata ++ registeredCollection.map("collection" -> _)
      readers = readableBy.map(_.value)
      now = Instant.now()
      chunkCount <- (for {
        _ <- restrictWhileIncomplete(DocumentEntry(
          documentId, contentHash, chunkCount = 0, registeredMetadata, registeredCollection, now, now, readers, sourceId
        ))
        ids <- blockingResult(index.moveDocument(path, documentId, embedded, metadata, readableBy))
        _ <- recordIngest(
          documentId = documentId,
          content = content,
          chunks = chunkInfos(documentId, registeredCollection, chunks, ids),
          contentHash = contentHash,
          chunkCount = ids.size,
          metadata = registeredMetadata,
          collection = registeredCollection,
          readableBy = readers,
          sourceId = sourceId
        )
      } yield ids.size).guaranteeCase {
        case Outcome.Succeeded(_) => IO.unit
        // If this fails too, the entry stays restricted until the next upsert or restart
        case _ => repairIncomplete(Some(documentId)).attempt.void
      }
    } yield DocumentUploadResponse(
      documentId = documentId,
      chunks = chunkCount,
      message = s"Successfully indexed $chunkCount chunks in ${path.value}"
    )

  /**
   * Upsert a document with permission controls (idempotent create/update).
   *
   * The document is unchanged - and not re-indexed - only when its content hash, collection and
   * access list all match the registry. Otherwise it is re-ingested, which replaces it in
   * whichever collection holds it (see [[ingestIntoCollection]]). A client that provides the hash
   * vouches that it changes with the content.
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

    def ingest(action: String): IO[DocumentUpsertResponse] =
      // Register the caller's hash, so the next upsert with the same hash is unchanged
      ingestIntoCollection(collectionPath, documentId, content, metadata, readableBy, contentHash, sourceId)
        .map(result => DocumentUpsertResponse(result.documentId, result.chunks, action, result.message))

    // One lock covers the registry read that decides "unchanged" and the writes that follow it
    checkTextSize(content) *> documentLock.withLock(documentId) {
      (DocumentIngestion.parsePath(collectionPath), documentRegistry.get(documentId).flatTap(check)).flatMapN {
        case (path, Some(existing))
            if existing.contentHash == contentHash && !outdated(existing.metadata) &&
              existing.collection.getOrElse(DefaultCollection) == path.value &&
              existing.readableBy == readableBy.map(_.value) =>
          // Content, collection and access list unchanged - skip re-indexing
          updateUnchanged(existing, sourceId, content).as(unchanged(documentId, existing.chunkCount, contentHash))

        case (_, existing) =>
          ingest(if (existing.isDefined) "updated" else "created")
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
        val named = moveToNamedCollections(conn)
        named + (if (takesDocuments) orThrow(PgSchemaManager.migrateExistingVectors(conn, config.database.tableName, defaultId)) else 0L)
      }
    } yield moved

  /**
   * Move the vectors written without permissions to the collection their document names, if it is not the
   * default one: the one of its registry entry, or else of the vectors' metadata.
   */
  private def moveToNamedCollections(conn: Connection): Long = {
    val vectors = config.database.tableName
    def named(column: String) = s"NULLIF(NULLIF(btrim($column), ''), '$DefaultCollection')"
    // Without a collection, except the rows of a permission index that lost its collections, which llm4s leaves alone
    // too; or since moved to the default one, or without an entry to any other than they name
    val unplaced =
      s"""WITH unplaced AS (
         |  SELECT v.id, v.metadata->>'docId' AS doc, n.name
         |  FROM $vectors v LEFT JOIN llm4s_collections c ON c.id = v.collection_id
         |  LEFT JOIN document_registry r ON r.document_id = v.metadata->>'docId'
         |  CROSS JOIN LATERAL (SELECT COALESCE(NULLIF(${named("r.collection")}, '${DocumentIngestion.MovingCollection}'), ${named("v.metadata->>'collection'")}) AS name) n
         |  WHERE (v.collection_id IS NULL AND NOT v.id ~ '^coll-[0-9]+-.*-chunk-[0-9]+$$')
         |    OR (n.name <> c.path AND (c.path = '$DefaultCollection' OR r.document_id IS NULL) AND NOT ${DocumentIngestion.writtenToCollection("v")})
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
    dataSource.traverse_ { ds =>
      ConnectionPool.withTransaction(ds) { conn =>
        // One statement, so that it scans the vectors once, and sees them and the entries at the same moment
        Using.resource(conn.prepareStatement(
          s"""WITH held AS MATERIALIZED (
             |  SELECT DISTINCT v.metadata->>'docId' AS doc, NULLIF(c.path, '$DefaultCollection') AS collection,
             |    COALESCE(v.readable_by, '{${DocumentIngestion.Nobody.mkString}}') AS readable_by,
             |    ${DocumentIngestion.writtenToCollection("v")} AS by_collection
             |  FROM ${config.database.tableName} v JOIN llm4s_collections c ON c.id = v.collection_id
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
    }

  /**
   * At startup: give registry entries with no readers the ones their vectors have,
   * and repair the entries of interrupted ingests ([[repairIncomplete]]). Servers from before the
   * registry recorded readers left entries without them, and the document endpoints would take
   * those as readable by anyone in the collection.
   */
  def restoreReaders: IO[Int] =
    (fillEmptyReaders, repairIncomplete(None)).mapN(_ + _)

  /**
   * Make the registry entries of ingests that did not finish (of one document, or all) describe the
   * vectors that are there: their collection, readers and metadata, whether the ingest stopped
   * before or after writing them. The hash stays incomplete, so the next upsert indexes the
   * document again. An entry registered for a new document that got no vectors is removed. One
   * whose vectors do not all agree stays restricted, and so does one that names another collection than
   * its vectors are in without being marked as moving: no ingest leaves that, and the vectors' may admit more people.
   *
   * At startup ([[restoreReaders]], all documents) another replica's ingest running at this moment
   * is not detected, so its entry may admit the old readers until it finishes. After a failed
   * ingest (one document) the caller holds the document's [[DocumentLock]], so nothing races it.
   */
  private def repairIncomplete(documentId: Option[String]): IO[Int] =
    dataSource.fold(IO.pure(0)) { ds =>
      ConnectionPool.withTransaction(ds) { conn =>
        val vectors = config.database.tableName
        val entries = "r.content_hash = ? AND (?::text IS NULL OR r.document_id = ?)"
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
        Seq(repair, removeUnindexed).map(sql => Using.resource(conn.prepareStatement(sql)) { stmt =>
          stmt.setString(1, DocumentIngestion.IncompleteHash)
          stmt.setString(2, documentId.orNull)
          stmt.setString(3, documentId.orNull)
          stmt.executeUpdate()
        }).sum
      }
    }

  private def fillEmptyReaders: IO[Int] =
    dataSource.fold(IO.pure(0)) { ds =>
      ConnectionPool.withConnection(ds) { conn =>
        Using.resource(conn.createStatement())(_.executeUpdate(
          s"""UPDATE document_registry r SET readable_by = v.readable_by
             |FROM ${config.database.tableName} v
             |WHERE r.document_id = v.metadata->>'docId' AND r.readable_by = '{}'
             |  AND cardinality(v.readable_by) > 0""".stripMargin
        ))
      }
    }
}

object DocumentIngestion {

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[DocumentIngestion])

  /** Tika metadata kept on an uploaded document (lower-cased keys; `dc:` is dropped). */
  private val ExtractedMetadataKeys: Set[String] = Set("dc:title", "title", "dc:creator", "author")

  /**
   * The registered hash of a document whose stores are being changed, or were when an update or a
   * delete was interrupted. No content hashes to it, so the next upsert indexes the document again.
   */
  val IncompleteHash: String = "incomplete"

  /**
   * The registered collection of a document that is moving to another one, or was when the move was
   * interrupted: its vectors are in one of the two. Not a valid collection path, so neither a user
   * nor a collection-restricted token has access to it.
   */
  val MovingCollection: String = "(moving)"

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

  /**
   * Readers that both access lists admit. An empty list admits everyone in the collection, so it
   * does not narrow the other; lists with no principal in common admit nobody.
   */
  private[service] def readersOfBoth(a: Set[Int], b: Set[Int]): Set[Int] =
    if (a.isEmpty) b
    else if (b.isEmpty) a
    else Some(a.intersect(b)).filter(_.nonEmpty).getOrElse(Nobody)

  /** SHA-256 of the content, for change detection. */
  def contentHash(content: String): String =
    MessageDigest.getInstance("SHA-256").digest(content.getBytes("UTF-8")).map("%02x".format(_)).mkString

  def parsePath(path: String): IO[CollectionPath] =
    IO.fromEither(
      CollectionPath.create(path).left.map(e => InvalidRequestError(s"Invalid collection path '$path': ${e.message}"))
    )
}
