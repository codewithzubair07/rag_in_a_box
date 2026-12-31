package org.llm4s.ragbox.integration

import cats.effect.{Deferred, IO}
import cats.effect.unsafe.implicits.global
import com.sun.net.httpserver.HttpServer
import org.llm4s.rag.permissions.UserAuthorization
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.ingestion._
import org.llm4s.ragbox.model.{DocumentUpsertResponse, IngestionFailure}
import org.llm4s.ragbox.service.{DocumentCheck, RAGService}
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

  "Source sync" should "keep source A's documents when source B syncs" in withContainers { pg =>
    val alpha = sourceDir("a1.txt" -> alphaText, "a2.txt" -> alphaText2)
    val beta = sourceDir("b1.txt" -> betaText)
    val config = ingestionConfig("alpha" -> alpha, "beta" -> beta)

    ragService(freshDatabase(pg)).use { service =>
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

  it should "remove vectors of a document deleted at its source from search results" in withContainers { pg =>
    val db = freshDatabase(pg)
    val alpha = sourceDir("a1.txt" -> alphaText, "a2.txt" -> alphaText2)
    val beta = sourceDir("b1.txt" -> betaText)
    val config = ingestionConfig("alpha" -> alpha, "beta" -> beta)
    def search(service: RAGService, query: String) =
      service.searchWithPermissions(query, UserAuthorization.Anonymous, "*", Some(5)).unsafeRunSync().results

    ragService(db).use { service =>
      IO {
        val ingestion = IngestionService(service, config)
        (ingestion.runAll() *> finishWaiting(service)).unsafeRunSync()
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
    ragService(db, first).use { service =>
      IngestionService(service, config).runAll() <* finishWaiting(service)
    }.unsafeRunSync().map(counts) shouldBe Seq((2, 0, 0, 0, None), (1, 0, 0, 0, None))
    first.embeddedCount should be > 0

    // While the server is down: one file deleted, one changed
    Files.delete(alpha.resolve("a2.txt"))
    Files.writeString(beta.resolve("b1.txt"), betaText + " Now also about lava flows.")

    // A new instance over the same database
    val second = FakeEmbeddings()
    ragService(db, second).use { service =>
      IO {
        val results = (IngestionService(service, config).runAll() <* finishWaiting(service)).unsafeRunSync()
        results.map(counts) shouldBe Seq((0, 0, 1, 1, None), (0, 1, 0, 0, None))

        // Only the changed document was embedded again (as its chunks plus nothing else)
        val changedChunks = service.listSourceDocumentIds("beta").unsafeRunSync()
          .flatMap(id => service.getDocumentEntries(Seq(id)).unsafeRunSync()).map(_.chunkCount).sum
        second.embeddedCount shouldBe changedChunks

        // A third run on the same instance embeds nothing at all
        val before = second.embeddedCount
        (IngestionService(service, config).runAll() <* finishWaiting(service)).unsafeRunSync().map(counts) shouldBe
          Seq((0, 0, 1, 0, None), (0, 0, 1, 0, None))
        second.embeddedCount shouldBe before
      }
    }.unsafeRunSync()
  }

  it should "not remove documents uploaded through the API" in withContainers { pg =>
    val db = freshDatabase(pg)
    val alpha = sourceDir("a1.txt" -> alphaText, "a2.txt" -> alphaText2)
    ragService(db).use { service =>
      IO {
        service.upsertWithPermissions(RAGService.DefaultCollection, "api-doc", betaText).unsafeRunSync()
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
    ragService(db).use { service =>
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

  it should "limit the removals of a one-shot directory request too, until it approves them" in withContainers { pg =>
    val dir = sourceDir((1 to 50).map(n => s"a$n.txt" -> s"Alpha document $n about glaciers.")*)
    ragService(freshDatabase(pg)).use { service =>
      IO {
        val ingestion = IngestionService(service, IngestionConfig(policy = IngestionPolicyConfig(allowedRoots = Some(Seq(dir.toString)))))
        def run(maxRemovals: Option[Int] = None) = {
          val result = ingestion.ingestDirectory(dir.toString, Set("*.txt"), maxRemovals = maxRemovals).unsafeRunSync()
          (counts(result), result.removalsHeldBack, result.removalsHeldBackReason)
        }
        def left = service.getDocumentRegistry.listIds().unsafeRunSync().size
        run() shouldBe ((50, 0, 0, 0, None), 0, None)

        // Exactly 20% of 50, then more than that of the 40 left
        (1 to 10).foreach(n => Files.delete(dir.resolve(s"a$n.txt")))
        run() shouldBe ((0, 0, 40, 10, None), 0, None)
        (11 to 20).foreach(n => Files.delete(dir.resolve(s"a$n.txt")))
        Files.writeString(dir.resolve("a21.txt"), alphaText)
        Files.writeString(dir.resolve("new.txt"), alphaText2)
        run() shouldBe ((1, 1, 29, 0, None), 10,
          Some("Removed nothing: the source no longer lists 10 of its 40 documents, more than its limit of 20%"))
        left shouldBe 41

        run(Some(9)) shouldBe ((0, 0, 31, 0, None), 10,
          Some("Removed nothing: 10 document(s) are no longer listed, and this request may remove 9"))
        run(Some(10)) shouldBe ((0, 0, 31, 10, None), 0, None)
        left shouldBe 31

        Using.resource(Files.list(dir))(_.iterator.asScala.toList).foreach(Files.delete)
        run() shouldBe ((0, 0, 0, 0, None), 31, Some("Removed nothing: the source listed no documents, and has 31 in the index"))
        left shouldBe 31
        run(Some(31)) shouldBe ((0, 0, 0, 31, None), 0, None)
        left shouldBe 0
      }
    }.unsafeRunSync()
  }

  it should "remove a file that is empty now, and keep the indexed version of one it cannot read" in withContainers { pg =>
    val names = Seq("empty.txt", "blank.txt", "picture.txt", "large.txt", "broken.pdf.txt", "same.txt")
    val dir = sourceDir(names.map(n => n -> s"Document $n about glaciers.")*)
    ragService(freshDatabase(pg)).use { service =>
      IO {
        val ingestion = IngestionService(service, ingestionConfig("alpha" -> dir))
        ingestion.runAll().unsafeRunSync().map(counts) shouldBe Seq((6, 0, 0, 0, None))

        Files.writeString(dir.resolve("empty.txt"), "")
        Files.writeString(dir.resolve("blank.txt"), " \n\t")
        Files.write(dir.resolve("picture.txt"), Array(0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 13).map(_.toByte))
        Files.writeString(dir.resolve("broken.pdf.txt"), "%PDF-1.4 and no more")
        // Over the 256 MiB that llm4s reads, without using the disk space
        Using.resource(new java.io.RandomAccessFile(dir.resolve("large.txt").toFile, "rw"))(_.setLength((256L << 20) + 1))
        val result = ingestion.runAll().unsafeRunSync().head
        (counts(result), result.documentsFailed, result.removalsHeldBackReason) shouldBe ((0, 0, 1, 2, None), 3, None)
        result.failures.map(f => Path.of(f.document).getFileName.toString) should contain theSameElementsAs Seq("picture.txt", "large.txt", "broken.pdf.txt")
        ownedBy(service, "alpha").map(id => Path.of(id).getFileName.toString) shouldBe Set("picture.txt", "large.txt", "broken.pdf.txt", "same.txt")
      }
    }.unsafeRunSync()
  }

  it should "keep a changed document's indexed version until the new one is indexed" in withContainers { pg =>
    val alpha = sourceDir("a1.txt" -> alphaText)
    ragService(freshDatabase(pg)).use { service =>
      IO {
        val ingestion = IngestionService(service, ingestionConfig("alpha" -> alpha))
        def indexed = service.getDocumentRegistry.listEntries().unsafeRunSync()
          .flatMap(e => service.getDocumentChunks(e.documentId).unsafeRunSync()).flatMap(_.chunks.map(_.content))
        (ingestion.runAll() *> finishWaiting(service)).unsafeRunSync()

        Files.writeString(alpha.resolve("a1.txt"), alphaText2)
        ingestion.runAll().unsafeRunSync().map(counts) shouldBe Seq((0, 1, 0, 0, None))
        // Unchanged since it was stored
        ingestion.runAll().unsafeRunSync().map(counts) shouldBe Seq((0, 0, 1, 0, None))
        indexed shouldBe Seq(alphaText)

        finishWaiting(service).unsafeRunSync()
        indexed shouldBe Seq(alphaText2)
      }
    }.unsafeRunSync()
  }

  it should "warn once a run that it took documents over from another configured source" in withContainers { pg =>
    val dir = sourceDir("shared-1.txt" -> alphaText, "shared-2.txt" -> alphaText2)
    val sources = Seq("sharing-a", "sharing-b", "sharing-c").map(name =>
      DirectorySourceConfig(name = name, path = dir.toString, patterns = Set("*.txt"), metadata = Map("collection" -> name)))
    val config = IngestionConfig(enabled = true, sources = sources)
    ragService(freshDatabase(pg)).use { service =>
      def warnings(run: IO[Any]): IO[List[String]] =
        LogCapture.of(classOf[IngestionService]).use(log => run *> log.messages.map(_.filter(_.startsWith("sharing-"))))
      def sync(source: String, config: IngestionConfig = config) = IngestionService(service, config).runSource(source)
      for {
        _ <- createPublic(service, sources.map(_.name)*)
        first <- warnings(sync("sharing-a") *> sync("sharing-a"))
        second <- warnings(sync("sharing-b"))
        // One that is disabled no longer takes any back
        disabled = config.copy(sources = sources.map(s => s.copy(enabled = s.name != "sharing-b")))
        third <- warnings(sync("sharing-c", disabled))
      } yield {
        (first, third) shouldBe (Nil, Nil)
        second should have size 1
        second.head should startWith("sharing-b: this run took over documents of other configured sources (2 of 'sharing-a').")
        second.head should not include "shared-"
      }
    }.unsafeRunSync()
  }

  "Writing unchanged content with another collection" should "move the document, and embed it once" in withContainers { pg =>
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
      ragService(db, embeddings).use(service => IO {
        createPublic(service, "old", "new").unsafeRunSync()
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
          "directory" -> (m => action((ingestion.ingestDirectory(dir.toString, Set("*.txt"), metadata = m) <* finishWaiting(service)).unsafeRunSync())),
          "url" -> (m => action((ingestion.ingestUrls(Seq(url), m) <* finishWaiting(service)).unsafeRunSync()))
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

  /** A web site on localhost, crawled from `/`. A path has a status, and links; one that is not in `pages` answers 500. */
  private class Site(service: RAGService, change: WebCrawlerSourceConfig => WebCrawlerSourceConfig = identity) {
    val pages = new java.util.concurrent.ConcurrentHashMap[String, (Int, Seq[String])]()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val root = s"http://127.0.0.1:${server.getAddress.getPort}"
    server.createContext("/", exchange => {
      val (status, links) = pages.getOrDefault(exchange.getRequestURI.toString, (500, Nil))
      if (status / 100 == 3) exchange.getResponseHeaders.add("Location", links.head)
      if (status > 0) { // 0: the connection is closed without an answer
        val body = s"<p>Page ${exchange.getRequestURI.getPath} about rivers.</p>${links.map(l => s"""<a href="$l">x</a>""").mkString}".getBytes("UTF-8")
        exchange.getResponseHeaders.add("Content-Type", "text/html")
        exchange.sendResponseHeaders(status, body.length.toLong)
        exchange.getResponseBody.write(body)
      }
      exchange.close()
    })
    server.start()
    private val ingestion = IngestionService(service, IngestionConfig(
      enabled = true,
      sources = Seq(change(WebCrawlerSourceConfig("web", Seq(s"$root/"), delayMs = 0, timeoutMs = 2000, respectRobotsTxt = false))),
      policy = IngestionPolicyConfig(url = UrlPolicyConfig(allowPrivateNetworks = true))
    ))
    def set(status: Int, paths: String*): Unit = paths.foreach(pages.put(_, (status, Nil)))
    def run(maxRemovals: Option[Int] = None): IngestionResult = ingestion.runSource("web", maxRemovals).unsafeRunSync().get
    def indexed: Set[String] = ownedBy(service, "web").map(_.stripPrefix(root))
  }

  private def withSite(change: WebCrawlerSourceConfig => WebCrawlerSourceConfig = identity)(test: Site => Unit): Unit = withContainers { pg =>
    ragService(freshDatabase(pg)).use(service => IO {
      val site = new Site(service, change)
      try test(site) finally site.server.stop(0)
    }).unsafeRunSync()
  }

  private def removals(r: IngestionResult) = (r.documentsDeleted, r.documentsFailed, r.removalsHeldBack, r.removalsHeldBackReason)

  "A crawl" should "remove pages that answer 404 or 410, and not be stopped by dead links from removing others" in withSite() { site =>
    site.pages.put("/", (200, Seq("/a", "/b", "/c", "/d", "/never", "/moved")))
    site.set(200, "/a", "/b", "/c", "/d")
    site.set(404, "/never")
    site.pages.put("/moved", (302, Seq("/never-either")))
    site.set(410, "/never-either")
    removals(site.run()) shouldBe (0, 2, 0, None)
    site.indexed shouldBe Set("/", "/a", "/b", "/c", "/d")

    site.set(404, "/a")
    site.set(410, "/b")
    // Not linked any more
    site.pages.put("/", (200, Seq("/a", "/b", "/d", "/never")))
    removals(site.run()) shouldBe (3, 3, 0, None)
    site.indexed shouldBe Set("/", "/d")
  }

  it should "remove nothing when any page fails in another way" in withSite() { site =>
    site.pages.put("/", (200, Seq("/a", "/b", "/c")))
    site.set(200, "/a", "/b", "/c")
    site.run()
    site.set(404, "/a")
    site.pages.put("/", (200, Seq("/a", "/b")))
    val failures = Seq[(String, () => Unit)](
      "500" -> (() => site.set(500, "/b")),
      "503" -> (() => site.set(503, "/b")),
      "429" -> (() => site.set(429, "/b")),
      "403" -> (() => site.set(403, "/b")),
      "401" -> (() => site.set(401, "/b")),
      "no answer" -> (() => site.set(0, "/b")),
      "redirect loop" -> (() => site.pages.put("/b", (302, Seq("/b"))))
    )
    for ((name, fail) <- failures) withClue(s"$name: ") {
      fail()
      removals(site.run()) shouldBe (0, 2, 0, Some("Removed nothing: 3 document(s) are not listed, but 1 read failure(s) " +
        "do not name their document, so any unlisted document could be one of them"))
      site.indexed shouldBe Set("/", "/a", "/b", "/c")
    }
    site.set(200, "/b")
    removals(site.run()) shouldBe (2, 1, 0, None)
    site.indexed shouldBe Set("/", "/b")
  }

  it should "remove nothing when the whole site answers 404, until that is approved" in withSite() { site =>
    site.pages.put("/", (200, Seq("/a", "/b")))
    site.set(200, "/a", "/b")
    site.run()
    site.set(404, "/", "/a", "/b")
    val reason = Some("Removed nothing: the source listed no documents, and has 3 in the index")
    removals(site.run()) shouldBe (0, 1, 3, reason)
    site.indexed should have size 3
    removals(site.run(Some(3))) shouldBe (3, 1, 0, None)
  }

  it should "keep to the limit when many pages, or one of its start pages, answer 404" in withSite(web => web.copy(seedUrls = web.seedUrls ++ web.seedUrls.map(_ + "other"))) { site =>
    val many = (1 to 10).map(n => s"/p$n")
    site.pages.put("/", (200, "/a" +: many))
    site.pages.put("/other", (200, Seq("/below")))
    site.set(200, "/a" +: "/below" +: many*)
    site.run()
    site.indexed should have size 14

    // What only the missing start page links to is unlisted too
    site.set(404, "/other")
    removals(site.run()) shouldBe (2, 1, 0, None)

    site.set(404, many*)
    removals(site.run()) shouldBe (0, 11, 10, Some("Removed nothing: the source no longer lists 10 of its 12 documents, more than its limit of 20%"))
    site.indexed should have size 12
  }

  it should "not take a page for gone because another spelling of its URL answers 404" in withSite() { site =>
    site.pages.put("/", (200, Seq("/a/", "/b?v=1", "/c")))
    site.set(200, "/a/", "/b?v=1", "/c")
    site.run()
    site.indexed shouldBe Set("/", "/a", "/b", "/c")

    // The crawler fetches only the first of each two
    site.pages.put("/", (200, Seq("/a", "/a/", "/b?v=2", "/b?v=1")))
    site.set(404, "/a", "/b?v=2")
    val result = site.run()
    removals(result) shouldBe (0, 2, 0, Some("Removed nothing: 3 document(s) are not listed, but 2 read failure(s) " +
      "do not name their document, so any unlisted document could be one of them"))

    site.set(404, "/a/", "/b?v=1")
    removals(site.run()) shouldBe (3, 2, 0, None)
    site.indexed shouldBe Set("/")
  }

  it should "remove a page whose URL has a secret, and keep one that may only need it" in withSite(_.copy(secretQueryParams = Seq("token"))) { site =>
    site.pages.put("/", (200, Seq("/a?token=x", "/b?v=1&token=x")))
    site.set(200, "/a?token=x", "/b?v=1&token=x")
    site.run()
    site.indexed shouldBe Set("/", "/a", "/b")

    // Another spelling of /b. The one that was indexed cannot be asked: its secret is not stored
    site.pages.put("/", (200, Seq("/a?token=x", "/b?v=2&token=x")))
    site.set(404, "/a?token=x", "/b?v=2&token=x", "/b?v=1")
    removals(site.run())._1 shouldBe 0

    site.pages.put("/", (200, Seq("/a?token=x", "/b?v=1&token=x")))
    site.set(404, "/b?v=1&token=x")
    removals(site.run()) shouldBe (2, 2, 0, None)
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
      outdated: Map[String, String] => Boolean,
      check: DocumentCheck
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

  it should "log why a row failed, and say so in the result" in withContainers { pg =>
    val db = freshDatabase(pg)
    val service = new RecordingRAGService(IO.raiseError(new RuntimeException("no embedding")))
    val (result, logged) = LogCapture.of(classOf[IngestionService]).use(log =>
      databaseIngestion(db, service, "SELECT * FROM (VALUES ('1', 'text'), ('2', NULL), (NULL, 'text')) AS t(id, content)")
        .runSource("rows").flatMap(result => log.messages.map(result.get -> _))
    ).unsafeRunSync()
    result.documentsFailed shouldBe 3
    result.failures shouldBe Seq(
      IngestionFailure("rows:1", "no embedding"),
      IngestionFailure("rows:2", "the row has no id or no content"),
      IngestionFailure("rows:", "the row has no id or no content")
    )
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
