package org.llm4s.ragbox

import cats.effect.IO
import com.typesafe.config.{Config, ConfigFactory, ConfigUtil}
import org.llm4s.ragbox.auth.{ClaimMappingConfig, OAuthConfig, OAuthSessionConfig, OidcProviders}
import org.llm4s.ragbox.config._
import org.llm4s.ragbox.ingestion.IngestionConfig
import org.llm4s.security.Secret

import scala.util.Try

/** Reads the server's [[AppConfig]] from application.conf and the environment. */
object ConfigLoader {

  /**
   * Load configuration from application.conf with environment variable overrides.
   */
  def load: IO[AppConfig] = IO.delay {
    val config = ConfigFactory.load()
    parseConfig(config)
  }

  /** Whether the removed setting `PERMISSIONS_REQUIRED` / `permissions.required` is still set to false. */
  def setsPermissionsRequiredFalse(config: Config = ConfigFactory.load(), env: Map[String, String] = sys.env): Boolean =
    (env.get("PERMISSIONS_REQUIRED") ++ getOptionalString(config, "permissions.required"))
      .exists(value => Set("false", "no", "off").contains(value.trim.toLowerCase))

  /** Whether the removed setting `OAUTH_SESSION_STORAGE` / `security.auth.oauth.session-storage` still asks for anything but the database. */
  def setsSessionStorage(config: Config = ConfigFactory.load(), env: Map[String, String] = sys.env): Boolean =
    (env.get("OAUTH_SESSION_STORAGE") ++ getOptionalString(config, "security.auth.oauth.session-storage"))
      .exists(value => !Set("", "postgres", "postgresql").contains(value.trim.toLowerCase))

