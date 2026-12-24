package org.llm4s.ragbox.service

import cats.effect.IO
import cats.syntax.all._
import org.llm4s.llmconnect.auth.IdentityTokenProvider
import org.llm4s.ragbox.config.{AppConfig, RuntimeConfigManager}
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.registry.DocumentRegistry

import scala.concurrent.duration._

/**
 * Health, readiness and what the server is configured with: the configuration views, and the
 * available providers and models.
 */
final class SystemInfoService(config: AppConfig, pipelines: RagPipelines, documentRegistry: DocumentRegistry) {

  private val startTime: Long = System.currentTimeMillis()

  /** How the answer LLM's provider is signed in to; never a credential. */
  private def llmAuthMethod: String =
    if (config.llm.workloadIdentity.isDefined) "workload_identity"
    else if (config.apiKeys.getKey(config.llm.providerId).isDefined) "api_key"
    else "none"

  /** Current configuration. */
  def configInfo: IO[ConfigResponse] = pipelines.ready.map { connected =>
    val current = pipelines.current
    ConfigResponse(
      embedding = EmbeddingConfigInfo(
        provider = config.embedding.provider,
        model = config.embedding.model,
        dimensions = config.embedding.dimensions
      ),
      llm = LLMConfigInfo(model = config.llm.model, temperature = current.llmTemperature, authMethod = llmAuthMethod),
      rag = RAGConfigInfo(
        chunkingStrategy = current.chunkingStrategy,
        chunkSize = current.chunkSize,
        chunkOverlap = current.chunkOverlap,
        topK = current.topK,
        fusionStrategy = current.fusionStrategy,
        rrfK = current.rrfK,
        searchMode = "hybrid",
        fusionApplies = true,
        reranking = config.rag.reranking.normalizedStrategy.getOrElse(config.rag.reranking.strategy),
        queryTransform = config.rag.queryTransform.normalizedStrategy.getOrElse(config.rag.queryTransform.strategy)
      ),
      database = DatabaseConfigInfo(
        host = config.database.effectiveHost,
        port = config.database.effectivePort,
        database = config.database.effectiveDatabase,
        tableName = pipelines.vectorTable,
        connected = connected
      )
    )
  }

  /** Detailed configuration with changeability annotations. */
  def detailedConfig: IO[DetailedConfigResponse] = (pipelines.ready, pipelines.index.traverse(_.info)).mapN { (connected, index) =>
    val current = pipelines.current
    DetailedConfigResponse(
      embedding = VisibilityEmbeddingConfig(
        provider = config.embedding.provider,
        model = config.embedding.model,
        dimensions = config.embedding.dimensions,
        changeability = ChangeabilityInfo.cold
      ),
      llm = VisibilityLLMConfig(
        model = config.llm.model,
        temperature = current.llmTemperature,
        authMethod = llmAuthMethod,
        changeability = ChangeabilityInfo.hot,
        modelChangeability = ChangeabilityInfo.restart
      ),
      rag = DetailedRAGConfigInfo(
        chunkingStrategy = ConfigSetting("chunkingStrategy", current.chunkingStrategy, ChangeabilityInfo.warm),
        chunkSize = ConfigSetting("chunkSize", current.chunkSize.toString, ChangeabilityInfo.warm),
        chunkOverlap = ConfigSetting("chunkOverlap", current.chunkOverlap.toString, ChangeabilityInfo.warm),
        topK = ConfigSetting("topK", current.topK.toString, ChangeabilityInfo.hot),
        fusionStrategy = ConfigSetting("fusionStrategy", current.fusionStrategy, ChangeabilityInfo.hot),
        rrfK = ConfigSetting("rrfK", current.rrfK.toString, ChangeabilityInfo.hot),
        systemPrompt = Some(current.systemPrompt),
        searchMode = "hybrid"
      ),
      database = VisibilityDatabaseConfig(
        host = config.database.effectiveHost,
        port = config.database.effectivePort,
        database = config.database.effectiveDatabase,
        tableName = pipelines.vectorTable,
        connected = connected
      ),
      runtimeConfigurable = RuntimeConfigurableInfo(
        hotSettings = RuntimeConfigManager.HotSettings,
        warmSettings = RuntimeConfigManager.WarmSettings,
        coldSettings = Seq("embeddingProvider", "embeddingModel", "llmModel", "databaseHost", "databasePort")
      ),
      index = index
    )
  }

