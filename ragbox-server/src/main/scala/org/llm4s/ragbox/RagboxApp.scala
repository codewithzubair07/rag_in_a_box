package org.llm4s.ragbox

import cats.data.{Kleisli, OptionT}
import cats.effect.{IO, Resource}
import cats.effect.std.Supervisor
import cats.syntax.all._
import com.zaxxer.hikari.HikariDataSource
import fs2.io.net.Network
import org.http4s.{AuthedRequest, AuthedRoutes, HttpApp, HttpRoutes}
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.server.middleware.CORS
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.ragbox.api.GroupLookup
import org.llm4s.ragbox.auth._
import org.llm4s.ragbox.config.{AppConfig, AuthMode, RuntimeConfigManager, ServerRole}
import org.llm4s.ragbox.ingestion.{IngestionEvent, IngestionEvents, IngestionHistory, IngestionLock, IngestionScheduler, IngestionSchedules, IngestionService, PgIngestionSchedules}
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.middleware.{Authenticator, HttpMetrics, RateLimitMiddleware, RequestLogger, RequestSizeMiddleware}
import org.llm4s.ragbox.model.ExtensionInfo
import org.llm4s.ragbox.registry.{ChatSessionRegistry, ExperimentRegistry, PgCollectionConfigRegistry, QueryLogRegistry}
import org.llm4s.ragbox.routes._
import org.llm4s.ragbox.routes.WebSocketRoutes.BroadcastHub
import org.llm4s.ragbox.service.{ChunkingService, ExperimentService, RAGService, SuggestionService}
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger

import scala.concurrent.duration._

/**
 * The application's components and its HTTP stack, separated from [[RagboxServer]] so tests can build
 * exactly the app the server runs (same routes, same middleware, same authenticator) over a
 * test database.
 *
 * {{{
 * RagboxApp.resource(config, pool, ragService).use { app =>
 *   val http = app.httpApp(wsb)  // what the server serves
 *   ...
 * }
 * }}}
 */