  private[ragbox] def parseConfig(config: Config): AppConfig = {
    AppConfig(
      server = ServerConfig(
        host = config.getString("server.host"),
        port = config.getInt("server.port"),
        role = if (config.hasPath("server.role")) ServerRole.fromString(config.getString("server.role")) else ServerRole.All
      ),
      database = DatabaseConfig(
        host = config.getString("database.host"),
        port = config.getInt("database.port"),
        database = config.getString("database.database"),
        user = config.getString("database.user"),
        password = Secret(config.getString("database.password")),
        tableName = config.getString("database.table-name"),
        url = getOptionalString(config, "database.url"),
        poolSize = getOptionalInt(config, "database.pool-size").getOrElse(DatabaseConfig.DefaultPoolSize),
        migrateOnStart = !config.hasPath("database.migrate-on-start") || config.getBoolean("database.migrate-on-start")
      ),
      embedding = EmbeddingConfig(
        provider = config.getString("embedding.provider"),
        model = config.getString("embedding.model"),
        dimensions = getOptionalInt(config, "embedding.dimensions"),
        baseUrl = getOptionalString(config, "embedding.base-url")
      ),
      llm = LLMConfig(
        model = config.getString("llm.model"),
        temperature = config.getDouble("llm.temperature"),
        baseUrl = getOptionalString(config, "llm.base-url"),
        auth = {
          import scala.jdk.CollectionConverters._
          val keys = if (config.hasPath("llm.auth")) config.getObject("llm.auth").keySet.asScala.toSeq else Nil
          keys.flatMap(key => getOptionalString(config, s"llm.auth.$key").map(key -> _.trim)).filter(_._2.nonEmpty).toMap
        }
      ),
      rag = RAGSettings(
        chunking = ChunkingSettings(
          strategy = config.getString("rag.chunking.strategy"),
          size = config.getInt("rag.chunking.size"),
          overlap = config.getInt("rag.chunking.overlap")
        ),
        search = SearchSettings(
          topK = config.getInt("rag.search.top-k"),
          fusionStrategy = config.getString("rag.search.fusion-strategy"),
          rrfK = config.getInt("rag.search.rrf-k")
        ),
        systemPrompt = config.getString("rag.system-prompt"),
        reranking = RerankingSettings(
          strategy = getOptionalString(config, "rag.reranking.strategy").getOrElse("none"),
          model = getOptionalString(config, "rag.reranking.model").getOrElse(RerankingSettings().model),
          candidates = getOptionalInt(config, "rag.reranking.candidates").getOrElse(RerankingSettings().candidates)
        ),
        queryTransform = QueryTransformSettings(
          strategy = getOptionalString(config, "rag.query-transform.strategy").getOrElse("none")
        ),
        chat = ChatSettings(
          historyMessages = getOptionalInt(config, "rag.chat.history-messages").getOrElse(ChatSettings().historyMessages)
        )
      ),
      apiKeys = ApiKeysConfig.load(config),
      // The HOCON section, with INGEST_* environment variables applied over it
      ingestion = IngestionConfig.withEnv(IngestionConfig.fromConfig(config))
        .copy(policy = IngestionConfig.policyFromConfig(config)),
      security = SecurityConfig(
        apiKey = getOptionalString(config, "security.api-key"),
        allowAdminHeader = Try(config.getBoolean("security.allow-admin-header")).getOrElse(false),
        auth = AuthConfig(
          mode = AuthMode.fromString(Try(config.getString("security.auth.mode")).getOrElse("open")),
          basic = BasicAuthConfig(
            adminUsername = Try(config.getString("security.auth.basic.admin-username")).getOrElse("admin"),
            adminPassword = getOptionalString(config, "security.auth.basic.admin-password")
          ),
          oauth = parseOAuthConfig(config),
          jwtSecret = {
            val explicitSecret = Try(config.getString("security.auth.jwt-secret")).toOption.filter(_.nonEmpty)
            explicitSecret.getOrElse {
              // Generate a random secret if not configured
              // For basic mode, validation will fail because jwtSecretExplicitlySet = false
              java.util.UUID.randomUUID().toString
            }
          },
          jwtSecretExplicitlySet = Try(config.getString("security.auth.jwt-secret")).toOption.exists(_.nonEmpty),
          jwtExpiration = Try(config.getLong("security.auth.jwt-expiration")).getOrElse(86400L),  // 24 hours
          trustedProxyHeaders = config.hasPath("security.auth.trusted-proxy-headers") &&
            config.getBoolean("security.auth.trusted-proxy-headers"),
          jwtIssuer = getOptionalString(config, "security.auth.jwt-issuer").getOrElse(AuthConfig.DefaultJwtIssuer),
          jwtAudience = getOptionalString(config, "security.auth.jwt-audience").getOrElse(AuthConfig.DefaultJwtAudience),
          passwordMinLength = getOptionalInt(config, "security.auth.password-min-length")
            .getOrElse(PasswordPolicy.DefaultMinLength),
          passwordHashIterations = getOptionalInt(config, "security.auth.password-hash-iterations")
            .getOrElse(PasswordHashParams.DefaultIterations)
        )
      ),
      metrics = MetricsConfig(
        enabled = Try(config.getBoolean("metrics.enabled")).getOrElse(false),
        // Not wrapped in Try: an invalid METRICS_REQUIRE_AUTH must not silently expose /metrics
        requireAuth = !config.hasPath("metrics.require-auth") || config.getBoolean("metrics.require-auth"),
        port = getOptionalString(config, "metrics.port").map(_ => config.getInt("metrics.port"))
      ),
      production = ProductionConfig(
        rateLimit = RateLimitConfig(
          enabled = Try(config.getBoolean("production.rate-limit.enabled")).getOrElse(false),
          maxRequests = Try(config.getInt("production.rate-limit.max-requests")).getOrElse(100),
          windowSeconds = Try(config.getInt("production.rate-limit.window-seconds")).getOrElse(60),
          trustedProxies = stringList(config, "production.rate-limit.trusted-proxies"),
          maxClients = getOptionalInt(config, "production.rate-limit.max-clients").getOrElse(RateLimitConfig.DefaultMaxClients),
          loginMaxAttempts = getOptionalInt(config, "production.rate-limit.login.max-attempts")
            .getOrElse(RateLimitConfig.DefaultLoginMaxAttempts),
          loginWindowSeconds = getOptionalInt(config, "production.rate-limit.login.window-seconds")
            .getOrElse(RateLimitConfig.DefaultLoginWindowSeconds)
        ),
        requestSize = RequestSizeConfig(
          enabled = Try(config.getBoolean("production.request-size.enabled")).getOrElse(true),
          maxBodySizeMb = Try(config.getInt("production.request-size.max-body-size-mb")).getOrElse(10)
        ),
        shutdown = ShutdownConfig(
          timeoutSeconds = Try(config.getInt("production.shutdown.timeout-seconds")).getOrElse(30)
        ),
        cors = CorsConfig(
          allowedOrigins = stringList(config, "production.cors.allowed-origins"),
          allowAllOrigins = Try(config.getBoolean("production.cors.allow-all-origins")).getOrElse(false)
        )
      ),
      queryLog = QueryLogConfig(
        // A value that is not a number fails startup, rather than silently keeping entries forever
        retentionDays = getOptionalString(config, "query-log.retention-days").map(_ => config.getInt("query-log.retention-days"))
      ),
      documents = DocumentsConfig(
        maxTextMb = getOptionalString(config, "documents.max-text-mb").fold(DocumentsConfig.DefaultMaxTextMb)(_ => config.getInt("documents.max-text-mb")),
        maxConcurrentIndexing = getOptionalString(config, "documents.max-concurrent-indexing")
          .fold(DocumentsConfig.DefaultMaxConcurrentIndexing)(_ => config.getInt("documents.max-concurrent-indexing"))
      ),
      groupLookup = Option.when(config.hasPath("group-lookup.name"))(config.getString("group-lookup.name").trim).filter(_.nonEmpty).map { name =>
        val settings = ConfigUtil.joinPath("group-lookup", "settings", name)
        GroupLookupConfig(name, if (config.hasPath(settings)) config.getConfig(settings) else ConfigFactory.empty())
      }
    )
  }

