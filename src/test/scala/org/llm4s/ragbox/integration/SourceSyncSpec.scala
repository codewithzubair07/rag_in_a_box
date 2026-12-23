package org.llm4s.ragbox.integration

import cats.effect.{Deferred, IO}
import cats.effect.unsafe.implicits.global
import com.sun.net.httpserver.HttpServer
import org.llm4s.rag.permissions.{CollectionConfig, CollectionPath, UserAuthorization}
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.ingestion._
import org.llm4s.ragbox.model.DocumentUpsertResponse
import org.llm4s.ragbox.service.RAGService
import org.llm4s.ragbox.testkit.{FakeEmbeddings, LogCapture, MockRAGService, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using

/**
 * Multi-source ingestion against a real pgvector database (issue #10): each source syncs only
 * its own documents, and a restart does not re-embed unchanged documents.
 */
class SourceSyncSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private def sourceDir(files: (String, String)*): Path = {
    val dir = Files.createTempDirectory("ragbox-source")
    files.foreach { case (name, text) => Files.writeString(dir.resolve(name), text) }
    dir
  }

  private def ingestionConfig(sources: (String, Path)*): IngestionConfig =
    IngestionConfig(
      enabled = true,
      sources = sources.map { case (name, dir) =>
        DirectorySourceConfig(name = name, path = dir.toString, patterns = Set("*.txt"))
      }
    )

  private def counts(r: IngestionResult): (Int, Int, Int, Int, Option[String]) =
    (r.documentsAdded, r.documentsUpdated, r.documentsUnchanged, r.documentsDeleted, r.error)

  private def ownedBy(service: RAGService, source: String): Set[String] =
    service.listSourceDocumentIds(source).unsafeRunSync().toSet

  private val alphaText = "Alpha source document about glaciers and icebergs in polar oceans."
  private val alphaText2 = "Second alpha document about tundra and permafrost."
  private val betaText = "Beta source document about volcanoes and magma chambers."

  private def syncSourcesIndependently(db: DatabaseConfig, mkService: DatabaseConfig => cats.effect.Resource[IO, RAGService]) = {
    val alpha = sourceDir("a1.txt" -> alphaText, "a2.txt" -> alphaText2)
    val beta = sourceDir("b1.txt" -> betaText)
    val config = ingestionConfig("alpha" -> alpha, "beta" -> beta)

    mkService(db).use { service =>
      IO {
        val ingestion = IngestionService(service, config)

        ingestion.runAll().unsafeRunSync().map(counts) shouldBe Seq((2, 0, 0, 0, None), (1, 0, 0, 0, None))
        ownedBy(service, "alpha") should have size 2
        ownedBy(service, "beta") should have size 1

        // Syncing beta - which never listed alpha's files - leaves alpha's documents alone
        ingestion.runSource("beta").unsafeRunSync().map(counts) shouldBe Some((0, 0, 1, 0, None))
        ownedBy(service, "alpha") should have size 2
        service.getDocumentRegistry.listIds().unsafeRunSync() should have size 3

        // ...and so does a second full run: nothing is re-ingested or deleted
        ingestion.runAll().unsafeRunSync().map(counts) shouldBe Seq((0, 0, 2, 0, None), (0, 0, 1, 0, None))

        // A file removed from alpha is removed by alpha's sync only
        Files.delete(alpha.resolve("a2.txt"))
        ingestion.runSource("beta").unsafeRunSync().map(_.documentsDeleted) shouldBe Some(0)
        ownedBy(service, "alpha") should have size 2
        ingestion.runSource("alpha").unsafeRunSync().map(counts) shouldBe Some((0, 0, 1, 1, None))
        ownedBy(service, "alpha") should have size 1
        ownedBy(service, "beta") should have size 1
        service.getDocumentRegistry.listIds().unsafeRunSync() should have size 2
      }
    }.unsafeRunSync()
  }

  "Source sync" should "keep source A's documents when source B syncs (plain mode)" in withContainers { pg =>
    syncSourcesIndependently(freshDatabase(pg), db => plainService(db))
  }

  it should "keep source A's documents when source B syncs (permission mode)" in withContainers { pg =>
    syncSourcesIndependently(freshDatabase(pg), db => permissionService(db))
  }

  it should "remove vectors of a document deleted at its source from search results" in withContainers { pg =>
    val db = freshDatabase(pg)
    val alpha = sourceDir("a1.txt" -> alphaText, "a2.txt" -> alphaText2)
    val beta = sourceDir("b1.txt" -> betaText)
    val config = ingestionConfig("alpha" -> alpha, "beta" -> beta)
    def search(service: RAGService, query: String) =
      service.searchWithPermissions(query, UserAuthorization.Anonymous, "*", Some(5)).unsafeRunSync().results

    permissionService(db).use { service =>
      IO {
        val ingestion = IngestionService(service, config)
        ingestion.runAll().unsafeRunSync()
        search(service, "glaciers icebergs polar") should not be empty

        Files.delete(alpha.resolve("a1.txt"))
        ingestion.runSource("alpha").unsafeRunSync().map(_.documentsDeleted) shouldBe Some(1)

        search(service, "glaciers icebergs polar").flatMap(_.documentId).filter(_.contains("a1")) shouldBe empty
        search(service, "volcanoes magma chambers").flatMap(_.documentId).exists(_.contains("b1")) shouldBe true
      }
    }.unsafeRunSync()
  }

  it should "not re-embed unchanged documents after a restart, and apply changes made while down" in withContainers { pg =>
    val db = freshDatabase(pg)
    val alpha = sourceDir("a1.txt" -> alphaText, "a2.txt" -> alphaText2)
    val beta = sourceDir("b1.txt" -> betaText)
    val config = ingestionConfig("alpha" -> alpha, "beta" -> beta)

    // First server instance
    val first = FakeEmbeddings()
    permissionService(db, first).use { service =>
      IngestionService(service, config).runAll()
    }.unsafeRunSync().map(counts) shouldBe Seq((2, 0, 0, 0, None), (1, 0, 0, 0, None))
    first.embeddedCount should be > 0

    // While the server is down: one file deleted, one changed
    Files.delete(alpha.resolve("a2.txt"))
    Files.writeString(beta.resolve("b1.txt"), betaText + " Now also about lava flows.")

    // A new instance over the same database
    val second = FakeEmbeddings()
    permissionService(db, second).use { service =>
      IO {
        val results = IngestionService(service, config).runAll().unsafeRunSync()
        results.map(counts) shouldBe Seq((0, 0, 1, 1, None), (0, 1, 0, 0, None))

        // Only the changed document was embedded again (as its chunks plus nothing else)
        val changedChunks = service.listSourceDocumentIds("beta").unsafeRunSync()
          .flatMap(id => service.getDocumentEntries(Seq(id)).unsafeRunSync()).map(_.chunkCount).sum
        second.embeddedCount shouldBe changedChunks

        // A third run on the same instance embeds nothing at all
        val before = second.embeddedCount
        IngestionService(service, config).runAll().unsafeRunSync().map(counts) shouldBe
          Seq((0, 0, 1, 0, None), (0, 0, 1, 0, None))
        second.embeddedCount shouldBe before
      }
    }.unsafeRunSync()
  }

  it should "not remove documents uploaded through the API" in withContainers { pg =>
    val db = freshDatabase(pg)
    val alpha = sourceDir("a1.txt" -> alphaText, "a2.txt" -> alphaText2)
    plainService(db).use { service =>
      IO {
        service.upsertDocument("api-doc", betaText, Map.empty, None).unsafeRunSync()
        val ingestion = IngestionService(service, ingestionConfig("alpha" -> alpha))
        ingestion.runAll().unsafeRunSync()
        Files.delete(alpha.resolve("a1.txt"))
        ingestion.runAll().unsafeRunSync().map(_.documentsDeleted) shouldBe Seq(1)

        service.getDocumentRegistry.listIds().unsafeRunSync().toSet shouldBe ownedBy(service, "alpha") + "api-doc"
        ownedBy(service, "alpha") should have size 1
      }
    }.unsafeRunSync()
  }

  it should "hold back the removals of an empty or short listing until they are approved, and touch no other source" in withContainers { pg =>
    val db = freshDatabase(pg)
    val alpha = sourceDir((1 to 12).map(n => s"a$n.txt" -> s"Alpha document $n about glaciers.")*)
    val beta = sourceDir((1 to 60).map(n => s"b$n.txt" -> s"Beta document $n about volcanoes.")*)
    plainService(db).use { service =>
      IO {
        val ingestion = IngestionService(service, ingestionConfig("alpha" -> alpha, "beta" -> beta))
        def run(maxRemovals: Option[Int] = None) = {
          val result = ingestion.runSource("alpha", maxRemovals).unsafeRunSync().get
          (counts(result), result.removalsHeldBack)
        }
        def statusHeldBack = ingestion.getStatus.unsafeRunSync().lastResults.map(r => r.sourceName -> r.removalsHeldBack)
        ingestion.runAll().unsafeRunSync()
        val betaIds = ownedBy(service, "beta")

        // 10 of alpha's 12 are gone, though that is few of all 72. The new and the changed file still go in
        (1 to 10).foreach(n => Files.delete(alpha.resolve(s"a$n.txt")))
        Files.writeString(alpha.resolve("a11.txt"), alphaText)
        Files.writeString(alpha.resolve("new.txt"), alphaText2)
        run() shouldBe ((1, 1, 1, 0, None), 10)
        ownedBy(service, "alpha") should have size 13
        // The status has the run of this one source too
        statusHeldBack shouldBe Seq("alpha" -> 10, "beta" -> 0)

        run(Some(9)) shouldBe ((0, 0, 3, 0, None), 10)
        run(Some(10)) shouldBe ((0, 0, 3, 10, None), 0)
        ownedBy(service, "alpha") should have size 3
        statusHeldBack shouldBe Seq("alpha" -> 0, "beta" -> 0)

        // The approval was for that run only
        Seq("a11.txt", "a12.txt", "new.txt").foreach(f => Files.delete(alpha.resolve(f)))
        run() shouldBe ((0, 0, 0, 0, None), 3)
        ownedBy(service, "alpha") should have size 3
        run(Some(3)) shouldBe ((0, 0, 0, 3, None), 0)
        ownedBy(service, "alpha") shouldBe empty

        ownedBy(service, "beta") shouldBe betaIds
      }
    }.unsafeRunSync()
  }

  it should "keep a changed document's indexed version when embedding it fails, and update it on the next run" in withContainers { pg =>
    Seq[(DatabaseConfig, FakeEmbeddings) => cats.effect.Resource[IO, RAGService]](
      (db, e) => plainService(db, e),
      (db, e) => permissionService(db, e)
    ).foreach { mkService =>
      val alpha = sourceDir("a1.txt" -> alphaText)
      val embeddings = FakeEmbeddings()
      mkService(freshDatabase(pg), embeddings).use { service =>
        IO {
          val ingestion = IngestionService(service, ingestionConfig("alpha" -> alpha))
          def indexed = service.getDocumentRegistry.listEntries().unsafeRunSync()
            .flatMap(e => service.getDocumentChunks(e.documentId).unsafeRunSync()).flatMap(_.chunks.map(_.content))
          ingestion.runAll().unsafeRunSync()

          Files.writeString(alpha.resolve("a1.txt"), alphaText2)
          embeddings.failing = true
          val failed = ingestion.runAll().unsafeRunSync()
          embeddings.failing = false
          failed.map(r => (r.documentsFailed, r.documentsDeleted)) shouldBe Seq((1, 0))
          indexed shouldBe Seq(alphaText)

          ingestion.runAll().unsafeRunSync().map(counts) shouldBe Seq((0, 1, 0, 0, None))
          indexed shouldBe Seq(alphaText2)
        }
      }.unsafeRunSync()
    }
  }

  for ((mode, permissions) <- Seq("plain mode" -> false, "permission mode" -> true))
    "Writing unchanged content with another collection" should s"move the document, and embed it once ($mode)" in withContainers { pg =>
      val embeddings = FakeEmbeddings()
      val db = freshDatabase(pg)
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      server.createContext("/", exchange => {
        exchange.getResponseHeaders.add("Content-Type", "text/plain")
        exchange.sendResponseHeaders(200, betaText.length.toLong)
        exchange.getResponseBody.write(betaText.getBytes("UTF-8"))
        exchange.close()
      })
      server.start()
      try
        (if (permissions) permissionService(db, embeddings) else plainService(db, embeddings)).use(service => IO {
          for (store <- service.collections; path <- Seq("old", "new"))
            store.create(CollectionConfig(CollectionPath.unsafe(path))).fold(e => fail(e.message), _ => ())
          val dir = sourceDir("a1.txt" -> alphaText)
          val url = s"http://127.0.0.1:${server.getAddress.getPort}/page"
          val ingestion = IngestionService(service, ingestionConfig("alpha" -> dir).copy(
            policy = IngestionPolicyConfig(url = UrlPolicyConfig(allowPrivateNetworks = true))))
          def action(r: IngestionResult) = (r.documentsUpdated, r.documentsUnchanged) match {
            case (1, 0) => "updated"
            case (0, 1) => "unchanged"
            case _ => "created"
          }
          val writes = Seq[(String, Map[String, String] => String)](
            "upsert" -> (m => service.upsertAs("doc", alphaText2, m, m.get("collection"), None, None).unsafeRunSync().action),
            "directory" -> (m => action(ingestion.ingestDirectory(dir.toString, Set("*.txt"), metadata = m).unsafeRunSync())),
            "url" -> (m => action(ingestion.ingestUrls(Seq(url), m).unsafeRunSync()))
          )
          for ((name, write) <- writes) withClue(s"$name: ") {
            def stored = {
              val entry = service.getDocumentRegistry.listEntries().unsafeRunSync().maxBy(_.updatedAt)
              (entry.collection, service.getDocumentChunks(entry.documentId).unsafeRunSync().get.chunks.map(_.metadata.get("collection")).distinct)
            }
            write(Map("collection" -> "old")) shouldBe "created"
            stored shouldBe (Some("old"), Seq(Some("old")))
            write(Map("collection" -> "new")) shouldBe "updated"
            stored shouldBe (Some("new"), Seq(Some("new")))
            write(Map.empty) shouldBe "updated"
            stored shouldBe (None, Seq(None))

            val embedded = embeddings.embeddedCount
            write(Map.empty) shouldBe "unchanged"
            // Other metadata alone changes nothing
            write(Map("collection" -> "default", "team" -> "docs")) shouldBe "unchanged"
            embeddings.embeddedCount shouldBe embedded
          }
        }).unsafeRunSync()
      finally server.stop(0)
    }

  "Two sources with the same document but other collections" should "not embed it on every run (plain mode)" in withContainers { pg =>
    val embeddings = FakeEmbeddings()
    val dir = sourceDir("a1.txt" -> alphaText)
    plainService(freshDatabase(pg), embeddings).use(service => IO {
      val ingestion = IngestionService(service, IngestionConfig(enabled = true, sources = Seq("one", "two").map(name =>
        DirectorySourceConfig(name = name, path = dir.toString, patterns = Set("*.txt"), metadata = Map("collection" -> name)))))
      ingestion.runAll().unsafeRunSync()
      val embedded = embeddings.embeddedCount
      ingestion.runAll().unsafeRunSync().map(_.documentsUnchanged) shouldBe Seq(1, 1)
      embeddings.embeddedCount shouldBe embedded
    }).unsafeRunSync()
  }

  /** A RAGService that records the ids upserted and answers each upsert with `onUpsert`. */
  private class RecordingRAGService(onUpsert: IO[Unit] = IO.unit) extends MockRAGService() {
    private val ids = new ConcurrentLinkedQueue[String]()
    def upserted: Seq[String] = ids.asScala.toSeq

    override def upsertSourceDocument(
      sourceId: String,
      documentId: String,
      content: String,
      metadata: Map[String, String],
      outdated: Map[String, String] => Boolean
    ): IO[DocumentUpsertResponse] =
      IO(ids.add(documentId)) *> onUpsert.as(DocumentUpsertResponse(documentId, 1, "created", "ok"))
  }

  private val SourceSession = "ragbox-database-source"

  private def databaseIngestion(db: DatabaseConfig, service: RAGService, query: String, idColumn: String = "id") =
    IngestionService(
      service,
      IngestionConfig(
        enabled = true,
        sources = Seq(DatabaseSourceConfig(
          name = "rows",
          url = s"${db.connectionString}?ApplicationName=$SourceSession",
          user = db.user,
          password = db.password.reveal,
          query = query,
          idColumn = idColumn
        ))
      )
    )

  private def execute(db: DatabaseConfig, sql: String): Unit =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void).unsafeRunSync()

  private def count(db: DatabaseConfig, sql: String): Int =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      val rs = stmt.executeQuery(sql)
      rs.next()
      rs.getInt(1)
    })).unsafeRunSync()

  /** The server ends a session shortly after its client disconnects, so this waits for it. */
  private def assertSourceSessionCloses(db: DatabaseConfig): Unit = {
    def open = count(db, s"SELECT count(*) FROM pg_stat_activity WHERE application_name = '$SourceSession'")
    val deadline = 10.seconds.fromNow
    while (open > 0 && deadline.hasTimeLeft()) Thread.sleep(50)
    open shouldBe 0
  }

  "Database ingestion" should "read rows in batches" in withContainers { pg =>
    val db = freshDatabase(pg)
    val service = new RecordingRAGService()
    // Computing row 1500 fails. Read all at once, the query fails before any row arrives; read in
    // batches, the rows of the batches before it are ingested first.
    val result = databaseIngestion(
      db,
      service,
      "SELECT n AS id, CASE WHEN n = 1 THEN 'text' WHEN n < 1500 THEN '' ELSE (1 / (1500 - n))::text END AS content " +
        "FROM generate_series(1, 2000) AS n"
    ).runAll().unsafeRunSync().head

    result.error.getOrElse("") should include("division by zero")
    service.upserted shouldBe Seq("rows:1")
    assertSourceSessionCloses(db)
  }

  it should "log why a row failed" in withContainers { pg =>
    val db = freshDatabase(pg)
    val service = new RecordingRAGService(IO.raiseError(new RuntimeException("no embedding")))
    val (result, logged) = LogCapture.of(classOf[IngestionService]).use(log =>
      databaseIngestion(db, service, "SELECT * FROM (VALUES ('1', 'text'), ('2', NULL), (NULL, 'text')) AS t(id, content)")
        .runSource("rows").flatMap(result => log.messages.map(result.get -> _))
    ).unsafeRunSync()
    result.documentsFailed shouldBe 3
    logged.filter(_.startsWith("rows: ")) shouldBe List(
      "rows: could not ingest 'rows:1': no embedding",
      "rows: could not ingest 'rows:2': the row has no id or no content",
      "rows: could not ingest 'rows:': the row has no id or no content"
    )
  }

  it should "read every row across batches, and commit what the query changed" in withContainers { pg =>
    val db = freshDatabase(pg)
    execute(db, "CREATE TABLE outbox AS SELECT n AS id, 'text ' || n AS content, false AS exported FROM generate_series(1, 1201) AS n")
    val service = new RecordingRAGService()
    val result = databaseIngestion(db, service, "UPDATE outbox SET exported = true RETURNING id, content")
      .runAll().unsafeRunSync().head

    counts(result) shouldBe (1201, 0, 0, 0, None)
    service.upserted.toSet should have size 1201
    count(db, "SELECT count(*) FROM outbox WHERE exported") shouldBe 1201
    assertSourceSessionCloses(db)
  }

  it should "roll back what the query changed when the run fails or is cancelled" in withContainers { pg =>
    val db = freshDatabase(pg)
    execute(db, "CREATE TABLE outbox AS SELECT 1 AS id, 'text' AS content, false AS exported")
    val query = "UPDATE outbox SET exported = true RETURNING id, content"

    databaseIngestion(db, new RecordingRAGService(), query, idColumn = "missing")
      .runAll().unsafeRunSync().head.error shouldBe defined
    assertSourceSessionCloses(db)
    count(db, "SELECT count(*) FROM outbox WHERE exported") shouldBe 0

    (for {
      started <- Deferred[IO, Unit]
      run <- databaseIngestion(db, new RecordingRAGService(started.complete(()) *> IO.never), query).runAll().start
      _ <- started.get.timeout(30.seconds)
      _ <- run.cancel
    } yield ()).unsafeRunSync()
    assertSourceSessionCloses(db)
    count(db, "SELECT count(*) FROM outbox WHERE exported") shouldBe 0
  }
}
