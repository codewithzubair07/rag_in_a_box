package org.llm4s.ragbox.service

import cats.effect.IO
import cats.syntax.all._
import fs2.Stream
import org.llm4s.chunking.ChunkingConfig
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.metrics.MetricsCollector
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.metrics.AppMetrics.{Outcome, QueryKind}
import org.llm4s.rag.RAG
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.auth.{PermissionContext, Principal}
import org.llm4s.ragbox.config.{AppConfig, RuntimeSettings}
import org.llm4s.ragbox.db.VectorIndex
import org.llm4s.ragbox.service.Llm4sPipeline.{ChatTurn, PipelineSettings}
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.registry.{CollectionConfigRegistry, CollectionScope, DocumentEntry, DocumentEntryPage, DocumentRegistry, PgDocumentRegistry, PgIndexRegistry}
import org.llm4s.ragbox.store.{ChunkStore, PgChunkStore}
import org.llm4s.vectorstore.MetadataFilter

import javax.sql.DataSource
import scala.concurrent.duration._

/**
 * ragbox's RAG operations, the one service the routes use. It is a thin facade over cohesive
 * services that share the llm4s components in [[RagPipelines]]:
 *
 *  - [[DocumentIngestion]]: ingest, upsert, delete and prune documents (chunking, embedding,
 *    collections, the chunk store and the document registry)
 *  - [[QueryService]]: search, answers and chat replies, with their metrics
 *  - [[StatsService]]: statistics, chunks and sync status (the visibility API)
 *  - [[SystemInfoService]]: health, readiness, configuration views and providers
 *
 * It also decides, in one place, what a request may read: [[answer]], [[searchAs]] and [[chatAs]]
 * filter by the caller's permissions, and [[createDocument]] / [[upsertAs]] resolve access lists.
 * Its methods are what tests override (`MockRAGService`), so the composite ones go through the
 * overridable ones.
 *
 * @param openIndex         llm4s's view of an index of the documents, with their collections and readers, by its id and table
 * @param providerRegistry  where the embedding provider is resolved; tests pass one holding a
 *                          deterministic in-process embedder
 * @param dataSource        the application's shared connection pool, for the pipelines and the
 *                          collection setup in [[ensureDefaultCollection]]
 * @param runtimeSettings   the runtime-modifiable settings; `Main` passes the
 *                          `RuntimeConfigManager`. By default the configuration file's, fixed.
 * @param collectionConfigs per-collection chunking configs; without them every document is
 *                          chunked with the runtime settings
 * @param documentLock      what keeps writes of one document apart across servers; `create` uses
 *                          PostgreSQL advisory locks
 * @param metrics           where queries and the answer LLM's calls are counted and timed
 * @param indexRecords      the record of the index, whose embedding model is used; without it, the configured one is
 */