final class RagboxApp private (
  val config: AppConfig,
  val ragService: RAGService,
  val authService: AuthService,
  val userRegistry: UserRegistry,
  val tokenRegistry: AccessTokenRegistry,
  val ingestionService: IngestionService,
  val hub: BroadcastHub,
  val oidc: Option[RagboxApp.Oidc],
  val metrics: Option[AppMetrics],
  queryLogRegistry: QueryLogRegistry,
  ingestionHistory: IngestionHistory,
  ingestionSchedules: IngestionSchedules,
  routes: RagboxApp.Routes,
  limiters: RateLimitMiddleware.Limiters,
  logger: Logger[IO]
) {

  private val role: ServerRole = config.server.role

  private val httpLogger: Logger[IO] = Slf4jLogger.getLoggerFromName[IO]("org.llm4s.ragbox.http")

  val authenticator: Authenticator =
    Authenticator(config.security, authService, userRegistry, tokenRegistry, oidc.map(_.service), metrics)

  /**
   * The complete HTTP app: public routes, then every other route behind the [[authenticator]].
   * Errors any route raises are turned into responses by [[ErrorHandling]].
   * Outside the authenticator, from the inside out: rate limits (so failed authentication is
   * limited too), the request-size limit, CORS, request logging (credentials redacted), the
   * removal of untrusted identity headers and, when enabled, request metrics.
   */
  def httpApp(wsb: WebSocketBuilder2[IO]): HttpApp[IO] = {
    // Errors raised by any route (or the authenticator) become ErrorResponses here
    val all: HttpRoutes[IO] = ErrorHandling(
      routes.public <+> authenticator(Authz.tokenAllowlist(
        // First, as /ws needs no groups and `authed` looks them up for whatever reaches it
        if (role.servesApi) WebSocketRoutes.routes(wsb, hub, config.production.cors, authenticator.authenticate) <+> routes.authed
        else routes.authed
      ))
    )

    val limited = RequestSizeMiddleware(RequestSizeMiddleware.Config(
      maxBodySize = config.production.requestSize.maxBodySizeBytes,
      enabled = config.production.requestSize.enabled
    ))(
      RateLimitMiddleware(RateLimitMiddleware.Config.from(config.production.rateLimit), limiters)(all)
    ).orNotFound

    // Same-origin only unless origins are configured: then CORS headers for those origins only
    val cors = config.production.cors
    val withCors =
      if (cors.isDenyAll) limited
      else if (cors.isAllowAll) CORS.policy.withAllowOriginAll(limited)
      else CORS.policy.withAllowOriginHostCi(origin => cors.allows(origin.toString))(limited)

    // Identity headers only count in trusted-proxy mode; otherwise nothing downstream sees them
    val app = Authenticator.stripIdentityHeaders(config.security.auth.trustedProxyHeaders)(
      RequestLogger(httpLogger)(withCors)
    )
    metrics.fold(app)(HttpMetrics(_)(app))
  }

  /** What the metrics port (`METRICS_PORT`) serves: `GET /metrics`, without sign-in, and nothing else. */
  def metricsApp: Option[HttpApp[IO]] = metrics.map(MetricsRoutes.routes(_).orNotFound)

  /**
   * Background work. A server that works (see [[ServerRole]]) runs the ingestion schedule and indexes what waits. Every
   * server cleans up, as that is cheap and must not depend on a worker: expired OAuth sessions and states, old ingestion
   * runs and, when a retention age is configured, old query log entries. Every server also reads what its metrics need.
   * Runs until `supervisor` is released. (The rate limiters bound and expire their own entries.)
   */
  def startBackgroundTasks(supervisor: Supervisor[IO]): IO[Unit] = {
    // Also without a schedule: a run can be asked for, and a schedule set, through the API
    val startScheduler =
      if (config.ingestion.activeSources.nonEmpty) IngestionScheduler(ingestionService, ingestionSchedules, config.ingestion).start(supervisor)
      else config.ingestion.schedule.traverse_(s =>
        logger.warn(s"Ingestion schedule ($s) ignored: no ingestion sources are configured and enabled"))

    val sessionCleanup = oidc.traverse_ { o =>
      val interval = math.max(60, o.config.stateTtl).seconds
      val loop = (IO.sleep(interval) *>
        o.sessions.cleanupExpired()
          .flatMap(n => logger.debug(s"Removed $n expired OAuth sessions/states"))
          .handleErrorWith(e => logger.warn(s"OAuth session cleanup failed: ${e.getMessage}"))).foreverM
      supervisor.supervise(loop).void *> logger.info(s"OAuth session cleanup started (interval: $interval)")
    }

    val queryLogCleanup = config.queryLog.retentionDays.traverse_ { days =>
      supervisor.supervise(RagboxApp.deleteDaily(queryLogRegistry.deleteOlderThan(days), days, logger)).void *>
        logger.info(s"Query log entries older than $days day(s) are deleted daily")
    }

    val historyDays = config.ingestion.historyRetentionDays
    val historyCleanup = supervisor.supervise(
      RagboxApp.deleteDaily(ingestionHistory.deleteOlderThan(historyDays), historyDays, logger, "ingestion history entries")
    )

    val work =
      if (role.works) startScheduler *> supervisor.supervise(ragService.indexWaiting())
      else logger.info("This server has the role api: documents that wait and scheduled ingestion need a server with the role worker or all") *>
        supervisor.supervise(ragService.followActiveIndex())

    work *> sessionCleanup *> queryLogCleanup *> historyCleanup *>
      metrics.traverse_(m => supervisor.supervise(m.refreshPeriodically(ragService)) *>
        supervisor.supervise((ingestionService.refreshMetrics *> IO.sleep(AppMetrics.RefreshInterval)).foreverM))
  }
}

object RagboxApp {

  /** Run `delete` now, so servers restarted daily clean up too, and then every day, whether or not it fails. */
  private[ragbox] def deleteDaily(delete: IO[Int], days: Int, logger: Logger[IO], what: String = "query log entries"): IO[Nothing] =
    (delete
      .flatMap(n => IO.whenA(n > 0)(logger.info(s"Deleted $n $what older than $days day(s)")))
      .handleErrorWith(e => logger.error(e)(s"Deleting old $what failed; trying again in a day")) *>
      IO.sleep(1.day)).foreverM

  /**
   * Name the access tokens that have both the admin scope and a collection list. They can no longer
   * be created, but those from earlier versions keep working, and their list hardly limits them.
   */
  private def warnOfRestrictedAdmins(tokenRegistry: AccessTokenRegistry, logger: Logger[IO]): IO[Unit] =
    tokenRegistry.list().map(_.filter(t => t.scopes.contains(TokenScope.Admin) && t.collections.isDefined)).flatMap { tokens =>
      IO.whenA(tokens.nonEmpty)(logger.warn(
        "Access tokens with both the admin scope and a collection list are administrators, whom the list does not " +
          "limit outside search, query and chat. Replace them with tokens that have one or the other, and revoke them: " +
          tokens.map(t => s"'${t.name}' (${t.id})").mkString(", ")
      ))
    }

