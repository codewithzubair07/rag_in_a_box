package org.llm4s.ragbox.service

import org.llm4s.chunking.{ChunkerFactory, DocumentChunker}
import org.llm4s.config.NamedProviderConfig
import org.llm4s.error.{ConfigurationError, EmbeddingError}
import org.llm4s.llmconnect.{EmbeddingClient, LLMClient, LlmClientOptions}
import org.llm4s.llmconnect.config.{EmbeddingModelConfig, EmbeddingProviderConfig, ProviderConfig}
import org.llm4s.llmconnect.model.{AssistantMessage, Message, UserMessage}
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.llmconnect.spi.{EmbeddingBuildContext, EmbeddingConfigContext, EmbeddingConfigSpec, EmbeddingProviderDescriptor, EmbeddingProviderSection, ProviderBuildContext, ProviderConfigContext, ProviderRegistry}
import org.llm4s.metrics.MetricsCollector
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.RAGConfig
import org.llm4s.rag.permissions.SearchIndex
import org.llm4s.rag.transform.LLMQueryRewriter
import org.llm4s.reliability.{ReliabilityConfig, ReliableClient}
import org.llm4s.reranker.{CohereReranker, RerankProviderConfig}
import org.llm4s.trace.Tracing
import org.llm4s.types.ProviderModelTypes.{ApiKey, BaseUrl, ModelName, ProviderId}
import org.llm4s.types.Result
import org.llm4s.vectorstore.{KeywordIndex, PgKeywordIndex, PgVectorStore, VectorStore}
import org.llm4s.ragbox.config.{ApiKeysConfig, AppConfig, EmbeddingConfig, LLMConfig, QueryTransformSettings, RerankingSettings}

import javax.sql.DataSource

/**
 * How ragbox assembles its llm4s pipeline from [[AppConfig]]: every provider is resolved through
 * llm4s's [[ProviderRegistry]], so any provider module on the classpath (and any provider a test
 * registers) can be named in configuration, with nothing in ragbox matching on provider names.
 */
object Llm4sPipeline {

  /** Keyword (BM25 / PostgreSQL full-text) base table; llm4s creates `documents_keyword`. */
  val KeywordTableName: String = "documents"

  /**
   * Build the answer LLM client: resolve the configured provider id through the registry, let its
   * descriptor turn ragbox's settings into the provider's config, then build the client. llm4s's
   * clients send one request per call, so it is wrapped in a [[ReliableClient]] (retries with
   * backoff, and a circuit breaker). Both report to `metrics`.
   *
   * @return the client and the provider config it was built from, or the reason it could not be built
   */
  def llmClient(
    config: AppConfig,
    registry: ProviderRegistry,
    metrics: MetricsCollector = MetricsCollector.noop
  )(using ModelRegistryService): Result[(LLMClient, ProviderConfig)] = {
    val id = registry.canonicalId(config.llm.providerId)
    val section = llmSection(config, id)
    for {
      descriptor <- registry.resolve(id)
      _ <- Either.cond(
        !descriptor.configSpec.requiresApiKey || section.apiKey.isDefined || section.auth.isDefined,
        (),
        ConfigurationError(s"LLM provider '${id.asString}' needs an API key, and none is configured")
      )
      providerConfig <- descriptor.buildConfig(section, ProviderConfigContext.of(id.asString))
      client <- descriptor.build(providerConfig, ProviderBuildContext.of(LlmClientOptions(metrics)))
    } yield (ReliableClient(client, id.asString, ReliabilityConfig.default).withMetrics(metrics), providerConfig)
  }

  /** The answer LLM's settings as llm4s takes them. With workload identity, no API key is passed. */
  private def llmSection(config: AppConfig, id: ProviderId): NamedProviderConfig = {
    val auth = config.llm.workloadIdentity
    NamedProviderConfig(
      provider = id,
      model = ModelName(config.llm.modelName),
      baseUrl = config.llm.baseUrl.map(BaseUrl(_)),
      apiKey = if (auth.isDefined) None else config.apiKeys.getKey(id.asString).map(key => ApiKey(key.reveal)),
      auth = auth
    )
  }