class RAGService(
  config: AppConfig,
  documentRegistry: DocumentRegistry,
  chunkStore: ChunkStore,
  openIndex: (Int, String) => SearchIndex,
  providerRegistry: ProviderRegistry = ProviderRegistry.default,
  dataSource: Option[DataSource] = None,
  runtimeSettings: Option[RuntimeSettings] = None,
  collectionConfigs: Option[CollectionConfigRegistry] = None,
  documentLock: DocumentLock = DocumentLock.none,
  metrics: Option[AppMetrics] = None,
  indexRecords: Option[PgIndexRegistry] = None
) {

  private val index = indexRecords.map(new ActiveIndex(config, providerRegistry, runtimeSettings.getOrElse(RuntimeSettings.fixed(config)), _))
  private val pipelines = new RagPipelines(config, providerRegistry, openIndex, runtimeSettings, metrics.fold(MetricsCollector.noop)(_.llm), dataSource, index)
  private val documents = new DocumentIngestion(config, pipelines, documentRegistry, chunkStore, dataSource, collectionConfigs, documentLock)
  private val rebuild = (index, dataSource).mapN(new IndexRebuild(_, pipelines, _))
  private val queries = new QueryService(pipelines, metrics)
  private val stats = new StatsService(pipelines, documentRegistry, chunkStore)
  private val system = new SystemInfoService(config, pipelines, documentRegistry)

  /** llm4s's view of the active index, as it was read last. */
  def searchIndex: SearchIndex = pipelines.searchIndex

  /** PrincipalStore for user/group ids. */
  def principals: PrincipalStore = searchIndex.principals

  /** CollectionStore for the collection hierarchy. */
  def collections: CollectionStore = searchIndex.collections

  /** The runtime settings in effect now. */
  def currentSettings: RuntimeConfig = pipelines.current

  /** The pipeline settings the current runtime settings select. */
  def currentPipelineSettings: PipelineSettings = pipelines.currentPipelineSettings

  /**
   * The pipeline settings `overrides` select over the current runtime settings, or an
   * [[InvalidRequestError]] for a value llm4s has no strategy for.
   */
  def pipelineSettingsFor(overrides: RAGService.SettingsOverride): Either[InvalidRequestError, PipelineSettings] =
    pipelines.settingsFor(overrides)

  /** The pipeline for the current runtime settings, built if need be (for checks and warm-up). */
  def rag: IO[RAG] = pipelines.rag

  def getDocumentRegistry: DocumentRegistry = documentRegistry

  // ============================================================
  // Permission-aware dispatch
  // ============================================================

  /** The caller's llm4s authorization. */
  def authorizationFor(principal: Principal): IO[UserAuthorization] = PermissionContext.authorization(principal, principals)

  /** Answer `question` as `principal`, from what they may read in `collectionPattern` and `filter` admits. */
  def answer(
    principal: Principal,
    question: String,
    collectionPattern: String,
    topK: Option[Int],
    overrides: RAGService.SettingsOverride = RAGService.SettingsOverride.Empty,
    filter: Option[MetadataFilter] = None
  ): IO[QueryResponse] =
    counted(QueryKind.Query, authorizationFor(principal).flatMap(queryWithPermissionsAndAnswer(question, _, collectionPattern, topK, overrides, filter)))(
      answered(QueryKind.Query, _)
    )

  /** [[answer]], streamed as it is generated. */
  def answerStream(
    principal: Principal,
    question: String,
    collectionPattern: String,
    topK: Option[Int],
    overrides: RAGService.SettingsOverride = RAGService.SettingsOverride.Empty,
    filter: Option[MetadataFilter] = None
  ): Stream[IO, AnswerEvent] =
    countedStream(QueryKind.Query, Stream.eval(authorizationFor(principal)).flatMap { auth =>
      streamAnswer(question, auth, collectionPattern, Nil, topK, overrides, filter)
    })

  /** Search as `principal`, what they may read in `collectionPattern` and `filter` admits. */
  def searchAs(
    principal: Principal,
    query: String,
    collectionPattern: String,
    topK: Option[Int],
    filter: Option[MetadataFilter] = None
  ): IO[SearchResponse] =
    counted(QueryKind.Search, authorizationFor(principal).flatMap(searchWithPermissions(query, _, collectionPattern, topK, filter)))(found =>
      ended(QueryKind.Search, if (found.results.isEmpty) Outcome.NoResults else Outcome.Ok, found.keywordOnly)
    )

  /** A chat reply as `principal`, from what they may read in `collectionPattern`. */
  def chatAs(principal: Principal, question: String, history: Seq[ChatTurn], collectionPattern: String): IO[QueryResponse] =
    counted(QueryKind.Chat, authorizationFor(principal).flatMap(chatAnswer(question, history, _, collectionPattern, topK = None)))(
      answered(QueryKind.Chat, _)
    )

  /** [[chatAs]], streamed as it is generated. */
  def chatStreamAs(principal: Principal, question: String, history: Seq[ChatTurn], collectionPattern: String): Stream[IO, AnswerEvent] =
    countedStream(QueryKind.Chat, Stream.eval(authorizationFor(principal)).flatMap { auth =>
      streamAnswer(question, auth, collectionPattern, history, topK = None, RAGService.SettingsOverride.Empty)
    })

  private def ended(kind: QueryKind, outcome: Outcome, keywordOnly: Boolean = false): IO[Unit] =
    metrics.traverse_(_.queryEnded(kind, outcome, keywordOnly))

  private def answered(kind: QueryKind, answer: QueryResponse): IO[Unit] =
    ended(kind, if (answer.contexts.isEmpty) Outcome.NoResults else Outcome.Ok, answer.keywordOnly)

  /** A rejected request (invalid input) is not a query, and is not in the query log either. */
  private def failed(kind: QueryKind, error: Throwable): IO[Unit] = error match {
    case _: InvalidRequestError => IO.unit
    case _ => ended(kind, Outcome.Error)
  }

  /** `query`, counted in the metrics when it ends: by `succeeded`, or as failed or cancelled. */
  private def counted[A](kind: QueryKind, query: IO[A])(succeeded: A => IO[Unit]): IO[A] =
    query.guaranteeCase {
      case cats.effect.Outcome.Succeeded(result) => result.flatMap(succeeded)
      case cats.effect.Outcome.Errored(e) => failed(kind, e)
      case cats.effect.Outcome.Canceled() => ended(kind, Outcome.Cancelled)
    }

  /** [[counted]] for a stream. One that stops before its answer is complete, without failing, lost its client. */
  private def countedStream(kind: QueryKind, events: Stream[IO, AnswerEvent]): Stream[IO, AnswerEvent] =
    Stream.bracket(IO.ref(ended(kind, Outcome.Cancelled)))(_.get.flatten).flatMap { count =>
      events.evalTap {
        case AnswerEvent.Completed(answer) => count.set(answered(kind, answer))
        case _ => IO.unit
      }.handleErrorWith(e => Stream.exec(count.set(failed(kind, e))) ++ Stream.raiseError[IO](e))
    }

  /** Ingest a new document into `collection` (or the default one) with the `readableBy` access list. */
  def createDocument(
    documentId: String,
    content: String,
    metadata: Map[String, String],
    collection: Option[String],
    readableBy: Option[Seq[String]],
    indexLater: Boolean = false
  ): IO[DocumentUploadResponse] =
    RAGService.resolvePrincipals(readableBy.getOrElse(Nil), principals).flatMap { readers =>
      ingestWithPermissions(collection.getOrElse(RAGService.DefaultCollection), documentId, content, metadata, readers, indexLater)
    }

  /**
   * Upsert a document into `collection` (or the default one) with the `readableBy` access list.
   * `sourceId` is the sync source recorded as the document's owner (see `POST /sync`).
   */
  def upsertAs(
    documentId: String,
    content: String,
    metadata: Map[String, String],
    collection: Option[String],
    readableBy: Option[Seq[String]],
    providedHash: Option[String],
    sourceId: Option[String] = None,
    check: DocumentCheck = DocumentCheck.none,
    indexLater: Boolean = false
  ): IO[DocumentUpsertResponse] =
    RAGService.resolvePrincipals(readableBy.getOrElse(Nil), principals).flatMap { readers =>
      upsertWithPermissions(collection.getOrElse(RAGService.DefaultCollection), documentId, content, metadata, readers, providedHash, sourceId, check, indexLater)
    }

  // ============================================================
  // Documents (DocumentIngestion)
  // ============================================================

  def effectiveChunking(collection: Option[String], filename: Option[String]): IO[EffectiveCollectionConfig] =
    documents.effectiveChunking(collection, filename)

  def extractText(content: Array[Byte], filename: String): IO[(String, Map[String, String])] =
    documents.extractText(content, filename)

  def deleteDocument(documentId: String, check: DocumentCheck = DocumentCheck.none): IO[Unit] =
    documents.deleteDocument(documentId, check)

  def clearAll: IO[Unit] = documents.clearAll

  /** Index what waits, forever (see [[DocumentIngestion.indexWaiting]]). */
  def indexWaiting(
    poll: FiniteDuration = 5.seconds, pause: FiniteDuration = 10.seconds, extendEvery: FiniteDuration = DocumentRegistry.ClaimedFor / 5
  ): IO[Nothing] =
    documents.indexWaiting(poll, pause, extendEvery, on => rebuild.fold(IO.pure(false))(_.finish(on)))

  /**
   * Notice, forever, that another index became the active one, and log if it does not match the configuration. [[indexWaiting]] does
   * this too. Without either, an idle server would go on with the table of an index that was removed meanwhile.
   */
  def followActiveIndex(poll: FiniteDuration = 5.seconds): IO[Nothing] =
    ((pipelines.active *> pipelines.index.traverse_(_.report)).voidError *> IO.sleep(poll)).foreverM

  def upsertSourceDocument(
    sourceId: String,
    documentId: String,
    content: String,
    metadata: Map[String, String],
    outdated: Map[String, String] => Boolean = _ => false,
    check: DocumentCheck = DocumentCheck.none
  ): IO[DocumentUpsertResponse] =
    documents.upsertSourceDocument(sourceId, documentId, content, metadata, outdated, check)

  def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = documents.listSourceDocumentIds(sourceId)

  /** The documents a sync would prune (see `DocumentRegistry.findOrphans`). */
  def findOrphanedDocuments(keepIds: Set[String], collections: CollectionScope, source: Option[String]): IO[Seq[DocumentEntry]] =
    documentRegistry.findOrphans(keepIds, collections, source)

  /**
   * Delete the documents [[findOrphanedDocuments]] found. One that fails to delete, or changed
   * since then, is skipped.
   *
   * @return how many were deleted
   */
  def pruneDocuments(orphans: Seq[DocumentEntry]): IO[Int] =
    orphans.toList.traverse { picked =>
      deleteDocument(picked.documentId, DocumentCheck.unchanged(picked)).attempt.map(_.isRight)
    }.map(_.count(identity))

  def ingestWithPermissions(
    collectionPath: String,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty,
    indexLater: Boolean = false
  ): IO[DocumentUploadResponse] =
    documents.ingestWithPermissions(collectionPath, documentId, content, metadata, readableBy, indexLater)

  def upsertWithPermissions(
    collectionPath: String,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty,
    providedHash: Option[String] = None,
    sourceId: Option[String] = None,
    check: DocumentCheck = DocumentCheck.none,
    indexLater: Boolean = false
  ): IO[DocumentUpsertResponse] =
    documents.upsertWithPermissions(collectionPath, documentId, content, metadata, readableBy, providedHash, sourceId, check, indexLater = indexLater)

  def ensureDefaultCollection: IO[Long] = documents.ensureDefaultCollection

  // ============================================================
  // Registry reads (sync API)
  // ============================================================

  def markSyncComplete(): IO[Unit] = documentRegistry.markSyncComplete()

  /** A page of registry entries for the sync API (see `DocumentRegistry.listEntriesPage`). */
  def listDocumentEntriesPage(
    since: Option[java.time.Instant],
    collections: CollectionScope,
    offset: Int,
    limit: Int,
    source: Option[String] = None
  ): IO[DocumentEntryPage] =
    documentRegistry.listEntriesPage(since, collections, offset, limit, source)

  /** A page of the documents a caller may read (see `DocumentRegistry.listReadablePage`). */
  def listReadablePage(
    collections: CollectionScope,
    auth: UserAuthorization,
    collection: Option[String],
    search: Option[String],
    offset: Int,
    limit: Int
  ): IO[DocumentEntryPage] =
    documentRegistry.listReadablePage(collections, auth, collection, search, offset, limit)

  def getDocumentEntries(documentIds: Seq[String]): IO[Seq[DocumentEntry]] = documentRegistry.getMultiple(documentIds)

  def listCollections: IO[Seq[String]] = documentRegistry.listCollections()

  // ============================================================
  // Queries (QueryService)
  // ============================================================

  def searchWithPermissions(
    query: String,
    auth: UserAuthorization,
    collectionPattern: String,
    topK: Option[Int],
    filter: Option[MetadataFilter] = None
  ): IO[SearchResponse] =
    queries.searchWithPermissions(query, auth, collectionPattern, topK, filter)

  def queryWithPermissionsAndAnswer(
    question: String,
    auth: UserAuthorization,
    collectionPattern: String,
    topK: Option[Int],
    overrides: RAGService.SettingsOverride = RAGService.SettingsOverride.Empty,
    filter: Option[MetadataFilter] = None
  ): IO[QueryResponse] =
    queries.answer(question, auth, collectionPattern, Nil, topK, overrides, filter)

  /**
   * A chat reply: an answer with the session's earlier messages as conversation history, at the
   * runtime settings.
   */
  def chatAnswer(
    question: String,
    history: Seq[ChatTurn],
    auth: UserAuthorization,
    collectionPattern: String,
    topK: Option[Int]
  ): IO[QueryResponse] =
    queries.answer(question, auth, collectionPattern, history, topK, RAGService.SettingsOverride.Empty)

  /**
   * An answer streamed as it is generated (see [[QueryService.answerStream]]): what [[answerStream]]
   * and [[chatStreamAs]] go through.
   */
  def streamAnswer(
    question: String,
    auth: UserAuthorization,
    collectionPattern: String,
    history: Seq[ChatTurn],
    topK: Option[Int],
    overrides: RAGService.SettingsOverride,
    filter: Option[MetadataFilter] = None
  ): Stream[IO, AnswerEvent] =
    queries.answerStream(question, auth, collectionPattern, history, topK, overrides, filter)

  // ============================================================
  // Statistics and visibility (StatsService)
  // ============================================================

  def getStats: IO[StatsResponse] = stats.getStats

  def getCollectionStats: IO[Seq[org.llm4s.ragbox.model.CollectionStats]] = stats.getCollectionStats

  def getSyncStatus: IO[SyncStatusResponse] = getStats.flatMap(stats.syncStatus)

  /** Statistics of the documents `auth` may read in the collections `visible` admits. */
  def getStatsFor(visible: String => Boolean, auth: UserAuthorization): IO[StatsResponse] = stats.getStatsFor(visible, auth)

  /** [[getSyncStatus]] with the counts of [[getStatsFor]]. */
  def getSyncStatusFor(visible: String => Boolean, auth: UserAuthorization): IO[SyncStatusResponse] =
    getStatsFor(visible, auth).flatMap(stats.syncStatus)

  def getDetailedStats: IO[DetailedStatsResponse] = getStats.flatMap(stats.detailedStats)

  def getCollectionDetails: IO[CollectionsResponse] = stats.collectionDetails

  def listChunks(page: Int, pageSize: Int): IO[ChunkListResponse] = stats.listChunks(page, pageSize)

  def getDocumentChunks(documentId: String): IO[Option[DocumentChunksResponse]] = stats.getDocumentChunks(documentId)

  def getChunk(documentId: String, index: Int): IO[Option[ChunkInfo]] = stats.getChunk(documentId, index)

  // ============================================================
  // Health and configuration (SystemInfoService)
  // ============================================================

  def getConfigInfo: IO[ConfigResponse] = system.configInfo

  /** What administrators do with the indexes. */
  def indexes: IO[IndexRebuild] = IO.fromOption(rebuild)(NotFoundError("There is no record of the index"))

  def indexStatuses: IO[Seq[IndexStatus]] = rebuild.fold(IO.pure(Seq.empty[IndexStatus]))(_.list)

  /** Before an empty collection is deleted: indexes that are not searched may still have vectors in it. */
  def clearLeftovers(path: CollectionPath): IO[Unit] = index.traverse_(_.records.deleteLeftovers(path.value))

  /** The active index, and whether its settings are the configured ones; none without its record. */
  def indexInfo: IO[Option[IndexInfo]] = index.traverse(_.info)

  def getDetailedConfig: IO[DetailedConfigResponse] = system.detailedConfig

  def getProviders: IO[ProvidersResponse] = system.providers

  def healthCheck: IO[HealthResponse] = system.healthCheck

  def readinessCheck: IO[ReadinessResponse] = system.readinessCheck

  /**
   * Close the pipelines (each once the requests using it finish) and then the document lock. The
   * registry and the chunk store hold nothing: the connection pool is the caller's.
   */
  def close(): IO[Unit] = pipelines.close.guarantee(documentLock.close())
}