  // Live model lists by provider id, with when they were fetched
  private val modelListCache = new java.util.concurrent.ConcurrentHashMap[String, (Long, Seq[String])]()

  /**
   * Available providers: every LLM and embedding provider registered with llm4s's
   * `ProviderRegistry`. A provider counts as configured when ragbox has the API key and base URL
   * it needs; for the answer LLM's, workload identity replaces the key. Models come from the
   * provider's live model lister when it has one and is configured (cached for
   * [[RAGService.ModelListTtlMillis]]), otherwise from llm4s's bundled model metadata and the
   * embedding descriptors' model tables.
   */
  def providers: IO[ProvidersResponse] =
    for {
      llmProviders <- pipelines.providerRegistry.ids.toList.parTraverse(llmProviderInfo)
      embeddingProviders = pipelines.providerRegistry.embeddingIds.map(embeddingProviderInfo)
    } yield ProvidersResponse(
      embeddingProviders = embeddingProviders,
      llmProviders = llmProviders,
      chunkingStrategies = org.llm4s.chunking.ChunkerFactory.Strategy.all.map(_.name),
      fusionStrategies = RAGService.FusionStrategies
    )

  private def bundledModels(provider: String, mode: org.llm4s.model.ModelMode): Seq[String] =
    pipelines.modelRegistry.toOption
      .flatMap(_.listByProvider(org.llm4s.types.ProviderModelTypes.ProviderId(provider)).toOption)
      .getOrElse(Nil)
      .filter(_.mode == mode)
      .map(_.modelId.asString)
      .sorted

  private def embeddingProviderInfo(id: String): ProviderInfo = {
    val descriptor = pipelines.providerRegistry.findEmbedding(org.llm4s.types.ProviderModelTypes.ProviderId(id))
    val fromDescriptor = descriptor.map(_.modelDimensions.keys.toSeq.map(_.asString).sorted).getOrElse(Nil)
    val models = if (fromDescriptor.nonEmpty) fromDescriptor else bundledModels(id, org.llm4s.model.ModelMode.Embedding)
    val needsKey = descriptor.exists(_.configSpec.requiresApiKey)
    ProviderInfo(id, models, configured = !needsKey || config.apiKeys.getKey(id).isDefined)
  }

  private def llmProviderInfo(id: String): IO[ProviderInfo] = {
    val providerId = org.llm4s.types.ProviderModelTypes.ProviderId(id)
    val descriptor = pipelines.providerRegistry.find(providerId)
    val isActive = config.llm.providerId == id
    val auth = if (isActive) config.llm.workloadIdentity else None
    val apiKey = if (auth.isDefined) None else config.apiKeys.getKey(id)
    val baseUrl = (if (isActive) config.llm.baseUrl else None)
      .map(org.llm4s.types.ProviderModelTypes.BaseUrl(_))
      .orElse(descriptor.flatMap(_.configSpec.defaultBaseUrl))
    val configured = descriptor.map(_.configSpec).exists { spec =>
      (!spec.requiresApiKey || apiKey.isDefined || auth.isDefined) && (!spec.requiresBaseUrl || baseUrl.isDefined)
    }
    val bundled = bundledModels(id, org.llm4s.model.ModelMode.Chat)
    val listed: IO[Option[Seq[String]]] = descriptor.flatMap(_.modelLister).filter(_ => configured) match {
      case None => IO.pure(None)
      case Some(lister) =>
        Option(modelListCache.get(id)).filter { case (at, _) =>
          System.currentTimeMillis() - at < RAGService.ModelListTtlMillis
        } match {
          case Some((_, models)) => IO.pure(Some(models))
          case None =>
            val section = org.llm4s.config.NamedProviderConfig(
              provider = providerId,
              model = org.llm4s.types.ProviderModelTypes.ModelName(if (isActive) config.llm.modelName else ""),
              baseUrl = baseUrl,
              apiKey = apiKey.map(k => org.llm4s.types.ProviderModelTypes.ApiKey(k.reveal)),
              auth = auth
            )
            IO.interruptible {
              val http = org.llm4s.http.Llm4sHttpClient.create(org.llm4s.http.HttpClientOptions(connectTimeout = Some(3.seconds)))
              lister.listModels(section, http).map(_.map(_.name.asString).sorted.toSeq)
            }.timeout(5.seconds).attempt.map {
              case Right(Right(models)) if models.nonEmpty =>
                modelListCache.put(id, (System.currentTimeMillis(), models))
                Some(models)
              case Right(Left(error)) =>
                SystemInfoService.logger.debug(s"Listing models of '$id' failed: ${error.message}")
                None
              case Left(e) =>
                SystemInfoService.logger.debug(s"Listing models of '$id' failed: ${e.getMessage}")
                None
              case _ => None
            }
        }
    }
    listed.map(live => ProviderInfo(id, live.getOrElse(bundled), configured))
  }