  /**
   * What is wrong with the answer LLM's workload identity settings, naming their environment
   * variables; empty without any. Whether the token file can be read is not checked: a sidecar may
   * still have to write it, so that is part of readiness.
   */
  def llmAuthErrors(config: AppConfig, registry: ProviderRegistry)(using ModelRegistryService): List[String] = {
    val id = registry.canonicalId(config.llm.providerId)
    val tokenFile = LLMConfig.authEnvVar(LLMConfig.TokenFileKey)
    if (config.llm.auth.isEmpty) Nil
    else registry.resolve(id).fold(e => List(s"LLM_MODEL: ${e.message}"), { descriptor =>
      val keys = LLMConfig.TokenFileKey +: descriptor.configSpec.authExtras.map(_.name)
      val unused = config.llm.auth.keySet.diff(keys.toSet).toList.sorted.map(LLMConfig.authEnvVar)
      if (keys.sizeIs == 1) List(s"LLM_AUTH_* is set, but LLM provider '${id.asString}' does not support workload identity")
      else if (unused.nonEmpty) unused.map(name => s"$name is set, but LLM provider '${id.asString}' does not use it")
      else if (config.llm.workloadIdentity.isEmpty) List(s"$tokenFile must be set when another LLM_AUTH_* setting is")
      // llm4s, too, refuses both. A key that the embeddings use is not the LLM's
      else if (config.apiKeys.getKey(id.asString).isDefined && registry.canonicalEmbeddingId(config.embedding.providerId) != id)
        List(s"${ApiKeysConfig.envVarFor(id.asString)} and $tokenFile are both set; the LLM uses only one of them, remove the other")
      else descriptor.buildConfig(llmSection(config, id), ProviderConfigContext.of(id.asString)).left.toOption.toList.map { error =>
        // llm4s names its own configuration paths, which ragbox does not use
        val path = s"llm4s.providers.${id.asString}"
        keys.foldLeft(error.message.replace(s"$path.baseUrl", "LLM_BASE_URL")) { (message, key) =>
          message.replace(s"$path.auth.$key", LLMConfig.authEnvVar(key))
        }
      }
    })
  }

  /**
   * The embedding provider config llm4s asks for when it builds the pipeline (and that the
   * semantic chunker is built from). The provider's descriptor supplies its defaults; ragbox
   * supplies the API key, model and base URL from its own configuration.
   */
  def embeddingProviderConfig(config: AppConfig, registry: ProviderRegistry)(providerId: String): Result[EmbeddingProviderConfig] = {
    val id = registry.canonicalEmbeddingId(providerId)
    for {
      descriptor <- registry.resolveEmbedding(id)
      section = EmbeddingProviderSection(
        apiKey = config.apiKeys.getKey(id.asString),
        baseUrl = config.embedding.baseUrl.map(BaseUrl(_))
      )
      providerConfig <- descriptor.buildConfig(section, EmbeddingConfigContext(Some(ModelName(config.embedding.model))))
    } yield providerConfig
  }

  /** An embedding provider whose every call fails with `reason`. llm4s then answers hybrid searches from keywords. */
  def withoutEmbeddings(reason: String): (EmbeddingConfig, ProviderRegistry) = {
    val none = new EmbeddingProviderDescriptor {
      override val id: ProviderId = ProviderId("unavailable")
      override val configSpec: EmbeddingConfigSpec = EmbeddingConfigSpec(defaultBaseUrl = Some(BaseUrl("http://unavailable.invalid")))
      override def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
        Right(_ => Left(EmbeddingError(None, reason, id)))
    }
    (EmbeddingConfig(none.id.asString, "none", None), ProviderRegistry.ofEmbeddings(none))
  }