object RAGService {

  /**
   * The collection documents go to when they name none. It is llm4s
   * `PgSchemaManager`'s default collection: public and a leaf.
   */
  val DefaultCollection: String = "default"

  /** Minimum time between attempts to build the RAG instance after a failure. */
  val RetryCooldownMillis: Long = 5000L

  /** The fusion strategies a query can be given. */
  val FusionStrategies: Seq[String] = Seq("rrf", "weighted", "vector_only", "keyword_only")

  /**
   * Settings a query runs with instead of the runtime settings' (an experiment group's or a
   * request's overrides). topK is not here: it is passed with each call.
   *
   * @param reranking           `none`, `cohere` or `llm`
   * @param similarityThreshold minimum vector similarity (0-1) of a retrieved chunk for it to be
   *                            passed to the LLM and returned (see [[QueryService.minScore]]).
   *                            Applied per query; it does not select a different pipeline.
   * @param llmTemperature      the temperature the answer is generated at (0 to 2), passed with
   *                            the call as its completion options; it selects no pipeline either
   */
  final case class SettingsOverride(
    fusionStrategy: Option[String] = None,
    rrfK: Option[Int] = None,
    systemPrompt: Option[String] = None,
    reranking: Option[String] = None,
    similarityThreshold: Option[Double] = None,
    llmTemperature: Option[Double] = None
  )