  private def getOptionalString(config: Config, path: String): Option[String] =
    Try(config.getString(path)).toOption.filter(_.nonEmpty)

  private def getOptionalInt(config: Config, path: String): Option[Int] =
    Try(config.getInt(path)).toOption

  /**
   * A list setting given either as a HOCON list or as one string split on `separators` (a
   * regex; env vars can only carry strings).
   */
  private def stringList(config: Config, path: String, separators: String = ","): Seq[String] =
    if (!config.hasPath(path)) Seq.empty
    else {
      import scala.jdk.CollectionConverters._
      Try(config.getStringList(path).asScala.toSeq)
        .orElse(Try(config.getString(path).split(separators).toSeq))
        .getOrElse(Seq.empty)
        .map(_.trim)
        .filter(_.nonEmpty)
    }

  /**
   * Parse OAuth configuration from config.
   * Returns None if OAuth is not configured.
   */
  private def parseOAuthConfig(config: Config): Option[OAuthConfig] = {
    val provider = Try(config.getString("security.auth.oauth.provider")).getOrElse("google")
    val clientId = getOptionalString(config, "security.auth.oauth.client-id").getOrElse("")
    val clientSecret = getOptionalString(config, "security.auth.oauth.client-secret").getOrElse("")
    val redirectUri = getOptionalString(config, "security.auth.oauth.redirect-uri").getOrElse("")

    // Only create OAuth config if at least client-id is configured
    if (clientId.isEmpty) {
      None
    } else {
      val providerConfig = provider.toLowerCase match {
        case "google" =>
          OidcProviders.google(clientId, clientSecret, redirectUri)

        case "azure" =>
          val tenantId = getOptionalString(config, "security.auth.oauth.azure-tenant-id")
            .getOrElse(throw new IllegalArgumentException("OAUTH_AZURE_TENANT_ID required for Azure AD provider"))
          OidcProviders.azureAd(tenantId, clientId, clientSecret, redirectUri)

        case "okta" =>
          val domain = getOptionalString(config, "security.auth.oauth.okta-domain")
            .getOrElse(throw new IllegalArgumentException("OAUTH_OKTA_DOMAIN required for Okta provider"))
          val authServerId = getOptionalString(config, "security.auth.oauth.okta-auth-server-id")
            .getOrElse(OidcProviders.OktaDefaultAuthServerId)
          OidcProviders.okta(domain, clientId, clientSecret, redirectUri, authServerId)

        case "keycloak" =>
          val baseUrl = getOptionalString(config, "security.auth.oauth.keycloak-base-url")
            .getOrElse(throw new IllegalArgumentException("OAUTH_KEYCLOAK_BASE_URL required for Keycloak provider"))
          val realm = getOptionalString(config, "security.auth.oauth.keycloak-realm")
            .getOrElse(throw new IllegalArgumentException("OAUTH_KEYCLOAK_REALM required for Keycloak provider"))
          OidcProviders.keycloak(baseUrl, realm, clientId, clientSecret, redirectUri)

        case "custom" =>
          OidcProviders.custom(
            clientId = clientId,
            clientSecret = clientSecret,
            redirectUri = redirectUri,
            authorizationEndpoint = getOptionalString(config, "security.auth.oauth.authorization-endpoint")
              .getOrElse(throw new IllegalArgumentException("OAUTH_AUTHORIZATION_ENDPOINT required for custom provider")),
            tokenEndpoint = getOptionalString(config, "security.auth.oauth.token-endpoint")
              .getOrElse(throw new IllegalArgumentException("OAUTH_TOKEN_ENDPOINT required for custom provider")),
            userinfoEndpoint = getOptionalString(config, "security.auth.oauth.userinfo-endpoint")
              .getOrElse(throw new IllegalArgumentException("OAUTH_USERINFO_ENDPOINT required for custom provider")),
            jwksUri = getOptionalString(config, "security.auth.oauth.jwks-uri")
              .getOrElse(throw new IllegalArgumentException("OAUTH_JWKS_URI required for custom provider")),
            issuer = getOptionalString(config, "security.auth.oauth.issuer")
              .getOrElse(throw new IllegalArgumentException("OAUTH_ISSUER required for custom provider"))
          )

        case other =>
          throw new IllegalArgumentException(s"Unknown OAuth provider: $other. Use: google, azure, okta, keycloak, or custom")
      }

      // Parse claim mapping
      val claimMapping = ClaimMappingConfig(
        userId = Try(config.getString("security.auth.oauth.claim-mapping.user-id")).getOrElse("sub"),
        email = Try(config.getString("security.auth.oauth.claim-mapping.email")).getOrElse("email"),
        groups = Try(config.getString("security.auth.oauth.claim-mapping.groups")).getOrElse("groups"),
        name = Try(config.getString("security.auth.oauth.claim-mapping.name")).getOrElse("name")
      )

      // Parse session config
      val sessionConfig = OAuthSessionConfig(
        cookieName = Try(config.getString("security.auth.oauth.session.cookie-name")).getOrElse("ragbox_session"),
        cookieSecure = Try(config.getBoolean("security.auth.oauth.session.cookie-secure")).getOrElse(true),
        cookieMaxAge = Try(config.getInt("security.auth.oauth.session.cookie-max-age")).getOrElse(86400)
      )

      // OAUTH_SCOPES (space- or comma-separated) replaces the provider preset's scopes
      val scopes = stringList(config, "security.auth.oauth.scopes", "[,\\s]+").distinct.toList

      Some(OAuthConfig(
        provider = if (scopes.isEmpty) providerConfig else providerConfig.copy(scopes = scopes),
        claimMapping = claimMapping,
        session = sessionConfig,
        stateTtl = Try(config.getInt("security.auth.oauth.state-ttl")).getOrElse(300),
        adminGroups = getOptionalString(config, "security.auth.oauth.admin-groups")
          .map(_.split(",").map(_.trim).filter(_.nonEmpty).toSet)
          .getOrElse(Set.empty)
      ))
    }
  }
}
