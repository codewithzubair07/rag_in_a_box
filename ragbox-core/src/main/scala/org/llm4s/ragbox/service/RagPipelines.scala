package org.llm4s.ragbox.service

import cats.effect.IO
import cats.syntax.all._
import org.llm4s.chunking.{ChunkerFactory, DocumentChunker}
import org.llm4s.error.{ConfigurationError, EmbeddingError, LLMError}
import org.llm4s.llmconnect.{EmbeddingClient, LLMClient}
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.EmbeddingRequest
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.metrics.MetricsCollector
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.RAG
import org.llm4s.rag.RAG.RAGConfigOps
import org.llm4s.rag.embed.EmbeddingBatching
import org.llm4s.rag.permissions.SearchIndex
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.ragbox.config.{AppConfig, EmbeddingConfig, RuntimeSettings}
import org.llm4s.ragbox.model.RuntimeConfig
import org.llm4s.ragbox.registry.{IndexRecord, PgIndexRegistry}
import org.llm4s.ragbox.service.ActiveIndex.EmbeddingUnavailable
import org.llm4s.ragbox.service.Llm4sPipeline.PipelineSettings

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration._

/**
 * The llm4s components every other service works through: the runtime settings, the answer LLM,
 * the embedder, the chunkers and the pool of RAG pipelines.
 *
 * '''Runtime settings.''' Every query, chat message and ingest reads the current
 * [[RuntimeSettings]] (topK, fusion, system prompt, temperature, chunking), so a change made
 * through the runtime config API applies to the next request without a restart. The settings an
 * llm4s [[RAG]] bakes in when it is built ([[PipelineSettings]]: fusion, system prompt,
 * reranking, query transform) select a pipeline from a [[PipelinePool]], keyed by those settings:
 * a change builds a new pipeline on the next query, and the previous one is retired - closed
 * once the requests still using it finish.
 *
 * A pipeline is built on first use and kept only once it has been built: a failure (database or
 * embedding provider unreachable at startup, say) is not cached, so a later call retries - at
 * most once per [[RAGService.RetryCooldownMillis]] - instead of the service staying broken until
 * restart.
 *
 * '''The indexes.''' A search uses the index that is active when it begins ([[active]]), to its end: a pipeline is built for one
 * index and its embedding model, which is not always the configured one ([[ActiveIndex]]).
 *
 * All llm4s calls are synchronous (embedding and LLM HTTP calls, JDBC), so they run on the
 * blocking pool through [[RagPipelines.blockingResult]], never on the compute pool.
 *
 * @param openIndex llm4s's view of an index, by its id and vector table
 * @param dataSource the application's shared connection pool, which the pipelines use too
 */