  object SettingsOverride {
    val Empty: SettingsOverride = SettingsOverride()
  }

  /**
   * How many pipelines are kept at once: the current settings' and, while an experiment runs,
   * its variants'. The least recently used one beyond this is closed.
   */
  val MaxPipelines: Int = 4

  /**
   * The name a document's file-type chunking override is looked up by: its file name, else the
   * path or source llm4s's loaders record, else its id.
   */
  def sourceName(documentId: String, metadata: Map[String, String]): Option[String] =
    metadata.get("filename").orElse(metadata.get("path")).orElse(metadata.get("source")).orElse(Some(documentId))

  /**
   * The llm4s chunking config for an effective collection config. Sizes that validation rejects
   * when a config is saved can still arise later - a collection that sets only `maxSize`, after
   * the runtime chunk size grew past it - so they are brought within llm4s's bounds here rather
   * than failing the ingest.
   */
  def chunkingConfig(effective: EffectiveCollectionConfig): ChunkingConfig = {
    val target = math.max(1, effective.targetSize)
    ChunkingConfig(
      targetSize = target,
      maxSize = math.max(effective.maxSize, target),
      overlap = math.max(0, math.min(effective.overlap, target - 1))
    )
  }

  /** How long a provider's live model list is cached by [[RAGService.getProviders]]. */
  val ModelListTtlMillis: Long = 10 * 60 * 1000L