  /** OAuth/OIDC components, present in oauth mode. */
  final case class Oidc(config: OAuthConfig, service: OidcService[IO], sessions: SessionRegistry[IO])

  private final case class Routes(public: HttpRoutes[IO], authed: AuthedRoutes[Principal, IO])

  /** `routes`, given a principal that has the groups `lookup` finds as well. If it fails, the request is refused. */
  private def withGroups(lookup: GroupLookup)(routes: AuthedRoutes[Principal, IO]): AuthedRoutes[Principal, IO] =
    Kleisli { (ar: AuthedRequest[IO, Principal]) =>
      OptionT.liftF(PermissionContext.withGroups(ar.context, lookup)).flatMap(principal => routes(ar.copy(context = principal)))
    }

  // Not the default sockets, as in RagboxServer: an answer that arrives can wait unnoticed there, and with it the sign-in
  // (typelevel/cats-effect#4628)
  private[ragbox] val defaultOidcHttpClient: Resource[IO, Client[IO]] =
    EmberClientBuilder.default[IO](using IO.asyncForIO, Network.forAsync[IO]).build

  /**
   * Build the application's registries and services over `pool` and `ragService`.
   *
   * @param oidcHttpClient HTTP client for the OIDC token endpoint (oauth mode); defaults to an
   *                       Ember client
   * @param runtimeConfigManager the runtime settings `ragService` reads (created when not given)
   * @param collectionConfigRegistry the collection chunking configs `ragService` reads (created when not given)
   * @param metrics the metrics `ragService` reports to (created when not given, if metrics are enabled)
   * @param groupLookup groups from outside the sign-in, added to every user's
   * @param extensions what was found beside the server, to show to administrators
   */
  def resource(
    config: AppConfig,
    pool: HikariDataSource,
    ragService: RAGService,
    oidcHttpClient: Resource[IO, Client[IO]] = defaultOidcHttpClient,
    runtimeConfigManager: Option[RuntimeConfigManager] = None,
    collectionConfigRegistry: Option[PgCollectionConfigRegistry] = None,
    metrics: Option[AppMetrics] = None,
    groupLookup: Option[GroupLookup] = None,
    extensions: Seq[ExtensionInfo] = Nil
  ): Resource[IO, RagboxApp] =
    for {
      logger <- Resource.eval(Slf4jLogger.create[IO])
      // The ones ragService reads, when the caller built it with them (as RagboxServer does); otherwise new
      runtimeConfigManager <- runtimeConfigManager.fold(
        Resource.eval(RuntimeConfigManager(config, pool))
      )(Resource.pure(_))
      // Pick up settings changed through other replicas
      _ <- runtimeConfigManager.refreshPeriodically()
      collectionConfigRegistry <- collectionConfigRegistry.fold(
        Resource.eval(PgCollectionConfigRegistry(pool))
      )(Resource.pure(_))
      queryLogRegistry <- Resource.eval(QueryLogRegistry(pool))
      userRegistry <- Resource.eval(UserRegistry(pool))
      tokenRegistry <- Resource.eval(AccessTokenRegistry(pool))
      _ <- Resource.eval(warnOfRestrictedAdmins(tokenRegistry, logger))
      authService <- Resource.eval(AuthService(userRegistry, config.security.auth))
      hub <- Resource.eval(BroadcastHub.create)
      appMetrics = metrics.orElse(Option.when(config.metrics.enabled)(new AppMetrics))
      ingestionHistory = new IngestionHistory(pool)
      ingestionSchedules = new PgIngestionSchedules(pool)
      ingestionEvents = IngestionEvents.forDatabase(pool, config.database)
      broadcast = broadcastIngestion(hub, ragService)
      // For this server's WebSocket clients: a worker has none
      _ <- if (config.server.role.servesApi) ingestionEvents.listen(broadcast) else Resource.unit[IO]
      // Runs are coordinated with other replicas through advisory locks on dedicated connections
      ingestionService = IngestionService(
        ragService, config.ingestion, event => broadcast(event).guarantee(ingestionEvents.publish(event)), IngestionLock.forDatabase(config.database), appMetrics, Some(ingestionHistory),
        Some(ingestionSchedules)
      )
      _ <- Resource.eval(ingestionService.registerSchedules)
      chunkingService = ChunkingService(config, runtimeConfigManager)
      suggestionService = SuggestionService(queryLogRegistry, config, runtimeConfigManager, ragService.indexInfo)
      experimentRegistry <- Resource.eval(ExperimentRegistry(pool))
      experimentService = ExperimentService(experimentRegistry, pool)
      chatSessionRegistry <- Resource.eval(ChatSessionRegistry(pool))
      oidc <- oidcComponents(config, pool, oidcHttpClient)
      limiters <- Resource.eval(RateLimitMiddleware.createLimiters(RateLimitMiddleware.Config.from(config.production.rateLimit)))
    } yield {
      // A worker has only what operations need: health and metrics
      def ofApi[A](routes: => Seq[A]): Seq[A] = if (config.server.role.servesApi) routes else Nil

      val public: HttpRoutes[IO] = (Seq(HealthRoutes.routes(ragService)) ++ ofApi(Seq(
        Some(AuthRoutes.publicRoutes(authService, config.security)),
        oidc.map(o => OAuthRoutes(o.service, o.config.session, o.config.stateTtl).routes),
        Some(StaticRoutes.routes)
      ).flatten) ++ appMetrics.filterNot(_ => config.metrics.requireAuth).map(MetricsRoutes.routes)
      ).reduce(_ <+> _)

      // Order matters where paths overlap (e.g. /collections/...): same order as before
      val authed = (ofApi(Seq(
        DocumentRoutes.routes(ragService, config.ingestion.sources.map(_.name).toSet),
        QueryRoutes.routes(ragService, queryLogRegistry, Some(config), Some(experimentService)),
        ConfigRoutes.routes(ragService),
        IngestionRoutes.routes(ingestionService),
        VisibilityRoutes.routes(ragService, extensions),
        IndexRoutes.routes(ragService),
        ChunkingRoutes.routes(chunkingService),
        RuntimeConfigRoutes.routes(runtimeConfigManager),
        CollectionConfigRoutes.routes(collectionConfigRegistry, ragService.getDocumentRegistry, runtimeConfigManager, Access.of(ragService, _)),
        AnalyticsRoutes.routes(queryLogRegistry),
        SuggestionRoutes.routes(suggestionService),
        ExperimentRoutes.routes(experimentService),
        ChatRoutes.routes(chatSessionRegistry, ragService, queryLogRegistry, Some(config)),
        AuthRoutes.routes(authService, userRegistry),
        TokenRoutes.routes(tokenRegistry),
        PrincipalRoutes.routes(ragService.principals),
        CollectionPermissionRoutes.routes(ragService.collections, ragService.principals, ragService.getDocumentRegistry.countByCollection, ragService.clearLeftovers)
      )) ++ appMetrics.filter(_ => config.metrics.requireAuth).map(MetricsRoutes.authedRoutes)
      ).foldLeft(AuthedRoutes.empty[Principal, IO])(_ <+> _)

      new RagboxApp(
        config, ragService, authService, userRegistry, tokenRegistry, ingestionService, hub, oidc, appMetrics,
        queryLogRegistry, ingestionHistory, ingestionSchedules, Routes(public, groupLookup.fold(authed)(withGroups(_)(authed))), limiters, logger
      )
    }

