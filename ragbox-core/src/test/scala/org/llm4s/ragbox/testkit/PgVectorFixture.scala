package org.llm4s.ragbox.testkit

import cats.effect.{IO, Resource}
import com.dimafeng.testcontainers.GenericContainer
import com.dimafeng.testcontainers.scalatest.TestContainerForAll
import org.llm4s.rag.permissions.{CollectionConfig, CollectionPath, UserAuthorization}
import org.llm4s.rag.permissions.pg.PgSearchIndex
import com.zaxxer.hikari.HikariDataSource
import org.llm4s.ragbox.config.{ApiKeysConfig, AppConfig, DatabaseConfig, EmbeddingConfig, RuntimeConfigManager}
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.model.{DocumentUploadResponse, QueryResponse, SearchResponse}
import org.llm4s.ragbox.registry.PgCollectionConfigRegistry
import org.llm4s.ragbox.db.{ConnectionPool, Migrations}
import cats.effect.unsafe.implicits.global
import org.postgresql.ds.PGSimpleDataSource
import org.llm4s.ragbox.service.RAGService
import org.llm4s.llmconnect.spi.{ProviderDescriptor, ProviderRegistry}
import org.llm4s.security.Secret
import org.scalatest.Suite
import org.testcontainers.containers.wait.strategy.Wait

import java.sql.{Connection, DriverManager}
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import scala.concurrent.duration._
import scala.util.Using

/**
 * A pgvector PostgreSQL container shared by a suite, for integration tests against a real
 * database. Requires Docker.
 *
 * Each test should take its own database with [[freshDatabase]], so tests never see each
 * other's documents, collections or registry rows and can run in any order.
 *
 * {{{
 * class MySpec extends AnyFlatSpec with Matchers with PgVectorFixture {
 *   "x" should "y" in withContainers { pg =>
 *     val db = freshDatabase(pg)
 *     ragService(db).use { service => ... }.unsafeRunSync()
 *   }
 * }
 * }}}
 */
trait PgVectorFixture extends TestContainerForAll { self: Suite =>

  private val User = "ragbox"
  private val Password = "ragbox"

  override val containerDef: GenericContainer.Def[GenericContainer] = GenericContainer.Def(
    dockerImage = s"pgvector/pgvector:pg${PgVectorFixture.PgVersion}",
    exposedPorts = Seq(5432),
    env = Map(
      "POSTGRES_USER" -> User,
      "POSTGRES_PASSWORD" -> Password,
      "POSTGRES_DB" -> "postgres"
    ),
    // Postgres logs this line twice: once for the init-time server, once for the real one
    waitStrategy = Wait
      .forLogMessage(".*database system is ready to accept connections.*", 2)
      .withStartupTimeout(Duration.ofMinutes(2))
  )

  private val databaseCounter = new AtomicInteger(0)

  /**
   * Create a database in the container and return a config pointing at it. The database has
   * ragbox's schema, applied by the real Flyway migrations as `Main` applies them at startup,
   * unless `migrate` is false (an empty database, for migration tests).
   */
  def freshDatabase(container: GenericContainer, tableName: String = "vectors", migrate: Boolean = true): DatabaseConfig = {
    val host = container.container.getHost
    val port = container.container.getMappedPort(5432).intValue
    val name = s"test_${databaseCounter.incrementAndGet()}"
    // DriverManager only sees drivers its caller's class loader has loaded; a suite whose first
    // database access is this one would otherwise find no driver under a layered sbt class loader
    Class.forName("org.postgresql.Driver")
    Using.resource(DriverManager.getConnection(s"jdbc:postgresql://$host:$port/postgres", User, Password)) { conn =>
      Using.resource(conn.createStatement())(_.execute(s"CREATE DATABASE $name"))
    }
    val db = DatabaseConfig(
      host = host,
      port = port,
      database = name,
      user = User,
      password = Secret(Password),
      tableName = tableName,
      url = None
    )
    if (migrate) Migrations.migrate(dataSource(db)).unsafeRunSync()
    db
  }

