package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.std.Supervisor
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import org.http4s._
import org.http4s.circe._
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.ingestion._
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.model.{IngestionFailure, IngestionRun}
import org.llm4s.ragbox.routes.IngestionRoutes
import org.llm4s.ragbox.testkit.{FakeEmbeddings, LogCapture, PgVectorFixture}
import org.llm4s.ragbox.testkit.TestAuth.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using

/** The history of ingestion runs (issue #174), and the status and metrics read from it. Each "server" has its own pool. */
class IngestionHistorySpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private def run[A](io: IO[A]): A = io.timeoutAndForget(90.seconds).unsafeRunSync()

  private def execute(db: DatabaseConfig, sql: String): IO[Unit] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void)

  private def strings(db: DatabaseConfig, sql: String): IO[List[String]] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { s =>
      val rs = s.executeQuery(sql)
      Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
    }))

  private def handbook(): Path = {
    val dir = Files.createTempDirectory("ragbox-history")
    Files.writeString(dir.resolve("a.txt"), "Solar panels convert sunlight.")
    dir
  }

  /** `docs`, a directory, and `gated`, whose runs last while [[gate]] is held. */
  private def config(db: DatabaseConfig, dir: Path): IngestionConfig = IngestionConfig(
    enabled = true,
    sources = Seq(
      DirectorySourceConfig("docs", dir.toString, Set("*.txt")),
      DatabaseSourceConfig(
        "gated", s"${db.connectionString}?ApplicationName=gated-source", db.effectiveUser, db.effectivePassword.reveal,
        "SELECT 'a' AS id, 'text' AS content FROM pg_advisory_lock_shared(42), pg_advisory_unlock_shared(42)"
      )
    ),
    policy = IngestionPolicyConfig(url = UrlPolicyConfig(allowPrivateNetworks = true)),
    // One after the other: the order of the runs is compared
    maxConcurrentRuns = 1
  )

  private val gate: DatabaseConfig => Resource[IO, IO[Unit]] = db => connect(db).evalMap { conn =>
    def call(f: String) = IO.blocking(Using.resource(conn.createStatement())(_.execute(s"SELECT $f(42)"))).void
    call("pg_advisory_lock").as(call("pg_advisory_unlock"))
  }

  private def server(
    db: DatabaseConfig,
    ingestion: IngestionConfig,
    embeddings: FakeEmbeddings = FakeEmbeddings(),
    listener: IngestionEvent => IO[Unit] = _ => IO.unit,
    metrics: Option[AppMetrics] = None
  ): Resource[IO, IngestionService] =
    (ragService(db, embeddings), pool(db, maxPoolSize = 3)).mapN((rag, ds) =>
      IngestionService(rag, ingestion, listener, IngestionLock.forDatabase(db), metrics, Some(new IngestionHistory(ds))))

  private def runs(service: IngestionService, source: Option[String] = None): IO[Seq[IngestionRun]] = service.listRuns(source, 100, 0).map(_._1)

  private def eventually[A](io: IO[A])(done: A => Boolean): IO[A] =
    (io <* IO.sleep(20.millis)).iterateUntil(done).timeout(30.seconds)

  private def awaitGated(db: DatabaseConfig): IO[Unit] =
    eventually(strings(db, "SELECT count(*)::text FROM pg_stat_activity WHERE application_name = 'gated-source' AND wait_event = 'advisory'"))(_ == List("1")).void

  private def summary(run: IngestionRun) = (run.source, run.trigger, run.state)

  "Two servers" should "have the same status and history, also after a restart" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config(db, handbook())
    run((server(db, cfg), server(db, cfg)).tupled.use { case (a, b) =>
      for {
        before <- b.getStatus
        results <- a.runAll(IngestionTrigger.Schedule)
        one <- b.runSource("docs")
        statuses <- List(a, b).traverse(_.getStatus)
        histories <- List(a, b).traverse(runs(_))
        restarted <- server(db, cfg).use(c => c.getStatus.product(runs(c)))
      } yield {
        (before.running, before.lastRun, before.lastResults) shouldBe (false, None, Nil)
        results.map(_.error) shouldBe Seq(None, None)
        statuses.distinct should have size 1
        restarted shouldBe (statuses.head, histories.head)
        histories.distinct should have size 1
        histories.head.map(summary) shouldBe Seq(
          ("docs", "manual", "succeeded"), ("gated", "schedule", "succeeded"), ("docs", "schedule", "succeeded")
        )
        val status = statuses.head
        status.running shouldBe false
        status.lastRun shouldBe histories.head.head.endedAt
        status.lastResults.map(r => (r.sourceName, r.sourceType, r.documentsAdded, r.documentsUnchanged)) shouldBe
          Seq(("docs", "directory", 0, 1), ("gated", "database", 1, 0))
        one.map(_.documentsUnchanged) shouldBe Some(1)
        histories.head.last.documentsAdded shouldBe Some(1)
        histories.head.foreach(r => r.endedAt.get.isBefore(r.startedAt) shouldBe false)
      }
    })
  }

  "A run in progress" should "be running on every server, and interrupted once its lock is gone, until its end is written" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config(db, handbook())
    run((server(db, cfg), server(db, cfg), gate(db)).tupled.use { case (a, b, open) =>
      for {
        gated <- a.runSource("gated").start
        _ <- awaitGated(db)
        live <- runs(b)
        liveStatus <- b.getStatus
        // Its connection drops, but the server goes on
        _ <- execute(db, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'ragbox-ingestion-lock'")
        dead <- eventually(runs(b))(_.head.state != "running")
        deadStatus <- b.getStatus
        // Another run of the source does not bring it back
        second <- b.runSource("gated").start
        both <- eventually(runs(b))(_.size == 2)
        bothStatus <- a.getStatus
        _ <- open
        results <- List(gated, second).traverse(_.joinWithNever)
        after <- runs(b)
      } yield {
        live.map(r => (r.state, r.endedAt, r.documentsAdded, r.error)) shouldBe Seq(("running", None, None, None))
        (liveStatus.running, liveStatus.lastResults) shouldBe (true, Nil)
        dead.map(r => (r.state, r.endedAt, r.error)) shouldBe Seq(("interrupted", None, Some(IngestionHistory.InterruptedMessage)))
        (deadStatus.running, deadStatus.lastRun) shouldBe (false, None)
        deadStatus.lastResults.map(r => (r.sourceName, r.error)) shouldBe Seq(("gated", Some(IngestionHistory.InterruptedMessage)))
        both.map(_.state) shouldBe Seq("running", "interrupted")
        bothStatus.running shouldBe true
        results.map(_.flatMap(_.error)) shouldBe List(None, None)
        after.map(_.state) shouldBe Seq("succeeded", "succeeded")
      }
    })
  }

  it should "be running for the status also when its server writes no history" in withContainers { pg =>
    val db = freshDatabase(pg)
    val status = run(server(db, config(db, handbook())).use(service =>
      IngestionLock.forDatabase(db).tryLock(Seq("docs")).surround(service.getStatus)))
    (status.running, status.lastResults) shouldBe (true, Nil)
  }

  it should "be cancelled in the history when its server stops" in withContainers { pg =>
    val db = freshDatabase(pg)
    run((server(db, config(db, handbook())), gate(db)).tupled.use { case (service, open) =>
      for {
        gated <- service.runSource("gated").start
        _ <- awaitGated(db)
        cancelling <- gated.cancel.start
        _ <- open *> cancelling.joinWithNever
        cancelled <- runs(service)
        status <- service.getStatus
      } yield {
        cancelled.map(r => (r.state, r.endedAt.isDefined, r.documentsAdded)) shouldBe Seq(("cancelled", true, None))
        cancelled.head.error.get should include("cancelled")
        (status.running, status.lastRun) shouldBe (false, cancelled.head.endedAt)
      }
    })
  }

  "A run that ends while the history is read" should "not look interrupted" in withContainers { pg =>
    val db = freshDatabase(pg)
    // Reading the locks takes half a second, in which the run ends: later than the reader's view of the rows
    val slowLocks =
      s"""CREATE FUNCTION slow_locks() RETURNS SETOF pg_catalog.pg_locks LANGUAGE plpgsql AS $$$$
         |BEGIN PERFORM pg_sleep(0.5); RETURN QUERY SELECT * FROM pg_catalog.pg_locks; END $$$$;
         |CREATE VIEW public.pg_locks AS SELECT * FROM slow_locks();
         |ALTER DATABASE ${db.database} SET search_path = public, pg_catalog""".stripMargin
    val (page, last) = run(execute(db, slowLocks) *> pool(db).use { ds =>
      val history = new IngestionHistory(ds)
      IngestionLock.postgres(ds).tryLock(Seq("s")).use { _ =>
        for {
          id <- history.started("s", "url", IngestionTrigger.Manual)
          readers <- history.list(None, 5, 0).both(history.latest(Seq("s"))).start
          _ <- IO.sleep(200.millis)
          _ <- history.ended(id, IngestionHistory.RunEnd.cancelled)
        } yield readers
      }.flatMap(_.joinWithNever)
    })
    (page._1 ++ last).map(_.state) shouldBe Seq("cancelled", "cancelled")
  }

  "Failures" should "be told apart: of single documents, and of the whole run" in withContainers { pg =>
    val db = freshDatabase(pg)
    val dir = handbook()
    val cfg = config(db, dir).copy(sources = Seq(DirectorySourceConfig("docs", dir.toString, Set("*.txt"), metadata = Map("collection" -> "missing"))))
    run(server(db, cfg).use { service =>
      for {
        _ <- service.runSource("docs")
        _ <- IO.blocking { Files.delete(dir.resolve("a.txt")); Files.delete(dir) }
        _ <- service.runSource("docs")
        history <- runs(service)
        status <- service.getStatus
      } yield {
        history.map(r => (r.state, r.documentsFailed, r.error.isDefined)) shouldBe
          Seq(("failed", None, true), ("succeeded_with_failures", Some(1), false))
        status.lastResults.map(_.error) shouldBe Seq(history.head.error)
      }
    })
  }

  "The documents that failed" should "be named in the history and the status of every server, also after a restart" in withContainers { pg =>
    val db = freshDatabase(pg)
    val dir = handbook()
    Files.writeString(dir.resolve("broken.txt"), "%PDF-1.4 and no more")
    val cfg = config(db, dir)
    run((server(db, cfg), server(db, cfg)).tupled.use { case (a, b) =>
      for {
        result <- a.runSource("docs").map(_.get)
        shown <- runs(b, Some("docs"))
        status <- b.getStatus
        restarted <- server(db, cfg).use(runs(_, Some("docs")))
        _ <- IO.blocking(Files.delete(dir.resolve("broken.txt")))
        _ <- a.runSource("docs", maxRemovals = Some(1))
        repaired <- runs(b, Some("docs"))
        repairedStatus <- b.getStatus
      } yield {
        (result.documentsAdded, result.documentsFailed) shouldBe (1, 1)
        result.failures.map(f => Path.of(f.document).getFileName.toString) shouldBe Seq("broken.txt")
        shown.map(r => (r.state, r.failures)) shouldBe Seq(("succeeded_with_failures", result.failures))
        status.lastResults.map(_.failures) shouldBe Seq(result.failures)
        status.sources("docs").lastRun.map(_.failures) shouldBe Some(result.failures)
        restarted shouldBe shown
        // A later run does not change what is known of an earlier one
        repaired.map(_.failures) shouldBe Seq(Nil, result.failures)
        repairedStatus.lastResults.map(_.failures) shouldBe Seq(Nil)
      }
    })
  }

  it should "be stored whatever the errors contain, and never keep a run from ending" in withContainers { pg =>
    val db = freshDatabase(pg)
    def result(failures: IngestionFailure*) = IngestionResult(
      "s", "url", 0, 0, 0, 0, failures.size, java.time.Instant.EPOCH, java.time.Instant.EPOCH, failures = failures
    )
    val quoted = IngestionFailure("""C:\docs\"a".txt""", "line\tone \u0001 \\u0000 \u00fc \uD83D\uDE00 {\"json\": [1]}")
    // PostgreSQL refuses U+0000 in JSON, and an error that is cut off can end in half a character
    val awkward = IngestionFailure("a\u0000b", "cut \uD83D")
    val (stored, unended) = run(pool(db).use { ds =>
      val history = new IngestionHistory(ds)
      for {
        id <- history.started("s", "url", IngestionTrigger.Manual)
        _ <- history.ended(id, IngestionHistory.RunEnd.of("s", result(quoted, awkward)))
        _ <- history.add("s", "url", IngestionTrigger.Manual, 1.second, IngestionHistory.RunEnd.failed("s", "no such host"))
        page <- history.list(None, 10, 0)
      } yield (page._1.last, page._1.head)
    })
    stored.state shouldBe "succeeded_with_failures"
    stored.documentsFailed shouldBe Some(2)
    stored.failures.head shouldBe quoted
    stored.failures(1).document shouldBe "ab"
    stored.failures(1).error should startWith("cut ")
    (unended.state, unended.failures) shouldBe ("failed", Nil)
  }

  it should "be none for a run from before they were recorded, without hiding how many there were" in withContainers { pg =>
    val db = freshDatabase(pg)
    val old = run(server(db, config(db, handbook())).use(service =>
      insert(db, "docs", "succeeded_with_failures", 1) *> execute(db, "UPDATE ingestion_runs SET documents_failed = 3") *> runs(service)))
    old.map(r => (r.documentsFailed, r.failures)) shouldBe Seq((Some(3), Nil))
  }

  it should "not have secrets, in the history or in the database" in withContainers { pg =>
    val db = freshDatabase(pg)
    val (shown, stored) = run(server(db, config(db, handbook())).use { service =>
      service.ingestUrls(Seq("http://127.0.0.1:1/a?token=s3cr3t")) *>
        runs(service).product(strings(db, "SELECT failures::text FROM ingestion_runs"))
    })
    shown.flatMap(_.failures).map(_.document) shouldBe Seq("http://127.0.0.1:1/a?token=****")
    stored should have size 1
    stored.head should not include "s3cr3t"
  }

  "Requests" should "be in the history under api:directory and api:url, unless they are refused" in withContainers { pg =>
    val db = freshDatabase(pg)
    val dir = handbook()
    run(server(db, config(db, dir)).use { service =>
      for {
        _ <- service.ingestDirectory(dir.toString, Set("*.txt"))
        _ <- service.ingestUrls(Seq("http://127.0.0.1:1/a?token=s3cr3t"))
        _ <- service.ingestDirectory("/etc").attempt
        _ <- service.ingestUrls(Seq("ftp://127.0.0.1/")).attempt
        history <- runs(service)
        status <- service.getStatus
      } yield {
        history.map(summary) shouldBe Seq(
          ("api:url", "manual", "succeeded_with_failures"), (s"api:directory:${dir.toAbsolutePath}", "manual", "succeeded")
        )
        // As before, the status is about the configured sources
        (status.lastRun, status.lastResults) shouldBe (None, Nil)
      }
    })
  }

  "A run that cannot tell what is gone" should "keep the reason in the history, with nothing to approve, and only if a document is unlisted" in withContainers { pg =>
    val db = freshDatabase(pg)
    val pages = new java.util.concurrent.ConcurrentHashMap[String, Int](java.util.Map.of("/", 200, "/a", 200, "/b", 200))
    val site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    site.createContext("/", exchange => {
      val body = s"""<p>page ${exchange.getRequestURI}</p><a href="/a">a</a><a href="/b">b</a>""".getBytes("UTF-8")
      exchange.getResponseHeaders.add("Content-Type", "text/html")
      exchange.sendResponseHeaders(pages.getOrDefault(exchange.getRequestURI.getPath, 500), body.length.toLong)
      exchange.getResponseBody.write(body)
      exchange.close()
    })
    site.start()
    def cfg(maxPages: Int) = config(db, handbook()).copy(sources = Seq(WebCrawlerSourceConfig(
      "web", Seq(s"http://127.0.0.1:${site.getAddress.getPort}/"), maxPages = maxPages, delayMs = 0, respectRobotsTxt = false)))
    def crawl(maxPages: Int, maxRemovals: Option[Int] = None): IO[IngestionRun] =
      server(db, cfg(maxPages)).use(s => s.runSource("web", maxRemovals) *> runs(s).map(_.head))
    def shown(r: IngestionRun) = (r.documentsDeleted, r.removalsHeldBack, r.removalsHeldBackReason)
    run((for {
      complete <- crawl(3)
      short <- crawl(2)
      approved <- crawl(2, Some(5))
      _ <- IO(pages.remove("/b"))
      broken <- crawl(10)
    } yield {
      shown(complete) shouldBe (Some(0), Some(0), None)
      val atLimit = "Removed nothing: 1 document(s) are not listed, but the crawl reached its limit of 2 pages (max-pages), " +
        "so any unlisted document could be a page beyond it"
      shown(short) shouldBe (Some(0), Some(0), Some(atLimit))
      shown(approved) shouldBe shown(short)
      shown(broken) shouldBe (Some(0), Some(0), Some("Removed nothing: 1 document(s) are not listed, but 1 read failure(s) " +
        "do not name their document, so any unlisted document could be one of them"))
    }).guarantee(IO(site.stop(0))))
  }

  "Secrets in an error" should "not be stored" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = IngestionConfig(enabled = true, sources = Seq(
      DatabaseSourceConfig("bad-url", "jdbc:postgresql://me:s3cr3t@db:notaport/kb?password=s3cr3t", "u", "p", "SELECT 1"),
      DatabaseSourceConfig("bad-query", db.connectionString, db.effectiveUser, db.effectivePassword.reveal,
        "SELECT CAST('https://me:s3cr3t@docs.example.com/a?token=s3cr3t password=s3cr3t' AS integer)")
    ))
    val (rows, stored) = run(server(db, cfg).use { service =>
      service.runAll() *> runs(service).product(strings(db, "SELECT r::text FROM ingestion_runs r"))
    })
    rows.map(_.state).toSet shouldBe Set("failed")
    rows.map(_.error.get).mkString should include("https://****@docs.example.com/a?token=****")
    stored should have size 2
    stored.mkString should not include "s3cr3t"
  }

  "The history" should "be paged and filtered by source, configured or not, for administrators only" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(server(db, config(db, handbook())).use { service =>
      def get(query: String, principal: org.llm4s.ragbox.auth.Principal): IO[(Status, Json)] =
        IngestionRoutes.routes(service).asPrincipal(principal).orNotFound
          .run(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/v1/ingest/runs$query"))).flatMap(r => r.as[Json].map(r.status -> _))
      def ids(json: Json) = json.hcursor.downField("runs").values.get.toList.map(_.hcursor.get[Int]("id").toOption.get)
      def paging(json: Json) = List("total", "page", "pageSize").map(json.hcursor.get[Int](_).toOption.get)
      for {
        _ <- insert(db, "docs", "succeeded", 1).replicateA_(3)
        _ <- insert(db, "renamed", "failed", 1).replicateA_(2)
        all <- get("", Admin)
        second <- get("?page=2&pageSize=2", Admin)
        beyond <- get("?page=9", Admin)
        old <- get("?source=renamed&pageSize=1", Admin)
        none <- get("?source=other", Admin)
        bad <- get("?page=abc", Admin)
        refused <- get("", user("bob"))
      } yield {
        (ids(all._2), paging(all._2)) shouldBe (List(5, 4, 3, 2, 1), List(5, 1, 50))
        (ids(second._2), paging(second._2)) shouldBe (List(3, 2), List(5, 2, 2))
        (ids(beyond._2), paging(beyond._2)) shouldBe (Nil, List(5, 9, 50))
        (ids(old._2), paging(old._2)) shouldBe (List(5), List(2, 1, 1))
        ids(none._2) shouldBe Nil
        bad._1 shouldBe Status.BadRequest
        refused._1 shouldBe Status.Forbidden
      }
    })
  }

  private def insert(db: DatabaseConfig, source: String, state: String, days: Int): IO[Unit] = execute(db,
    s"""INSERT INTO ingestion_runs (source, source_type, trigger, state, lock_key, started_at)
       |VALUES ('$source', 'directory', 'manual', '$state', ${IngestionLock.key(source)}, now() - INTERVAL '$days days')""".stripMargin)

  private def left(db: DatabaseConfig): IO[List[String]] =
    strings(db, "SELECT source || ' ' || state || ' ' || (extract(day FROM now() - started_at))::int FROM ingestion_runs ORDER BY id")

  "Old runs" should "be deleted, but for the last and the last successful one of each source" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(pool(db).use { ds =>
      val history = new IngestionHistory(ds)
      for {
        _ <- List("succeeded" -> 200, "succeeded_with_failures" -> 190, "running" -> 180, "failed" -> 170, "failed" -> 160)
          .traverse_ { case (state, days) => insert(db, "broken", state, days) }
        _ <- List(200, 150, 89, 1).traverse_(insert(db, "docs", "succeeded", _))
        _ <- insert(db, "gone", "running", 300)
        deleted <- List.fill(3)(history.deleteOlderThan(90, batchSize = 2)).parSequence
        left <- left(db)
      } yield {
        deleted.sum shouldBe 5
        left shouldBe List("broken succeeded_with_failures 190", "broken failed 160", "docs succeeded 89", "docs succeeded 1", "gone running 300")
      }
    })
  }

  it should "be deleted by the server soon after it starts" in withContainers { pg =>
    val db = freshDatabase(pg)
    run((for {
      ds <- pool(db)
      rag <- ragService(db)
      app <- RagboxApp.resource(testConfig(db).copy(ingestion = IngestionConfig(historyRetentionDays = 30)), ds, rag)
      supervisor <- Supervisor[IO]
    } yield (app, supervisor)).use { case (app, supervisor) =>
      List(40, 31, 29).traverse_(insert(db, "docs", "succeeded", _)) *> app.startBackgroundTasks(supervisor) *>
        eventually(left(db))(_ == List("docs succeeded 29")).void
    })
  }

  "Metrics" should "have each source's last success after a restart and from other servers" in withContainers { pg =>
    val db = freshDatabase(pg)
    val dir = handbook()
    val metrics = new AppMetrics
    run((server(db, config(db, dir)), server(db, config(db, dir), metrics = Some(metrics))).tupled.use { case (a, b) =>
      for {
        _ <- a.runSource("docs")
        // Listing nothing holds back the removal
        _ <- IO.blocking(Files.delete(dir.resolve("a.txt")))
        _ <- a.runSource("docs")
        success <- runs(a).map(_.head)
        // A later failure changes neither
        _ <- IO.blocking(Files.delete(dir))
        _ <- a.runSource("docs")
        _ <- insert(db, "unconfigured", "succeeded", 1)
        _ <- b.refreshMetrics
        text <- metrics.scrape
      } yield {
        def value(name: String) = text.linesIterator.find(_.startsWith(s"""$name{source="docs"}""")).map(_.split(' ').last.toDouble)
        success.removalsHeldBack shouldBe Some(1)
        value("ragbox_ingestion_last_success_timestamp_seconds").get shouldBe success.endedAt.get.toEpochMilli / 1000.0 +- 0.001
        value("ragbox_ingestion_removals_held_back") shouldBe Some(1)
        text should not include "unconfigured"
        text should not include """last_success_timestamp_seconds{source="gated"}"""
      }
    })
  }

  private def withEvents[A](test: (ConcurrentLinkedQueue[IngestionEvent], IngestionEvent => IO[Unit]) => A): A = {
    val events = new ConcurrentLinkedQueue[IngestionEvent]()
    test(events, e => IO(events.add(e)).void)
  }

  private val hide = "ALTER TABLE ingestion_runs RENAME TO hidden"
  private val show = "ALTER TABLE hidden RENAME TO ingestion_runs"

  "A history that cannot be written" should "change nothing about a run, and be logged" in withContainers { pg =>
    withEvents { (events, listener) =>
      val db = freshDatabase(pg)
      val (result, log, again) = run(server(db, config(db, handbook()), listener = listener).use { service =>
        LogCapture.of(classOf[IngestionService]).use(log =>
          execute(db, hide) *> service.runSource("docs").product(log.messages)
        ).flatMap { case (result, log) => execute(db, show) *> runs(service).map((result, log, _)) }
      })
      result.map(r => (r.documentsAdded, r.error)) shouldBe Some((1, None))
      events.asScala.toList.map(_.status) shouldBe List("running", "completed")
      log.filter(_.startsWith("Could not write to the ingestion history that the run of 'docs'")) should have size 2
      again shouldBe empty
    }
  }

  it should "still have the whole run if only its start could not be written" in withContainers { pg =>
    val db = freshDatabase(pg)
    val history = run((server(db, config(db, handbook())), gate(db)).tupled.use { case (service, open) =>
      for {
        _ <- execute(db, hide)
        gated <- service.runSource("gated").start
        _ <- awaitGated(db) *> execute(db, show) *> IO.sleep(500.millis)
        _ <- open *> gated.joinWithNever
        history <- runs(service)
      } yield history
    })
    history.map(r => (r.state, r.documentsAdded)) shouldBe Seq(("succeeded", Some(1)))
    java.time.Duration.between(history.head.startedAt, history.head.endedAt.get).toMillis should be >= 500L
  }

  it should "show a run whose end could not be written as interrupted, not as running" in withContainers { pg =>
    val db = freshDatabase(pg)
    val (result, history, running) = run((server(db, config(db, handbook())), gate(db)).tupled.use { case (service, open) =>
      for {
        gated <- service.runSource("gated").start
        _ <- awaitGated(db) *> execute(db, hide) *> open
        result <- gated.joinWithNever
        _ <- execute(db, show)
        history <- runs(service)
        running <- service.getStatus.map(_.running)
      } yield (result, history, running)
    })
    result.map(r => (r.documentsAdded, r.error)) shouldBe Some((1, None))
    history.map(_.state) shouldBe Seq("interrupted")
    running shouldBe false
  }
}