  /** Basic health check with system information. */
  def healthCheck: IO[HealthResponse] = IO {
    val runtime = Runtime.getRuntime
    val maxMemory = runtime.maxMemory() / (1024 * 1024)
    val usedMemory = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
    val freePercent = if (maxMemory > 0) ((maxMemory - usedMemory) * 100 / maxMemory).toInt else 0
    HealthResponse(
      status = "healthy",
      version = org.llm4s.ragbox.BuildInfo.version,
      uptime = System.currentTimeMillis() - startTime,
      system = Some(SystemInfo(
        memoryUsedMb = usedMemory,
        memoryMaxMb = maxMemory,
        memoryFreePercent = freePercent,
        cpuCount = runtime.availableProcessors(),
        javaVersion = System.getProperty("java.version", "unknown")
      ))
    )
  }

  /**
   * Readiness: the database answers a real query and the pipeline can be built (an earlier failed
   * build is retried, so readiness recovers on its own). With workload identity for the answer LLM,
   * its token file can be read too: a sidecar may write it after the server starts. A worker answers no
   * questions, so it does without. The failure
   * reasons are logged; the response only says which check failed, as it is public.
   */
  def readinessCheck: IO[ReadinessResponse] = {
    def check(name: String, failure: String)(io: IO[?]): IO[CheckStatus] =
      io.attempt.flatMap {
        case Right(_) => IO.pure(CheckStatus("ok"))
        case Left(e) =>
          IO(SystemInfoService.logger.warn(s"Readiness check '$name' failed: ${e.getMessage}")).as(CheckStatus("error", Some(failure)))
      }

    val apiKeyCheck =
      if (config.apiKeys.hasAnyKey || config.llm.workloadIdentity.isDefined) CheckStatus("ok") else CheckStatus("warning", Some("No API keys configured"))

    for {
      db <- check("database", "Database unreachable")(documentRegistry.count())
      rag <- check("rag_instance", "RAG pipeline not available")(pipelines.rag)
      identity <- config.llm.workloadIdentity.filter(_ => config.server.role.servesApi).traverse { auth =>
        check("llm_identity", "LLM identity token file cannot be read (LLM_AUTH_IDENTITY_TOKEN_FILE)")(
          RagPipelines.blockingResult(IdentityTokenProvider.from(auth.identityToken).current())
        )
      }
    } yield ReadinessResponse(
      ready = (Seq(rag, db) ++ identity).forall(_.status == "ok"),
      checks = Map("database" -> db, "rag_instance" -> rag, "api_keys" -> apiKeyCheck) ++ identity.map("llm_identity" -> _)
    )
  }
}

object SystemInfoService {
  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[SystemInfoService])
}