  /** [[freshDatabase]] in the suite's container, for tests in `IO`. */
  def newDatabase: IO[DatabaseConfig] = IO.blocking(withContainers(freshDatabase(_)))

  /** A plain (unpooled) data source over `db`, e.g. for running migrations. */
  def dataSource(db: DatabaseConfig): DataSource = {
    val ds = new PGSimpleDataSource()
    ds.setURL(db.connectionString)
    ds.setUser(User)
    ds.setPassword(Password)
    ds
  }

  /** Open a JDBC connection to `db`, for assertions on what is actually stored. */
  def connect(db: DatabaseConfig): Resource[IO, Connection] =
    Resource.fromAutoCloseable(IO.blocking(DriverManager.getConnection(db.connectionString, User, Password)))

  /**
   * The application's connection pool over `db`, as `Main` creates it. Pass `maxPoolSize` to
   * test behaviour under a small pool.
   */
  def pool(db: DatabaseConfig, maxPoolSize: Int = DatabaseConfig.DefaultPoolSize, metrics: Option[AppMetrics] = None): Resource[IO, HikariDataSource] =
    ConnectionPool.create(
      db,
      Some(ConnectionPool.PoolConfig(
        maximumPoolSize = maxPoolSize,
        minimumIdle = math.min(1, maxPoolSize),
        connectionTimeoutMs = 10000
      )),
      metrics.map(_.poolTracker)
    )

  /**
   * An app config over `db` that embeds with [[FakeEmbeddings]]. With `llm`, answers come from
   * that [[FakeLLM]] (`fake/fake-model`); without one, no LLM is available.
   */
  def testConfig(db: DatabaseConfig, llm: Option[FakeLLM] = None): AppConfig = {
    val base = TestFixtures.testAppConfig
    base.copy(
      database = db,
      embedding = EmbeddingConfig(provider = "openai", model = FakeEmbeddings.Model, dimensions = Some(FakeEmbeddings.Dimensions)),
      llm = llm.fold(base.llm)(_ => base.llm.copy(model = s"${FakeLLM.Id.asString}/${FakeLLM.Model}")),
      apiKeys = ApiKeysConfig()
    )
  }

  /** The fake embedding provider's registry, with the fake LLM provider when there is one. */
  def registryFor(embeddings: FakeEmbeddings, llm: Option[FakeLLM]): ProviderRegistry =
    llm.fold(embeddings.registry)(l => embeddings.registry.withProvider(l.descriptor))

  /** llm4s's search index over `ds`, with its schema initialised, as `Main` creates it. */
  private def searchIndex(ds: DataSource, db: DatabaseConfig): Resource[IO, PgSearchIndex] =
    Resource.make(IO.blocking {
      val si = PgSearchIndex.fromDataSource(ds, db.tableName).fold(e => throw new IllegalStateException(e.message), identity)
      si.initializeSchema().fold(e => throw new IllegalStateException(e.message), identity)
      si
    })(si => IO.blocking(si.close()))

  /**
   * A RAGService over `db`, built the way `Main` builds one: a connection pool, a `PgSearchIndex`
   * over that pool with its schema initialised, then `RAGService.create`.
   *
   * Pass the same `embeddings` to several services to count embedding work across them.
   */
  def ragService(
    db: DatabaseConfig,
    embeddings: FakeEmbeddings = FakeEmbeddings(),
    llm: Option[FakeLLM] = None,
    configure: AppConfig => AppConfig = identity
  ): Resource[IO, RAGService] =
    for {
      ds <- pool(db, db.poolSize)
      config <- Resource.eval(RAGService.withIndexTable(configure(testConfig(db, llm)), ds))
      _ <- searchIndex(ds, config.database)
      service <- Resource.make(RAGService.create(config, ds, registryFor(embeddings, llm)))(_.close())
    } yield service

