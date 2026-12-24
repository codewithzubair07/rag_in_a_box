package org.llm4s.ragbox

import cats.effect.{ExitCode, IO, Resource}
import cats.syntax.all._
import com.comcast.ip4s._
import fs2.io.net.Network
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Server
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.slf4j.Slf4jFactory
import org.typelevel.log4cats.Logger
import cats.effect.std.Supervisor
import org.llm4s.rag.permissions.SearchIndex
import org.llm4s.rag.permissions.pg.PgSearchIndex
import org.llm4s.ragbox.api.GroupLookup
import org.llm4s.ragbox.config.{AppConfig, RuntimeConfigManager}
import org.llm4s.ragbox.registry.PgCollectionConfigRegistry
import org.llm4s.ragbox.db.{ConnectionPool, Migrations}
import org.llm4s.ragbox.ingestion.{IngestionScheduler, IngestionService, IngestionTrigger}
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.model.ModelRegistryService
import org.llm4s.ragbox.service.{Llm4sPipeline, RAGService}

import javax.sql.DataSource
import scala.concurrent.duration._

/**
 * RAG in a Box as a program, with the parts that can be replaced. [[Main]], which the standard image
 * runs, is `RagboxServer().run(args)`; a program of your own passes its parts:
 *
 * {{{
 * object MyServer extends IOApp {
 *   def run(args: List[String]): IO[ExitCode] =
 *     RagboxServer(groupLookup = Some(myDirectory)).run(args)
 * }
 * }}}
 *
 * Name the arguments: a new part can be added at any place.
 *
 * @param config      the configuration; by default from application.conf and the environment
 * @param groupLookup groups from a system outside the sign-in; by default those of the extension that
 *                    `GROUP_LOOKUP` selects, if it is set. Both at once are refused
 * @param providers   the llm4s providers `LLM_MODEL` and `EMBEDDING_PROVIDER` can name; by default those
 *                    on the classpath
 */