  /**
   * Resolve external principal ids (`user:alice@example.com`, `group:managers`) to llm4s
   * principal ids, creating them as needed. A malformed id is an [[InvalidRequestError]].
   */
  def resolvePrincipals(externalIds: Seq[String], principals: PrincipalStore): IO[Set[PrincipalId]] =
    externalIds.toList.traverse { extId =>
      ExternalPrincipal.parse(extId) match {
        case Left(e) => IO.raiseError(InvalidRequestError(s"Invalid principal '$extId': ${e.message}"))
        case Right(ext) => RagPipelines.blockingResult(principals.getOrCreate(ext))
      }
    }.map(_.toSet)

  /**
   * Create a new RAGService with PostgreSQL-backed document registry and chunk store over the
   * shared connection pool.
   *
   * @param config Application configuration
   * @param dataSource The shared connection pool. The schema of the active index is initialized
   * @param runtimeSettings the runtime-modifiable settings (see the class description)
   * @param collectionConfigs per-collection chunking configs
   * @param documentLock one writer per document; by default PostgreSQL advisory locks over
   *                     connections of their own to `config.database`
   * @param metrics where queries, the answer LLM's calls and the document lock's connections are reported
   */
  def create(
    config: AppConfig,
    dataSource: DataSource,
    providerRegistry: ProviderRegistry = ProviderRegistry.default,
    runtimeSettings: Option[RuntimeSettings] = None,
    collectionConfigs: Option[CollectionConfigRegistry] = None,
    documentLock: Option[DocumentLock] = None,
    metrics: Option[AppMetrics] = None
  ): IO[RAGService] =
    for {
      registry <- PgDocumentRegistry(dataSource)
      chunks <- PgChunkStore(dataSource)
      lock <- documentLock.fold(DocumentLock.forDatabase(config.database, metrics.map(_.poolTracker)))(IO.pure)
      open = (id: Int, vectors: String) =>
        VectorIndex.forSearches(dataSource, id, vectors, registry, count => metrics.foreach(_.searchChunksDropped(count)))
          .fold(e => throw new IllegalStateException(e.message), identity)
      service = new RAGService(config, registry, chunks, open, providerRegistry, Some(dataSource), runtimeSettings, collectionConfigs, lock, metrics,
        Some(new PgIndexRegistry(dataSource, config.database.tableName)))
      // A new version of llm4s may have changed it
      _ <- service.pipelines.indexes.flatMap(_.filterNot(_.isActive).traverse_(on => RagPipelines.blockingResult(service.pipelines.searchIndex(on).initializeSchema())))
      // Ingests that name no collection need the default one, and vectors left without a
      // collection by earlier versions are unsearchable until moved into one.
      migrated <- service.ensureDefaultCollection
      _ <- IO.whenA(migrated > 0)(
        IO(logger.info(s"Moved $migrated vectors indexed without permissions to the collection their document names, or '$DefaultCollection'"))
      )
      _ <- service.documents.settleEarlierWrites()
      _ <- service.documents.registerUnregistered
      restored <- service.documents.restoreReaders
      _ <- IO.whenA(restored > 0)(IO(logger.info(s"Restored the readers of, or repaired after an interrupted ingest by an earlier version, $restored documents in the document registry")))
      length <- service.index.flatTraverse(_.open(lock))
      _ <- warmUp(service)
      _ <- VectorIndex.ensure(dataSource, config.database.tableName, length)
    } yield service