  /** The Cohere reranker config, when Cohere reranking is configured. */
  def rerankerConfig(config: AppConfig): Result[Option[RerankProviderConfig]] =
    config.rag.reranking.normalizedStrategy match {
      case Right("cohere") =>
        config.apiKeys.getKey("cohere")
          .toRight(ConfigurationError("Cohere reranking needs COHERE_API_KEY"))
          .map(key => Some(RerankProviderConfig(CohereReranker.DEFAULT_BASE_URL, key, config.rag.reranking.model)))
      case _ => Right(None)
    }

  /**
   * The stores of a pipeline over the table `vectors`, on ragbox's own connections. They create their tables
   * if need be. A pipeline does not close stores that it was given, nor do these close `dataSource`.
   */
  def stores(dataSource: DataSource, vectors: String): Result[(VectorStore, KeywordIndex)] =
    for {
      vectorStore <- PgVectorStore(dataSource, vectors)
      keywordIndex <- PgKeywordIndex(dataSource, KeywordTableName)
    } yield (vectorStore, keywordIndex)

  /**
   * The llm4s [[RAGConfig]] for ragbox's settings.
   *
   * llm4s searches through the [[SearchIndex]] (`queryWithPermissions`): vectors in pgvector, and
   * keywords by PostgreSQL full-text search over the same table. Of the pipeline's own [[stores]],
   * only deletes use anything.
   *
   * The answer temperature is not here: every answer passes its completion options with the call.
   */
  def ragConfig(
    config: AppConfig,
    searchIndex: SearchIndex,
    vectorStore: VectorStore,
    keywordIndex: KeywordIndex,
    llm: Option[LLMClient],
    tracing: Tracing
  ): Result[RAGConfig] = {
    val embedding = config.embedding
    val withEmbeddings = embedding.dimensions match {
      case Some(dims) => RAGConfig.default.withEmbeddings(embedding.providerId, embedding.model, dims)
      case None => RAGConfig.default.withEmbeddings(embedding.providerId, embedding.model)
    }
    val base = withEmbeddings
      .withChunking(config.rag.chunking.toChunkerStrategy, config.rag.chunking.size, config.rag.chunking.overlap)
      .withTopK(config.rag.search.topK)
      .withFusion(config.rag.search.toFusionStrategy)
      .withSystemPrompt(config.rag.systemPrompt)
      .withTracing(tracing)

    val stored = base.withSearchIndex(searchIndex).withVectorStore(vectorStore).withKeywordIndex(keywordIndex)

    def needsLlm(feature: String): Result[LLMClient] =
      llm.toRight(ConfigurationError(s"$feature needs the answer LLM, which is not available (see the LLM warning above)"))

    for {
      reranking <- config.rag.reranking.normalizedStrategy.left.map(ConfigurationError(_))
      reranked <- reranking match {
        case "cohere" => Right(stored.withCohereReranking(config.rag.reranking.model).withRerankTopK(config.rag.reranking.candidates))
        case "llm" => needsLlm("LLM reranking").map(_ => stored.withLLMReranking.withRerankTopK(config.rag.reranking.candidates))
        case _ => Right(stored)
      }
      transform <- config.rag.queryTransform.normalizedStrategy.left.map(ConfigurationError(_))
      transformed <- transform match {
        case "llm-rewrite" => needsLlm("LLM query rewriting").map(client => reranked.withQueryTransformer(LLMQueryRewriter(client)))
        case _ => Right(reranked)
      }
    } yield llm.fold(transformed)(transformed.withLLM)
  }

  /**
   * The embedding client and model ragbox embeds with outside a pipeline: for the semantic
   * chunker, which embeds sentences to find its boundaries, and for ingests
   * ([[RagPipelines.embed]]). Built the way llm4s's `RAG` builds its own.
   */
  def embedder(config: AppConfig, registry: ProviderRegistry)(using ModelRegistryService): Result[(EmbeddingClient, EmbeddingModelConfig)] = {
    val id = registry.canonicalEmbeddingId(config.embedding.providerId)
    for {
      descriptor <- registry.resolveEmbedding(id)
      providerConfig <- embeddingProviderConfig(config, registry)(id.asString)
      provider <- descriptor.build(providerConfig, EmbeddingBuildContext())
    } yield {
      val dims = config.embedding.dimensions.orElse(descriptor.dimensionsOf(providerConfig.model)).getOrElse(1536)
      (EmbeddingClient(provider).withProviderId(id), EmbeddingModelConfig(providerConfig.model, dims))
    }
  }