final class RagPipelines(
  config: AppConfig,
  val providerRegistry: ProviderRegistry,
  openIndex: (Int, String) => SearchIndex,
  runtimeSettings: Option[RuntimeSettings],
  llmMetrics: MetricsCollector,
  dataSource: Option[DataSource],
  val index: Option[ActiveIndex] = None
) {
  import RagPipelines.{blockingResult, Llm4sFailure, PipelineKey}

  // Model metadata bundled with llm4s: resolves context windows for LLM configs, prices tokens,
  // and is required (as a given) when building LLM clients and the RAG pipeline.
  lazy val modelRegistry: Result[ModelRegistryService] = ModelRegistryService.default()

  /**
   * Attributes llm4s trace events (embedding and completion usage, durations, cost) to the
   * request that caused them; see [[QueryMetricsTracing]].
   */
  val metricsTracing = new QueryMetricsTracing

  /**
   * The answer LLM, resolved through the provider registry (see [[Llm4sPipeline.llmClient]]). When
   * it cannot be built the reason is logged and the service runs without answer generation: search
   * still works, answers fail with [[LlmUnavailableError]]. It is untraced, as an llm4s `RAG` built
   * `withTracing` traces its own model calls.
   */
  private lazy val llmClient: Option[LLMClient] =
    modelRegistry.flatMap { registry =>
      given ModelRegistryService = registry
      Llm4sPipeline.llmClient(config, providerRegistry, llmMetrics)
    } match {
      case Right((client, _)) =>
        RagPipelines.logger.info(s"LLM '${config.llm.model}' resolved through the llm4s provider registry")
        Some(client)
      case Left(error) =>
        RagPipelines.logger.warn(s"LLM '${config.llm.model}' is not available, answer generation is disabled: ${error.formatted}")
        None
    }

  /** Fails with [[LlmUnavailableError]] when there is no answer LLM. */
  def requireLlm: IO[Unit] = IO.raiseWhen(llmClient.isEmpty)(LlmUnavailableError())

  /** The runtime settings requests read. */
  val settings: RuntimeSettings = runtimeSettings.getOrElse(RuntimeSettings.fixed(config))

  /** The runtime settings in effect now. */
  def current: RuntimeConfig = settings.current

  private val withoutRecords = IndexRecord(
    PgIndexRegistry.First, IndexRecord.Active, config.database.tableName, None, None, Instant.EPOCH, Instant.EPOCH, paused = false
  )

  // As it was read last
  @volatile private var lastActive: IndexRecord = withoutRecords

  /** All indexes, as they are now. */
  def indexes: IO[List[IndexRecord]] =
    index.fold(IO.pure(List(withoutRecords)))(_.records.all).flatTap(all => IO { all.find(_.isActive).foreach(lastActive = _) })

  /** The index that is searched now. */
  def active: IO[IndexRecord] = index.fold(IO.pure(withoutRecords))(_.records.active).flatTap(now => IO { lastActive = now })

  private val searchIndexes = TrieMap.empty[Int, SearchIndex]

  /** llm4s's view of `on`: its table, with the collections and principals that all indexes share. */
  def searchIndex(on: IndexRecord): SearchIndex = searchIndex(on.id, on.vectors)

  def searchIndex(id: Int, vectors: String): SearchIndex = searchIndexes.getOrElseUpdate(id, openIndex(id, vectors))

  /** The vector table of the active index, as it was read last. */
  def vectorTable: String = lastActive.vectors

  /** [[searchIndex]] of the active index, as it was read last. For what does not depend on it, or can be a few seconds old. */
  def searchIndex: SearchIndex = searchIndex(lastActive)

  /** What to embed with: the index's model, or why there is none. */
  private def embedding(on: IndexRecord): Either[String, EmbeddingConfig] = index.fold(Right(config.embedding))(_.embedding(on))

  private def requireEmbedding(on: IndexRecord): IO[EmbeddingConfig] =
    IO(embedding(on)).flatMap(_.fold(reason => IO.raiseError(new EmbeddingUnavailable(reason)), IO.pure))

  /** Build the llm4s pipeline for `key` (blocking: it connects to the stores). Without a model it searches by keywords only. */
  private def buildRag(key: PipelineKey): IO[RAG] =
    IO.blocking {
      val (embedding, providers) = key.embedding.fold(Llm4sPipeline.withoutEmbeddings, (_, providerRegistry))
      val effective = key.settings.applyTo(config).copy(embedding = embedding)
      scala.util.Try(
        for {
          registry <- modelRegistry
          pool <- dataSource.toRight(ConfigurationError("The pipeline needs the application's connection pool"))
          (vectorStore, keywordIndex) <- Llm4sPipeline.stores(pool, key.vectors)
          ragConfig <- Llm4sPipeline.ragConfig(effective, searchIndex(key.index, key.vectors), vectorStore, keywordIndex, llmClient, metricsTracing)
          rag <- {
            given ModelRegistryService = registry
            given ProviderRegistry = providers
            ragConfig.build(
              Llm4sPipeline.embeddingProviderConfig(effective, providers),
              () => Llm4sPipeline.rerankerConfig(effective)
            )
          }
        } yield rag
      ).toEither.left.map(e => Option(e.getMessage).getOrElse(e.toString)).flatMap(_.left.map(_.message))
    }.flatMap(result => IO.fromEither(result.left.map(new RuntimeException(_))))

  /** Pipelines by the settings they were built with (see the class description). */
  private val pipelines: PipelinePool[PipelineKey, RAG] = PipelinePool.unsafeCreate(
    build = buildRag,
    dispose = r => IO.blocking(r.close()),
    maxEntries = RAGService.MaxPipelines,
    retryCooldown = RAGService.RetryCooldownMillis.millis,
    closedMessage = "RAG service is closed"
  )

  /** The pipeline settings the current runtime settings select. */
  def currentPipelineSettings: PipelineSettings = {
    val now = settings.current
    PipelineSettings.from(config)
      .copy(fusionStrategy = now.fusionStrategy, rrfK = now.rrfK, systemPrompt = now.systemPrompt)
  }

  private def key(on: IndexRecord, settings: PipelineSettings): PipelineKey = PipelineKey(on.id, on.vectors, settings, embedding(on))

  private def currentKey: IO[PipelineKey] = active.map(key(_, currentPipelineSettings))

  // The pipeline that was selected last, so that it is retired when another one is
  private val lastCurrentKey = new AtomicReference[Option[PipelineKey]](None)

  /**
   * Run `f` with the pipeline the current runtime settings select; it stays open until `f`
   * completes. When the runtime settings have changed since the last call, the pipeline of the
   * previous settings is retired: it takes no new requests and is closed when the ones still
   * using it finish.
   */
  def withCurrent[B](f: RAG => IO[B]): IO[B] = active.flatMap(withIndex(_)(f))

  /** [[withCurrent]] for `on`, which was the active index when it was read. */
  def withIndex[B](on: IndexRecord)(f: RAG => IO[B]): IO[B] = IO(key(on, currentPipelineSettings)).flatMap { selected =>
    IO(lastCurrentKey.getAndSet(Some(selected)))
      .flatMap(_.filter(_ != selected).traverse_(pipelines.retire)) *>
      pipelines.use(selected)(f)
  }

  /**
   * The pipeline settings `overrides` select over the current runtime settings.
   *
   * @return the settings, or an [[InvalidRequestError]] for a value llm4s has no strategy for
   */
  def settingsFor(overrides: RAGService.SettingsOverride): Either[InvalidRequestError, PipelineSettings] = {
    val base = currentPipelineSettings
    for {
      fusion <- overrides.fusionStrategy.fold(Right(base.fusionStrategy)) { f =>
        Either.cond(RAGService.FusionStrategies.contains(f), f, InvalidRequestError(
          s"Unknown fusion strategy '$f'. Use one of: ${RAGService.FusionStrategies.mkString(", ")}"
        ))
      }
      reranking <- overrides.reranking.fold(Right(base.reranking)) { r =>
        val rerankSettings = base.reranking.copy(strategy = r)
        rerankSettings.normalizedStrategy.map(_ => rerankSettings).left.map(InvalidRequestError(_))
      }
    } yield base
      .copy(
        fusionStrategy = fusion,
        rrfK = overrides.rrfK.getOrElse(base.rrfK),
        systemPrompt = overrides.systemPrompt.getOrElse(base.systemPrompt),
        reranking = reranking
      )
  }

  /** Run `f` with the pipeline `overrides` select (the current one when they change nothing). */
  def withOverrides[B](overrides: RAGService.SettingsOverride)(f: RAG => IO[B]): IO[B] =
    IO.fromEither(settingsFor(overrides)).flatMap { selected =>
      if (selected == currentPipelineSettings) withCurrent(f) else active.flatMap(on => pipelines.use(key(on, selected))(f))
    }

  /**
   * The pipeline for the current runtime settings, building it if it has not been built yet.
   * For checks (readiness, warm-up): the instance is no longer leased once this returns.
   */
  def rag: IO[RAG] = withCurrent(IO.pure)

  /** Whether the pipeline for the current settings has been built (without trying to build it). */
  def ready: IO[Boolean] = currentKey.flatMap(pipelines.isBuilt).handleError(_ => false)

  // Chunkers by strategy, once built, and by embedding model, which the semantic one needs
  private val chunkers = TrieMap.empty[(ChunkerFactory.Strategy, EmbeddingConfig), DocumentChunker]

  def chunkerFor(on: IndexRecord, strategyName: String): IO[DocumentChunker] =
    IO.fromEither(Llm4sPipeline.chunkerStrategy(strategyName).left.map(e => new RuntimeException(e.message))).flatMap { strategy =>
      (if (strategy == ChunkerFactory.Strategy.Semantic) requireEmbedding(on) else IO.pure(config.embedding)).flatMap { model =>
        chunkers.get((strategy, model)) match {
          case Some(chunker) => IO.pure(chunker)
          case None =>
            blockingResult(modelRegistry.flatMap { registry =>
              given ModelRegistryService = registry
              Llm4sPipeline.chunker(strategy, config.copy(embedding = model), providerRegistry)
            }).map(chunker => chunkers.putIfAbsent((strategy, model), chunker).getOrElse(chunker))
        }
      }
    }

  // The embedders, once built
  private val embedders = TrieMap.empty[EmbeddingConfig, (EmbeddingClient, EmbeddingModelConfig)]

  /**
   * Embed a document's chunks as a pipeline does (same provider, model and batching), for
   * `SearchIndex.moveDocument`, which takes chunks already embedded. Fails if the vectors are not those of `on`'s model.
   */
  def embed(on: IndexRecord, texts: Seq[String]): IO[Seq[Array[Float]]] =
    for {
      model <- requireEmbedding(on)
      vectors <- embedWith(model, texts)
      _ <- vectors.find(v => model.dimensions.exists(_ != v.length)).traverse_(v => IO.raiseError(new EmbeddingUnavailable(
        s"${model.provider}/${model.model} returned vectors of ${v.length} dimensions, but those of the index have ${model.dimensions.mkString}. " +
          "If EMBEDDING_DIMENSIONS is set, check it"
      )))
    } yield vectors

  /**
   * Fails if vectors that were embedded for `on` are no longer those of the index's model. That changes only while the index is empty and no
   * document is locked, so this holds until the document's lock is released.
   */
  def requireSameModel(on: IndexRecord): IO[Unit] =
    index.fold(IO.pure(Option(on)))(_.records.get(on.id)).flatMap(now => IO.raiseUnless(now.exists(embedding(_) == embedding(on)))(
      new EmbeddingUnavailable("the index got another embedding model meanwhile, or was removed")
    ))

  private def embedWith(embedding: EmbeddingConfig, texts: Seq[String]): IO[Seq[Array[Float]]] =
    IO(embedders.get(embedding)).flatMap {
      case Some(built) => IO.pure(built)
      case None =>
        blockingResult(modelRegistry.flatMap { registry =>
          given ModelRegistryService = registry
          Llm4sPipeline.embedder(config.copy(embedding = embedding), providerRegistry)
        }).flatTap(built => IO(embedders.update(embedding, built)))
    }.flatMap { case (client, model) =>
      // Interruptible: a long document takes many calls, and a server that shuts down must not wait for them
      IO.interruptible(EmbeddingBatching.default.embedAll(texts) { batch =>
        client.embed(EmbeddingRequest(batch, model)).flatMap { response =>
          Either.cond(
            response.embeddings.size == batch.size,
            response.embeddings.map(_.map(_.toFloat).toArray),
            EmbeddingError(
              None,
              s"Embedding provider returned ${response.embeddings.size} embeddings for ${batch.size} texts",
              client.providerId.getOrElse(ProviderId(embedding.providerId))
            )
          )
        }
      }((error, _, _) => error)).flatMap(result => IO.fromEither(result.left.map(new Llm4sFailure(_))))
    }

  /** Close the pipelines, each once the requests using it finish. */
  def close: IO[Unit] = pipelines.close
}

object RagPipelines {

  /** What a pipeline is built for: its index and settings, and the embedding model or why there is none. */
  private final case class PipelineKey(index: Int, vectors: String, settings: PipelineSettings, embedding: Either[String, EmbeddingConfig])

  /** An error that llm4s returned. */
  final class Llm4sFailure(val error: LLMError) extends RuntimeException(error.message)

  /** Run a synchronous llm4s call on the blocking pool and lift its `Result`. */
  def blockingResult[A](call: => Result[A]): IO[A] =
    IO.blocking(call).flatMap(result => IO.fromEither(result.left.map(new Llm4sFailure(_))))

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[RAGService])
}