final case class RagboxServer(
  config: IO[AppConfig] = ConfigLoader.load,
  groupLookup: Option[GroupLookup] = None,
  providers: ProviderRegistry = ProviderRegistry.default
) {
  import RagboxServer._

  private implicit val loggerFactory: LoggerFactory[IO] = Slf4jFactory.create[IO]
  // The name these log lines have always had
  private val logger: Logger[IO] = loggerFactory.getLoggerFromName("org.llm4s.ragbox.Main")

  // Not the default selector-based sockets: there the port stays open, unanswered, during shutdown,
  // and an idle server can miss connections (typelevel/cats-effect#4628). With these it can still stay open, but
  // rarely: if a connection arrives just as the server stops, until the open requests end or the shutdown times out
  private implicit val network: Network[IO] = Network.forAsync[IO]

  /**
   * Start the server with all its endpoints, and run until cancelled, which stops it gracefully.
   *
   * With `--migrate-only`, applies the database migrations and exits instead (for a deploy job
   * that migrates before the servers roll out with `database.migrate-on-start = false`).
   */
  def run(args: List[String]): IO[ExitCode] =
    args match {
      case Nil => serve
      case List(MigrateOnlyFlag) => migrateOnly
      case other =>
        logger.error(s"Unknown arguments: ${other.mkString(" ")} (supported: $MigrateOnlyFlag)").as(ExitCode(2))
    }

  /** Apply the database migrations and exit. */
  private def migrateOnly: IO[ExitCode] =
    for {
      _ <- IO.blocking(Extensions.refuseServerFiles())
      config <- config
      _ <- config.database.urlError.traverse_(e => IO.raiseError(new IllegalStateException(s"Invalid DATABASE_URL: $e")))
      _ <- logger.info(s"Migrating ${config.database.effectiveHost}:${config.database.effectivePort}/${config.database.effectiveDatabase}")
      _ <- ConnectionPool.create(config.database, Some(ConnectionPool.PoolConfig(maximumPoolSize = 2, minimumIdle = 0)))
        .use(migrate)
    } yield ExitCode.Success

  /** Apply pending migrations to `pool`, logging what was done. */
  private def migrate(pool: DataSource): IO[Unit] =
    Migrations.migrate(pool).flatMap { result =>
      val version = result.schemaVersion.getOrElse("none")
      if (result.applied.isEmpty) logger.info(s"Database schema is up to date (version $version)")
      else logger.info(s"Applied ${result.applied.size} migration(s): ${result.applied.mkString(", ")}; schema version $version")
    }

  private def serve: IO[ExitCode] = {
    for {
      _ <- logger.info(banner)
      _ <- logger.info("Starting RAG in a Box...")
      _ <- IO.blocking(Extensions.refuseServerFiles())
      config <- config
      // Validate configuration at startup
      llmAuthErrors = ModelRegistryService.default().fold(e => List(e.message), registry =>
        Llm4sPipeline.llmAuthErrors(config, providers)(using registry))
      _ <- config.validate() ++ llmAuthErrors match {
        case Nil => IO.unit
        case errors =>
          errors.traverse_(e => logger.error(s"Configuration error: $e")) *>
          IO.raiseError(new IllegalStateException(s"Configuration validation failed: ${errors.mkString(", ")}"))
      }
      _ <- IO.whenA(ConfigLoader.setsPermissionsRequiredFalse())(logger.warn(
        "PERMISSIONS_REQUIRED=false no longer has any effect: queries always apply permissions. Remove the setting"
      ))
      _ <- IO.whenA(ConfigLoader.setsSessionStorage())(logger.warn(
        "OAUTH_SESSION_STORAGE no longer has any effect: sign-in sessions are always in the database. Remove the setting once every server runs this version"
      ))
      _ <- logger.info(s"Server role: ${config.server.role.toString.toLowerCase}")
      _ <- logger.info(s"Server will listen on ${config.server.host}:${config.server.port}")
      _ <- logger.info(s"Embedding provider: ${config.embedding.provider}/${config.embedding.model}")
      _ <- logger.info(s"LLM model: ${config.llm.model}")
      _ <- logger.info(s"Database: ${config.database.effectiveHost}:${config.database.effectivePort}/${config.database.effectiveDatabase}${if (config.database.parsedUrl.isDefined) " (from DATABASE_URL)" else ""}")
      _ <- logger.info("Document registry: PostgreSQL (persistent)")
      _ <- logger.info(s"Authentication: mode=${config.security.auth.mode.toString.toLowerCase}, API key ${if (config.security.apiKey.exists(_.nonEmpty)) "set" else "not set"}${if (!config.security.isEnabled) " (open: every request is an anonymous administrator)" else ""}")
      _ <- logger.info(s"Metrics endpoint: ${if (!config.metrics.enabled) "disabled" else if (config.metrics.requireAuth) "enabled (/metrics, administrators only)" else "enabled (/metrics, public)"}")
      _ <- logger.info(s"Rate limiting: ${if (config.production.rateLimit.enabled) s"enabled (${config.production.rateLimit.maxRequests}/${config.production.rateLimit.windowSeconds}s)" else "disabled"}; login throttling: ${if (config.production.rateLimit.loginMaxAttempts > 0) s"${config.production.rateLimit.loginMaxAttempts} failures/${config.production.rateLimit.loginWindowSeconds}s per IP and per username" else "disabled"}; trusted proxies: ${if (config.production.rateLimit.trustedProxies.isEmpty) "none" else config.production.rateLimit.trustedProxies.mkString(", ")}")
      _ <- logger.info(s"Request size limit: ${if (config.production.requestSize.enabled) s"enabled (${config.production.requestSize.maxBodySizeMb}MB)" else "disabled"}")
      _ <- logger.info(s"CORS: ${config.production.cors.describe}")
      exitCode <- server(config).use(_ => IO.never).as(ExitCode.Success)
    } yield exitCode
  }

  /** The running server; releasing it stops everything (order: DESIGN.md, "Startup and wiring"). */
  private[ragbox] def server(config: AppConfig): Resource[IO, Server] = {
    for {
      _ <- Resource.onFinalize(logger.info("Shutdown complete."))

      // First, so that an extension that does not fit stops the start before the database is touched
      extensions <- Resource.eval(IO.blocking(Extensions.find()))
      found = extensions.describe(config, providers)
      _ <- Resource.eval(IO.whenA(found.nonEmpty)(logger.info(s"Extensions: ${found.map(Extensions.line).mkString("; ")}")))
      _ <- Resource.eval(extensions.problems.traverse_(p => logger.warn(s"Extension not loaded: $p")))
      groupLookup <- extensions.groupLookup(config.groupLookup, groupLookup)

      metrics = Option.when(config.metrics.enabled)(new AppMetrics)

      // One connection pool for the whole application, created first and passed to every
      // database component (registries, chunk store, permission search index). Released last.
      dbPool <- ConnectionPool.create(config.database, tracker = metrics.map(_.poolTracker))

      // Bring ragbox's schema up to date before anything uses it. Replicas starting together
      // are serialised by Flyway's lock. llm4s's own tables are created afterwards, by the
      // search index and vector store.
      _ <- Resource.eval(
        if (config.database.migrateOnStart) migrate(dbPool)
        else logger.info("Database migrations on start disabled (database.migrate-on-start = false)")
      )

      config <- Resource.eval(RAGService.withIndexTable(config, dbPool))
      _ <- createSearchIndex(config, dbPool)

      // Runtime settings (restored from the database) and per-collection chunking configs, which
      // the RAG service reads on every query and ingest
      runtimeConfigManager <- Resource.eval(RuntimeConfigManager(config, dbPool))
      collectionConfigRegistry <- Resource.eval(PgCollectionConfigRegistry(dbPool))

      ragService <- Resource.make(RAGService.create(
        config, dbPool, providers, runtimeSettings = Some(runtimeConfigManager), collectionConfigs = Some(collectionConfigRegistry),
        metrics = metrics
      ))(_.close())

      // Registries, services, routes and the middleware stack (shared with the full-stack tests)
      app <- RagboxApp.resource(
        config, dbPool, ragService,
        runtimeConfigManager = Some(runtimeConfigManager),
        collectionConfigRegistry = Some(collectionConfigRegistry),
        metrics = metrics,
        groupLookup = groupLookup,
        extensions = found
      )

      // Background tasks use the pool and the app's components, so they end before those are released
      supervisor <- Supervisor[IO]

      // Parse host and port
      host = Host.fromString(config.server.host).getOrElse(host"0.0.0.0")
      port = Port.fromInt(config.server.port).getOrElse(port"8080")

      _ <- (config.metrics.port.flatMap(Port.fromInt), app.metricsApp).tupled.traverse_ { case (metricsPort, metricsApp) =>
        EmberServerBuilder.default[IO]
          .withHost(host)
          .withPort(metricsPort)
          .withHttpApp(metricsApp)
          // Not the default 30 seconds: a scraper keeps its connection open
          .withShutdownTimeout(1.second)
          .build
          .evalTap(_ => logger.info(s"Metrics served without sign-in on http://${config.server.host}:$metricsPort/metrics"))
      }

      // Released first: it stops accepting connections, then waits for open ones up to the timeout
      shutdownTimeout = config.production.shutdown.timeoutSeconds.seconds

      // Start server with graceful shutdown (WebSocket-capable app: /ws)
      server <- EmberServerBuilder.default[IO]
        .withHost(host)
        .withPort(port)
        .withHttpWebSocketApp(app.httpApp)
        .withShutdownTimeout(shutdownTimeout)
        .build
        .evalTap(_ => logger.info(s"Server started on http://${config.server.host}:${config.server.port}"))
        // In the background: a long run must not hold up the schedule and session cleanup
        .evalTap(_ => supervisor.supervise(runOnStartupIngestion(config, app.ingestionService)))
        .evalTap(_ => app.startBackgroundTasks(supervisor))
        .evalTap(_ => logger.info("Server ready. Press Ctrl+C to stop"))
      _ <- Resource.onFinalize(logger.info(s"Shutting down (waiting up to $shutdownTimeout for open connections)..."))
    } yield server
  }

  /**
   * The llm4s search index, with its tables (collections, principals) created or upgraded; the server
   * does not start without it. It shares `pool` (`PgSearchIndex.fromDataSource`), which closing the
   * index leaves to its owner.
   */
  private def createSearchIndex(config: AppConfig, pool: DataSource): Resource[IO, SearchIndex] = {
    def failed(reason: String) = new IllegalStateException(
      s"Cannot start: the search index and its permission tables could not be set up in the database: $reason. " +
        s"Check that the pgvector extension is installed (CREATE EXTENSION vector) and that the user '${config.database.effectiveUser}' " +
        "may create tables in the database's schema and owns the tables that are there"
    )
    Resource.make(
      IO.blocking(PgSearchIndex.fromDataSource(pool, config.database.tableName))
        .flatMap(result => IO.fromEither(result.left.map(e => failed(e.message))))
    )(index => IO.blocking(index.close()))
      .evalTap(index => IO.blocking(index.initializeSchema()).flatMap(result => IO.fromEither(result.left.map(e => failed(e.message)))))
  }

  /**
   * Run ingestion on startup if configured, on a server that works in the background. Never fails: a source that another replica is already
   * running is skipped, and a failed run is logged. A source that comes due meanwhile runs once more afterwards.
   */
  private def runOnStartupIngestion(config: AppConfig, ingestionService: IngestionService): IO[Unit] = {
    if (!config.server.role.works) {
      IO.unit
    } else if (config.ingestion.runOnStartup && config.ingestion.activeSources.isEmpty) {
      logger.warn("INGEST_ON_STARTUP / run-on-startup ignored: no ingestion sources are configured and enabled")
    } else if (config.ingestion.runOnStartup) {
      // Skipped (info log) when another replica is already running the sources
      IngestionScheduler.runLogged("startup", ingestionService.runAll(IngestionTrigger.Startup))
    } else {
      IO.unit
    }
  }
}

object RagboxServer {

  /** Command-line flag: apply the database migrations, then exit. */
  val MigrateOnlyFlag: String = "--migrate-only"

  private val banner: String =
    """
      |  ____      _    ____   _         ____
      | |  _ \    / \  / ___| (_)_ __   | __ )  _____  __
      | | |_) |  / _ \| |  _  | | '_ \  |  _ \ / _ \ \/ /
      | |  _ <  / ___ \ |_| | | | | | | | |_) | (_) >  <
      | |_| \_\/_/   \_\____| |_|_| |_| |____/ \___/_/\_\
      |
      | Powered by llm4s
      |""".stripMargin
}