  /**
   * The length of the vectors the configured embedding model returns, if known. llm4s's model table
   * comes first: llm4s sends `embedding.dimensions` to no provider, so it cannot shorten a known
   * model's vectors, and only says what an unknown model returns.
   */
  def embeddingDimensions(config: AppConfig, registry: ProviderRegistry): Option[Int] =
    registry.resolveEmbedding(registry.canonicalEmbeddingId(config.embedding.providerId)).toOption
      .flatMap(_.dimensionsOf(ModelName(config.embedding.model)))
      .orElse(config.embedding.dimensions)

  /**
   * A chunker for `strategy`, built the way llm4s's `RAG` builds its own: the semantic chunker
   * embeds sentences with the configured embedding provider, every other strategy is
   * `ChunkerFactory.create`. ragbox chunks each document once - with the strategy its collection
   * and the runtime settings resolve to - and hands the chunks to llm4s, so the chunk store holds
   * exactly what was indexed.
   */
  def chunker(strategy: ChunkerFactory.Strategy, config: AppConfig, registry: ProviderRegistry)(using ModelRegistryService): Result[DocumentChunker] =
    strategy match {
      case ChunkerFactory.Strategy.Semantic =>
        embedder(config, registry).map { case (client, model) => ChunkerFactory.semantic(client, model) }
      case other => Right(ChunkerFactory.create(other))
    }

  /** The chunker for the configuration file's chunking strategy. */
  def chunker(config: AppConfig, registry: ProviderRegistry)(using ModelRegistryService): Result[DocumentChunker] =
    chunker(config.rag.chunking.toChunkerStrategy, config, registry)

  /** The llm4s chunking strategy named `name` (`simple`, `sentence`, `markdown` or `semantic`). */
  def chunkerStrategy(name: String): Result[ChunkerFactory.Strategy] =
    ChunkerFactory.Strategy.fromString(name).toRight(ConfigurationError(s"Unknown chunking strategy: $name"))

  /**
   * The settings an llm4s `RAG` instance bakes in when it is built, so the key it is kept by (see
   * [[PipelinePool]]): equal settings share an instance, and changing any of them - at runtime,
   * or for an experiment variant - needs another. topK and the answer temperature are not part
   * of it: every call passes them.
   */
  final case class PipelineSettings(
    fusionStrategy: String,
    rrfK: Int,
    systemPrompt: String,
    reranking: RerankingSettings,
    queryTransform: QueryTransformSettings
  ) {

    /** `config` with these settings, for [[ragConfig]] and [[rerankerConfig]]. */
    def applyTo(config: AppConfig): AppConfig =
      config.copy(rag = config.rag.copy(
        search = config.rag.search.copy(fusionStrategy = fusionStrategy, rrfK = rrfK),
        systemPrompt = systemPrompt,
        reranking = reranking,
        queryTransform = queryTransform
      ))
  }

  object PipelineSettings {

    /** The configuration file's pipeline settings. */
    def from(config: AppConfig): PipelineSettings =
      PipelineSettings(
        fusionStrategy = config.rag.search.fusionStrategy,
        rrfK = config.rag.search.rrfK,
        systemPrompt = config.rag.systemPrompt,
        reranking = config.rag.reranking,
        queryTransform = config.rag.queryTransform
      )
  }

  /** One earlier message of a chat session. */
  final case class ChatTurn(role: String, content: String)

  /** A chat session's earlier messages as the `history` llm4s's answer calls take. */
  def history(turns: Seq[ChatTurn]): Seq[Message] =
    turns.map {
      case ChatTurn("assistant", content) => AssistantMessage(content)
      case ChatTurn(_, content) => UserMessage(content)
    }
}