  /**
   * A RAGService wired as `Main` wires it: over a [[RuntimeConfigManager]] (runtime settings
   * restored from `db`) and a [[PgCollectionConfigRegistry]]. `provider` is an LLM provider of
   * llm4s's own to register, for `configure` to name.
   */
  def liveService(
    db: DatabaseConfig,
    embeddings: FakeEmbeddings = FakeEmbeddings(),
    llm: Option[FakeLLM] = None,
    configure: AppConfig => AppConfig = identity,
    metrics: Option[AppMetrics] = None,
    provider: Option[ProviderDescriptor] = None
  ): Resource[IO, LiveService] = {
    val registry = provider.foldLeft(registryFor(embeddings, llm))(_ withProvider _)
    for {
      ds <- pool(db, metrics = metrics)
      config <- Resource.eval(RAGService.withIndexTable(configure(testConfig(db, llm)), ds))
      runtime <- Resource.eval(RuntimeConfigManager(config, ds))
      collections <- Resource.eval(PgCollectionConfigRegistry(ds))
      _ <- searchIndex(ds, config.database)
      service <- Resource.make(
        RAGService.create(config, ds, registry, Some(runtime), Some(collections), metrics = metrics)
      )(_.close())
    } yield LiveService(service, runtime, collections, ds)
  }

  /** Index what waits as a server does, until nothing does. A source's run leaves its documents to this. */
  def finishWaiting(service: RAGService): IO[Unit] = service.indexWaiting(poll = 50.millis, pause = 50.millis).background.surround(
    (IO.sleep(20.millis) *> service.getDocumentRegistry.backlog()).iterateUntil(_.waiting == 0).timeout(30.seconds)
  ).void

  /** Create `paths` as public collections, for tests that are not about who may read them. */
  def createPublic(service: RAGService, paths: String*): IO[Unit] = IO.blocking(paths.foreach { path =>
    service.collections.ensureExists(CollectionConfig.publicLeaf(CollectionPath.unsafe(path))).fold(e => throw new IllegalStateException(e.message), identity)
  })

  /** Calls without a caller's permissions, for tests that are not about them: an administrator's, everywhere. */
  extension (service: RAGService) {

    /** Ingest into the (existing) collection the metadata names, or the default one. */
    def ingestDocument(content: String, documentId: String, metadata: Map[String, String] = Map.empty): IO[DocumentUploadResponse] =
      service.ingestWithPermissions(metadata.getOrElse("collection", RAGService.DefaultCollection), documentId, content, metadata)

    def search(query: String, topK: Option[Int]): IO[SearchResponse] =
      service.searchWithPermissions(query, UserAuthorization.Admin, "*", topK)

    def queryWithAnswer(
      question: String,
      topK: Option[Int],
      overrides: RAGService.SettingsOverride = RAGService.SettingsOverride.Empty
    ): IO[QueryResponse] =
      service.queryWithPermissionsAndAnswer(question, UserAuthorization.Admin, "*", topK, overrides)
  }
}

object PgVectorFixture {

  /** SQL: the schema of V9 (and V13, which adds to it) as V8 left it, with what is in the first index. */
  val UndoV9: String =
    """DROP TRIGGER wait_in_other_indexes ON document_registry; DROP FUNCTION wait_in_other_indexes();
      |ALTER TABLE index_documents DETACH PARTITION document_index; ALTER TABLE index_chunks DETACH PARTITION chunk_registry;
      |DROP TABLE index_documents, index_chunks;
      |ALTER TABLE document_index DROP COLUMN IF EXISTS from_run, DROP COLUMN IF EXISTS claimed_until;
      |ALTER TABLE document_index ADD CONSTRAINT document_index_index_id_fkey FOREIGN KEY (index_id) REFERENCES search_indexes(id);
      |ALTER TABLE chunk_registry DROP COLUMN index_id;
      |ALTER TABLE search_indexes DROP CONSTRAINT search_indexes_one_building, DROP COLUMN paused, DROP COLUMN state_since;""".stripMargin

  /** Major version of the test databases; CI also runs the integration specs on the oldest supported one. */
  val PgVersion: String = sys.env.getOrElse("TEST_PG_VERSION", "18")
}

/** A [[PgVectorFixture.liveService]]: the service and the runtime config it reads. */
final case class LiveService(
  service: RAGService,
  runtime: RuntimeConfigManager,
  collectionConfigs: PgCollectionConfigRegistry,
  dataSource: HikariDataSource
)
