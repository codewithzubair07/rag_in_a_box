package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.ragbox.config.{ApiKeysConfig, AppConfig, ChunkingSettings, DatabaseConfig, EmbeddingConfig}
import org.llm4s.ragbox.db.Migrations
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.model.{IndexInfo, RuntimeConfigUpdateRequest}
import org.llm4s.ragbox.service.{ActiveIndex, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, LogCapture, PgVectorFixture}
import org.llm4s.ragbox.testkit.FakeEmbeddings.{LongDimensions, LongModel, Model, OtherModel}
import org.llm4s.security.Secret
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._
import scala.util.Using

/** The index keeps to the settings it was built with, whatever is configured (issue #183). */
class IndexRecordSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val texts = Map(
    "solar" -> "Photovoltaic solar panels convert sunlight into power for rooftops.",
    "bread" -> "Sourdough bread needs flour, water, salt and patience.",
    "chess" -> "A chess opening controls the centre of the board early."
  )
  private val question = "sourdough bread with flour"

  private def execute(db: DatabaseConfig, sql: String): IO[Unit] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void)

  private def rows(db: DatabaseConfig, sql: String): IO[List[String]] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      val rs = stmt.executeQuery(sql)
      Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
    }))

  // Searches by meaning only, so that keywords do not hide a question embedded with another model
  private def model(name: String, provider: String = "openai", dimensions: Option[Int] = None, fusion: String = "vector_only")(config: AppConfig): AppConfig =
    config.copy(
      embedding = EmbeddingConfig(provider, name, dimensions),
      rag = config.rag.copy(search = config.rag.search.copy(fusionStrategy = fusion))
    )

  private def server[A](db: DatabaseConfig, configure: AppConfig => AppConfig = model(Model), embeddings: FakeEmbeddings = FakeEmbeddings())(use: RAGService => IO[A]): IO[A] =
    ragService(db, embeddings, configure = configure).use(use)

  private def ingest(service: RAGService, prefix: String = ""): IO[Unit] =
    texts.toList.traverse_ { case (id, text) => service.ingestDocument(text, prefix + id) }

  private def info(service: RAGService): IO[IndexInfo] = service.indexInfo.map(_.get)

  /** Every vector is what `model` makes of its text. */
  private def expectVectorsOf(db: DatabaseConfig, model: String, count: Int): IO[Assertion] =
    rows(db, s"SELECT content || '|' || embedding::text FROM ${db.tableName}").map { found =>
      found should have size count
      found.foreach { row =>
        val (content, vector) = row.splitAt(row.lastIndexOf('|'))
        val expected = FakeEmbeddings.vectorFor(content, model)
        val actual = vector.drop(1).stripPrefix("[").stripSuffix("]").split(',').map(_.toDouble).toSeq
        withClue(s"'$content': ")(actual.size shouldBe expected.size)
        actual.zip(expected).foreach { case (a, e) => a shouldBe e +- 1e-4 }
      }
      succeed
    }

  /** The search is by the vectors, and right: the scores are those of the index's model. */
  private def expectFound(service: RAGService, model: String): IO[Assertion] = service.search(question, Some(10)).map { found =>
    val expected = FakeEmbeddings.vectorFor(question, model).zip(FakeEmbeddings.vectorFor(texts("bread"), model)).map(_ * _).sum
    found.keywordOnly shouldBe false
    found.results.head.content shouldBe texts("bread")
    found.results.head.score shouldBe expected +- 1e-4
  }

  private def finishWaiting(db: DatabaseConfig, service: RAGService): IO[Unit] =
    execute(db, "UPDATE document_index SET next_attempt_at = now() WHERE waiting_since IS NOT NULL") *>
      service.indexWaiting(poll = 50.millis, pause = 50.millis).background.surround(
        (IO.sleep(20.millis) *> service.getDocumentRegistry.backlog()).iterateUntil(_.waiting == 0).timeout(30.seconds)
      ).void

  private def recorded(db: DatabaseConfig): IO[String] =
    rows(db, "SELECT concat_ws(' ', embedding_provider, embedding_model, embedding_dimensions) FROM search_indexes").map(_.mkString(", "))

  // ------------------------------------------------------------ another embedding model

  for (other <- Seq(OtherModel, LongModel))
    s"A server configured with another model ($other)" should "go on with the index's, and say so, until the first is configured again" in withContainers { pg =>
      val db = freshDatabase(pg)
      (for {
        _ <- server(db)(ingest(_))
        logged <- LogCapture.of(classOf[ActiveIndex]).use(log => server(db, model(other)) { service =>
          for {
            _ <- expectFound(service, Model)
            _ <- ingest(service, "new-")
            _ <- expectVectorsOf(db, Model, 6)
            _ <- expectFound(service, Model)
            ready <- service.readinessCheck
            shown <- service.getDetailedConfig.map(_.index.get)
            metrics = new AppMetrics
            scraped <- metrics.refresh(service) *> metrics.scrape
          } yield {
            ready.ready shouldBe true
            (shown.embeddingModel, shown.embeddingDimensions, shown.embeddingMatches, shown.chunkingMatches) shouldBe (Some(Model), Some(64), false, true)
            shown.warnings.mkString should (include(s"built with openai/$Model (64 dimensions)") and include(s"openai/$other") and include("POST /api/v1/index/rebuild"))
            scraped should include("ragbox_index_matches_configuration{setting=\"embedding\"} 0.0")
            scraped should include("ragbox_index_matches_configuration{setting=\"chunking\"} 1.0")
          }
        } *> log.messages)
        _ <- IO(logged.count(m => m.contains("not with the configured") && m.contains(other)) shouldBe 1)
        _ <- server(db)(service => (info(service).map(i => (i.embeddingMatches, i.warnings) shouldBe (true, Nil)), expectFound(service, Model)).tupled)
        record <- recorded(db)
      } yield record shouldBe s"openai/$Model 64".replace('/', ' ')).unsafeRunSync()
    }

  "Two servers with different settings" should "never put vectors of two models into the index" in withContainers { pg =>
    (1 to 5).toList.traverse_ { round =>
      val db = freshDatabase(pg)
      val servers = List(Model, if (round % 2 == 0) OtherModel else LongModel)
      // llm4s's tables exist: two servers that create them at once can make each other fail for some seconds
      server(db)(_.rag) *> ragService(db, configure = model(servers.head)).both(ragService(db, configure = model(servers.last))).use { case (first, second) =>
        for {
          _ <- (ingest(first, "first-"), ingest(second, "second-")).parTupled
          used <- info(first).map(_.embeddingModel.get)
          _ <- expectVectorsOf(db, used, 6)
          _ <- List(first, second).traverse_(expectFound(_, used))
          matching <- List(first, second).traverse(info(_).map(_.embeddingMatches))
        } yield matching shouldBe servers.map(_ == used)
      }
    }.unsafeRunSync()
  }

  "A running server" should "follow one that starts with another model while the index is empty" in withContainers { pg =>
    val db = freshDatabase(pg)
    ragService(db, configure = model(Model)).use { running =>
      for {
        _ <- running.rag
        _ <- server(db, model(LongModel))(_ => IO.unit)
        _ <- ingest(running)
        _ <- expectVectorsOf(db, LongModel, 3)
        _ <- expectFound(running, LongModel)
      } yield succeed
    }.unsafeRunSync()
  }

  "An index whose model has lost its key" should "be searched by keywords, and let documents wait until the key is back" in withContainers { pg =>
    val db = freshDatabase(pg)
    def withKey(config: AppConfig) = model(OtherModel, "keyed", fusion = "rrf")(config).copy(apiKeys = ApiKeysConfig.of("keyed" -> Some(Secret("very-secret"))))
    (for {
      _ <- server(db, withKey)(ingest(_))
      logged <- LogCapture.of(classOf[ActiveIndex]).use(log => server(db, model(Model, fusion = "rrf")) { service =>
        for {
          ready <- service.readinessCheck
          found <- service.search("sourdough", None)
          added <- service.ingestDocument("Rye bread rises slowly.", "rye")
          waits <- service.getDocumentRegistry.get("rye")
          _ <- service.deleteDocument("chess")
          warnings <- info(service).map(_.warnings.mkString)
          _ <- expectVectorsOf(db, OtherModel, 2)
        } yield {
          ready.ready shouldBe true
          (found.keywordOnly, found.results.map(_.content)) shouldBe (true, Seq(texts("bread")))
          added.indexed shouldBe false
          Seq(waits.flatMap(_.indexingError).mkString, warnings).foreach(_ should (include("KEYED_API_KEY") and include(s"keyed/$OtherModel")))
          warnings should include("keywords only")
        }
      } *> log.messages)
      _ <- IO(logged.mkString should (include("KEYED_API_KEY") and not include "very-secret"))
      _ <- server(db, withKey)(finishWaiting(db, _))
      _ <- expectVectorsOf(db, OtherModel, 3)
      columns <- rows(db, "SELECT s::text FROM search_indexes s")
    } yield columns.mkString should not include "secret").unsafeRunSync()
  }

  // ------------------------------------------------------------ the provider's address

  private val Gateway = "https://gateway.internal:8443/v1"
  private def at(url: String)(config: AppConfig): AppConfig = config.copy(embedding = config.embedding.copy(baseUrl = Some(url)))
  private def withKey(config: AppConfig): AppConfig = config.copy(apiKeys = ApiKeysConfig.of("keyed" -> Some(Secret("very-secret"))))
  private def address(db: DatabaseConfig): IO[String] =
    rows(db, "SELECT concat_ws(' ', embedding_provider, embedding_model, embedding_base_url, embedding_base_url_usable) FROM search_indexes").map(_.mkString)

  /** Start with this, search and send a document. Returns where texts were sent, the search, and the warnings. */
  private def used(db: DatabaseConfig, configure: AppConfig => AppConfig, id: String = "rye", during: IO[Unit] = IO.unit) = {
    val embeddings = FakeEmbeddings()
    server(db, configure, embeddings) { service =>
      for {
        _ <- during
        found <- service.search("sourdough", None)
        added <- service.ingestDocument(s"Rye bread rises slowly, says $id.", id)
        shown <- info(service)
        metrics = new AppMetrics
        scraped <- metrics.refresh(service) *> metrics.scrape
        _ <- IO(scraped should (include("ragbox_index_matches_configuration{") and not include "gateway" and not include "elsewhere"))
      } yield (embeddings.sentTo.keySet.toSet, found.keywordOnly, added.indexed, shown)
    }
  }

  "The provider of an index" should "be called at the address the index was built with, once another provider is configured" in withContainers { pg =>
    val db = freshDatabase(pg)
    val old = model(Model, "keyed", fusion = "rrf") andThen at(Gateway) andThen withKey
    // An address of its own, which is not the old provider's
    val other = model(OtherModel, fusion = "rrf") andThen at("https://elsewhere.example")
    (for {
      _ <- server(db, old)(ingest(_))
      (sent, keywordOnly, indexed, shown) <- used(db, other andThen withKey)
      _ <- IO {
        sent shouldBe Set("keyed" -> Gateway)
        (keywordOnly, indexed, shown.embeddingBaseUrl, shown.embeddingBaseUrlUsable) shouldBe (false, true, Some(Gateway), true)
        shown.warnings.mkString should include(
          s"Questions and new documents are STILL SENT to keyed at $Gateway. To stop that at once, remove KEYED_API_KEY and restart, or run in the database: ${ActiveIndex.StopOldProvider}. Searches then use keywords only"
        )
      }
      // Without its key
      (sent, keywordOnly, indexed, shown) <- used(db, other, "no-key")
      _ <- IO((sent, keywordOnly, indexed) shouldBe (Set.empty, true, false))
      _ <- IO(shown.warnings.mkString should not include "STILL SENT")
      // With a key it shares, or without needing one: at once, in a server that runs
      (sent, keywordOnly, indexed, shown) <- used(db, other andThen withKey, "stopped", during = execute(db, ActiveIndex.StopOldProvider))
      _ <- IO((sent, keywordOnly, indexed) shouldBe (Set.empty, true, false))
      _ <- IO(shown.warnings.mkString should (include("an administrator stopped its use") and not include "STILL SENT"))
      // It holds for later starts, until the provider is configured again
      (sent, _, _, _) <- used(db, other andThen withKey, "stopped-2")
      _ <- IO(sent shouldBe Set.empty)
      _ <- server(db, old)(finishWaiting(db, _))
      _ <- expectVectorsOf(db, Model, 7)
    } yield succeed).unsafeRunSync()
  }

  it should "be named with its default address, and without a key to remove if it needs none" in withContainers { pg =>
    val db = freshDatabase(pg)
    (server(db)(ingest(_)) *> used(db, model(Model, "keyed") andThen at("https://elsewhere.example") andThen withKey)).map { case (sent, _, _, shown) =>
      sent shouldBe Set("openai" -> FakeEmbeddings.DefaultUrl)
      shown.warnings.mkString should include(s"STILL SENT to openai at ${FakeEmbeddings.DefaultUrl}. To stop that at once, run in the database:")
    }.unsafeRunSync()
  }

  it should "be called at the configured address while it is the configured one, which is then recorded" in withContainers { pg =>
    val db = freshDatabase(pg)
    val moved = "http://ollama_server:11434"
    (for {
      _ <- server(db, model(Model) andThen at(Gateway))(ingest(_))
      _ <- address(db).map(_ shouldBe s"openai $Model $Gateway t")
      (sent, _, _, shown) <- used(db, model(Model) andThen at(moved))
      _ <- IO((sent, shown.warnings) shouldBe (Set("openai" -> moved), Nil))
      _ <- address(db).map(_ shouldBe s"openai $Model $moved t")
      // Another model of it
      (sent, _, _, shown) <- used(db, model(OtherModel) andThen at(Gateway), "other-model")
      _ <- IO(sent shouldBe Set("openai" -> Gateway))
      _ <- IO(shown.warnings.mkString should (include("not used until") and not include "STILL SENT"))
      _ <- address(db).map(_ shouldBe s"openai $Model $Gateway t")
      _ <- server(db, model(Model))(_ => IO.unit) *> address(db).map(_ shouldBe s"openai $Model t")
    } yield succeed).unsafeRunSync()
  }

  for (secret <- Seq("https://user:s3cret/x@gateway.internal/v1", "https://gateway.internal/v1?key=s3cret", "https://gateway.internal/v1#s3cret"))
    it should s"not be called any more if its address had a secret in it (${secret.replace("s3cret", "...")})" in withContainers { pg =>
      val db = freshDatabase(pg)
      LogCapture.of(classOf[ActiveIndex]).use { log =>
        for {
          (sent, _, _, shown) <- used(db, model(Model, fusion = "rrf") andThen at(secret))
          _ <- IO((sent, shown.embeddingBaseUrl, shown.embeddingBaseUrlUsable, shown.warnings) shouldBe (Set("openai" -> secret), None, false, Nil))
          (sent, keywordOnly, indexed, later) <- used(db, model(OtherModel, "keyed", fusion = "rrf") andThen withKey, "later")
          _ <- IO((sent, keywordOnly, indexed) shouldBe (Set.empty, true, false))
          _ <- IO(later.warnings.mkString should include("its address had a login, a query or a fragment and so was not recorded"))
          stored <- rows(db, "SELECT s::text FROM search_indexes s UNION ALL SELECT i::text FROM document_index i")
          logged <- log.messages
        } yield (stored ++ logged ++ Seq(shown, later).map(_.toString)).mkString should not include "s3cret"
      }.unsafeRunSync()
    }

  // ------------------------------------------------------------ an empty index

  "An empty index" should "follow the configuration, also to other dimensions, at first and after all documents were deleted" in withContainers { pg =>
    val db = freshDatabase(pg)
    val hnsw = rows(db, s"SELECT indexdef FROM pg_indexes WHERE tablename = '${db.tableName}' AND indexdef LIKE '%hnsw%'").map(_.mkString)
    (for {
      _ <- server(db)(_ => IO.unit)
      _ <- server(db, model(LongModel))(service => ingest(service) *> expectFound(service, LongModel) *> info(service).map(_.warnings shouldBe Nil))
      _ <- expectVectorsOf(db, LongModel, 3)
      _ <- hnsw.map(_ should include(s"vector($LongDimensions)"))
      _ <- server(db, model(OtherModel))(service => service.clearAll *> info(service).map(_.embeddingModel shouldBe Some(LongModel)))
      _ <- server(db, model(OtherModel))(service => ingest(service) *> expectFound(service, OtherModel) *> info(service).map(_.warnings shouldBe Nil))
      _ <- expectVectorsOf(db, OtherModel, 3)
    } yield succeed).unsafeRunSync()
  }

  it should "follow it while documents wait that the wrong model could not embed" in withContainers { pg =>
    val db = freshDatabase(pg)
    val wrong = FakeEmbeddings()
    wrong.failing = true
    (server(db, model(LongModel), wrong)(ingest(_)) *>
      server(db, model(OtherModel))(service => finishWaiting(db, service) *> expectFound(service, OtherModel)) *>
      expectVectorsOf(db, OtherModel, 3)).unsafeRunSync()
  }

  it should "take no vectors of another length than configured" in withContainers { pg =>
    val db = freshDatabase(pg)
    (server(db, model("unknown-model", dimensions = Some(32))) { service =>
      ingest(service) *> service.getDocumentRegistry.get("bread").map(_.flatMap(_.indexingError).mkString should include("EMBEDDING_DIMENSIONS"))
    } *> server(db, model("unknown-model", dimensions = Some(64)))(finishWaiting(db, _)) *> expectVectorsOf(db, "unknown-model", 3)).unsafeRunSync()
  }

  // ------------------------------------------------------------ other chunking

  "Another default chunking" should "be used for new documents, and be reported if there are older ones" in withContainers { pg =>
    val db = freshDatabase(pg)
    val long = "Rye bread with flour and sourdough. " * 30
    def chunks = rows(db, "SELECT document_id || ' ' || count(*) FROM chunk_registry GROUP BY document_id ORDER BY 1")
    def simple(config: AppConfig) = config.copy(rag = config.rag.copy(chunking = ChunkingSettings("simple", 200, 0)))
    def expectOutdated(service: RAGService) = info(service).map { i =>
      (i.embeddingMatches, i.chunkingMatches, i.chunkSize) shouldBe (true, false, Some(500))
      i.warnings.mkString should (include("size 500") and include("keep their chunks"))
    }
    liveService(db).use { live =>
      for {
        original <- IO(live.runtime.current)
        // Before the first document, so nothing is outdated
        _ <- live.runtime.update(RuntimeConfigUpdateRequest(chunkingStrategy = Some("simple"), chunkSize = Some(500), chunkOverlap = Some(0)))
        _ <- info(live.service).map(_.warnings shouldBe Nil)
        _ <- live.service.ingestDocument(long, "a")
        _ <- info(live.service).map(i => (i.warnings, i.chunkSize) shouldBe (Nil, Some(500)))
        _ <- live.runtime.update(RuntimeConfigUpdateRequest(chunkSize = Some(200)))
        _ <- live.service.ingestDocument(long, "b")
        _ <- expectOutdated(live.service)
        found <- live.service.search("sourdough", Some(20))
        _ <- IO(found.keywordOnly shouldBe false)
      } yield ()
    }.unsafeRunSync()
    // By environment: without stored runtime settings
    (execute(db, "DELETE FROM runtime_config") *> ragService(db, configure = simple).use(service => service.ingestDocument(long, "c") *> expectOutdated(service))).unsafeRunSync()
    chunks.unsafeRunSync() shouldBe List("a 3", "b 6", "c 6")
  }

  // ------------------------------------------------------------ databases of earlier versions

  /** The database as V7 left it. */
  private def backToV7(db: DatabaseConfig): IO[Unit] = execute(db, PgVectorFixture.UndoV9) *> execute(db,
    """ALTER TABLE document_index DROP CONSTRAINT document_index_document_id_key, DROP COLUMN index_id;
      |ALTER TABLE document_index ADD PRIMARY KEY (document_id);
      |DROP TABLE search_indexes; DROP FUNCTION search_indexes_require_active();
      |DELETE FROM flyway_schema_history WHERE version IN ('8', '9', '10', '11', '12')""".stripMargin)

  private def upgrade(db: DatabaseConfig): IO[Unit] = Migrations.migrate(dataSource(db)).map(_.schemaVersion shouldBe Some("12")).void

  "A V7 database with documents" should "be taken to be built with the configured model, if its vectors are as long" in withContainers { pg =>
    val db = freshDatabase(pg)
    val before = rows(db, s"SELECT v::text FROM ${db.tableName} v ORDER BY id")
    (for {
      _ <- server(db)(ingest(_)) *> backToV7(db)
      old <- before
      _ <- upgrade(db)
      _ <- server(db)(service => expectFound(service, Model) *> info(service).map(_.warnings shouldBe Nil))
      _ <- before.map(_ shouldBe old)
      record <- recorded(db)
      _ <- IO(record shouldBe s"openai $Model 64")
      _ <- server(db, model(OtherModel))(expectFound(_, Model))
    } yield succeed).unsafeRunSync()
  }

  it should "be taken to be built at the configured address" in withContainers { pg =>
    val db = freshDatabase(pg)
    (server(db)(ingest(_)) *> backToV7(db) *> upgrade(db) *> server(db, model(Model) andThen at(Gateway))(_ => IO.unit) *>
      address(db).map(_ shouldBe s"openai $Model $Gateway t")).unsafeRunSync()
  }

  it should "be searched by keywords only while a model of another length is configured" in withContainers { pg =>
    val db = freshDatabase(pg)
    (for {
      _ <- server(db)(ingest(_)) *> backToV7(db) *> upgrade(db)
      _ <- server(db, model(LongModel, fusion = "rrf")) { service =>
        for {
          found <- service.search("sourdough", None)
          added <- service.ingestDocument("Rye bread rises slowly.", "rye")
          shown <- info(service)
        } yield {
          (found.keywordOnly, found.results.map(_.content)) shouldBe (true, Seq(texts("bread")))
          added.indexed shouldBe false
          (shown.embeddingModel, shown.embeddingMatches) shouldBe (None, false)
          shown.warnings.mkString should (include("unknown embedding model") and include(LongModel))
        }
      }
      _ <- recorded(db).map(_ shouldBe "")
      _ <- server(db)(service => finishWaiting(db, service) *> expectFound(service, Model))
      _ <- expectVectorsOf(db, Model, 4)
    } yield succeed).unsafeRunSync()
  }

  it should "keep to the configured model if only some of its vectors are as long" in withContainers { pg =>
    val db = freshDatabase(pg)
    (server(db, model(LongModel))(ingest(_)) *>
      execute(db, s"""INSERT INTO ${db.tableName} (id, embedding, embedding_dim, content, metadata) VALUES ('old', '[1,2,3]', 3, 'old', '{"docId": "old"}')""") *>
      backToV7(db) *> upgrade(db) *>
      server(db, model(LongModel))(service => expectFound(service, LongModel) *> info(service).map(_.embeddingModel shouldBe Some(LongModel)))).unsafeRunSync()
  }

  "The vector table" should "stay the one the index is in, whatever is configured" in withContainers { pg =>
    val db = freshDatabase(pg)
    val ds = dataSource(db)
    def opened(table: String) = RAGService.withIndexTable(testConfig(db.copy(tableName = table)), ds).map(_.database.tableName)
    (opened("first"), opened("second")).tupled.unsafeRunSync() shouldBe ("first", "first")
  }

  // ------------------------------------------------------------ the schema

  "The database" should "have exactly one active index" in withContainers { pg =>
    val db = freshDatabase(pg)
    def refused(sql: String, why: String) = execute(db, sql).attempt.map(_.swap.toOption.map(_.getMessage).mkString should include(why))
    def active = rows(db, "SELECT id FROM search_indexes WHERE state = 'active'")
    val switch = "UPDATE search_indexes SET state = CASE state WHEN 'active' THEN 'building' ELSE 'active' END"
    (for {
      _ <- refused("INSERT INTO search_indexes (state) VALUES ('active')", "search_indexes_one_active")
      _ <- refused("UPDATE search_indexes SET state = 'retired'", "one search index must be active")
      _ <- refused("DELETE FROM search_indexes", "one search index must be active")
      _ <- execute(db, "INSERT INTO search_indexes (id, state) VALUES (7, 'building')")
      _ <- refused("UPDATE search_indexes SET state = 'active'", "search_indexes_one_active")
      _ <- execute(db, switch) *> active.map(_ shouldBe List("7"))
      _ <- execute(db, switch) *> active.map(_ shouldBe List("1"))
    } yield succeed).unsafeRunSync()
  }

  "The statements of a server from before the index had a record" should "work with the new schema" in withContainers { pg =>
    val db = freshDatabase(pg)
    // As in PgDocumentRegistry at 844fea5, with values for the parameters
    def store(text: String) =
      s"""WITH stored AS (INSERT INTO document_registry (document_id, content_hash, chunk_count, metadata, full_text, text_hash, revision)
         |VALUES ('doc', '$text', 0, '{}', '$text', '$text', nextval('document_revision_seq'))
         |ON CONFLICT (document_id) DO UPDATE SET content_hash = EXCLUDED.content_hash, full_text = EXCLUDED.full_text, text_hash = EXCLUDED.text_hash, revision = EXCLUDED.revision
         |RETURNING document_id, revision)
         |INSERT INTO document_index AS i (document_id, indexed_revision, waiting_since, next_attempt_at)
         |SELECT document_id, (SELECT 0 FROM document_registry r WHERE r.document_id = stored.document_id), now(), now() FROM stored
         |ON CONFLICT (document_id) DO UPDATE SET indexed_revision = i.indexed_revision, waiting_since = COALESCE(i.waiting_since, now()),
         |    next_attempt_at = EXCLUDED.next_attempt_at, attempts = 0, last_error = NULL""".stripMargin
    val indexed =
      """WITH current AS (UPDATE document_registry SET chunk_count = 1 WHERE document_id = 'doc' RETURNING document_id, revision)
        |UPDATE document_index i SET indexed_revision = c.revision, waiting_since = NULL, next_attempt_at = NULL, attempts = 0, last_error = NULL
        |FROM current c WHERE i.document_id = c.document_id""".stripMargin
    val failed =
      """INSERT INTO document_index AS i (document_id, waiting_since, next_attempt_at, attempts, last_error)
        |VALUES ('doc', now(), now(), 1, 'error')
        |ON CONFLICT (document_id) DO UPDATE SET waiting_since = COALESCE(i.waiting_since, now()), attempts = i.attempts + 1, last_error = EXCLUDED.last_error""".stripMargin
    val remove =
      """WITH deleted AS (DELETE FROM document_registry WHERE document_id = 'doc' RETURNING document_id)
        |INSERT INTO document_index AS i (document_id, waiting_since, next_attempt_at) VALUES ('doc', now(), now())
        |ON CONFLICT (document_id) DO UPDATE SET indexed_revision = NULL, waiting_since = COALESCE(i.waiting_since, now()), next_attempt_at = now(), last_error = NULL""".stripMargin
    def state = rows(db, "SELECT concat_ws(' ', index_id, document_id, waiting_since IS NOT NULL, attempts) FROM document_index").map(_.mkString(", "))
    server(db) { service =>
      for {
        _ <- execute(db, store("first")) *> state.map(_ shouldBe "1 doc t 0")
        _ <- execute(db, indexed) *> state.map(_ shouldBe "1 doc f 0")
        _ <- execute(db, store("second")) *> execute(db, failed) *> state.map(_ shouldBe "1 doc t 1")
        // Both kinds of server write the same row
        _ <- finishWaiting(db, service) *> state.map(_ shouldBe "1 doc f 0")
        _ <- service.ingestDocument("third", "doc") *> execute(db, store("fourth")) *> finishWaiting(db, service)
        found <- service.search("fourth", None).map(_.results.map(_.content))
        _ <- IO(found shouldBe Seq("fourth"))
        _ <- execute(db, remove) *> finishWaiting(db, service) *> state.map(_ shouldBe "")
        _ <- expectVectorsOf(db, Model, 0)
      } yield succeed
    }.unsafeRunSync()
  }
}