  /**
   * `config` with the vector table of the active index. The first index's can only be named before the first start: with another
   * one, the documents would count as indexed, and not be found.
   */
  def withIndexTable(config: AppConfig, dataSource: DataSource): IO[AppConfig] = {
    val configured = config.database.tableName
    for {
      table <- PgIndexRegistry.vectorTable(dataSource, configured)
      first <- new PgIndexRegistry(dataSource, configured).get(PgIndexRegistry.First)
      _ <- first.map(_.vectors).filter(_ != configured).traverse_(used =>
        IO(logger.warn(s"PG_TABLE_NAME is '$configured', but the index is in '$used'. That is used, and PG_TABLE_NAME has no effect")))
    } yield config.copy(database = config.database.copy(tableName = table))
  }

  /**
   * Build the RAG instance eagerly, so a misconfiguration shows at startup. A failure is logged
   * rather than raised: the instance is retried on use (see [[RAGService.rag]]) and reported by
   * the readiness check meanwhile.
   */
  private def warmUp(service: RAGService): IO[Unit] =
    service.rag.attempt.flatMap {
      case Right(_) => IO.unit
      case Left(e) =>
        IO(logger.warn(s"RAG pipeline not available yet (will retry on use): ${e.getMessage}"))
    }

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[RAGService])
}