  /** Publish ingestion progress, and fresh stats when a run ends, to the administrators' WebSocket clients on this server. */
  private def broadcastIngestion(hub: BroadcastHub, ragService: RAGService)(event: IngestionEvent): IO[Unit] =
    hub.broadcastToAdmins(WebSocketRoutes.ingestionProgress(event)) *>
      // Every server does this for each run, so only count if somebody is there to see it
      hub.hasAdmins.map(_ && event.status != "running").ifM(ragService.getStats.flatMap { stats =>
        hub.broadcastToAdmins(WebSocketRoutes.statsUpdate(stats.documentCount, stats.chunkCount, stats.collections.size))
      }, IO.unit)

  /** In oauth mode: session registry, token validator, claim mapper and OIDC service. */
  private def oidcComponents(
    config: AppConfig,
    pool: HikariDataSource,
    httpClient: Resource[IO, Client[IO]]
  ): Resource[IO, Option[Oidc]] =
    (config.security.auth.mode, config.security.auth.oauth) match {
      case (AuthMode.OAuth, Some(oauth)) =>
        for {
          client <- httpClient
          sessions <- Resource.eval(PgSessionRegistry.create(pool, oauth.stateTtl))
          validator <- Resource.eval(OidcTokenValidatorImpl.create(oauth.provider, oauth.claimMapping))
          claimMapper <- Resource.eval(ClaimMapperImpl.create(oauth.claimMapping))
          service <- Resource.eval(OidcServiceImpl.create(oauth, client, validator, sessions, claimMapper))
        } yield Some(Oidc(oauth, service, sessions))
      case _ => Resource.pure(None)
    }
}
