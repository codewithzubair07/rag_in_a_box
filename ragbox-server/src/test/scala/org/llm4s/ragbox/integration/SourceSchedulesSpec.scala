package org.llm4s.ragbox.integration

import cats.effect.{Deferred, IO, Resource}
import cats.effect.std.Supervisor
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.parser.parse
import org.http4s._
import org.http4s.circe._
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.ingestion._
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.model.{DocumentUpsertResponse, IngestionRun}
import org.llm4s.ragbox.routes.IngestionRoutes
import org.llm4s.ragbox.service.DocumentCheck
import org.llm4s.ragbox.testkit.{MockRAGService, PgVectorFixture}
import org.llm4s.ragbox.testkit.TestAuth.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path}
import java.time.{Duration, Instant}
import scala.concurrent.duration._
import scala.util.Using

/** Schedules, follow-up runs, pausing and cancelling, on servers that share one database (issue #174). */
class SourceSchedulesSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private def run[A](io: IO[A]): A = io.timeoutAndForget(90.seconds).unsafeRunSync()

  private def execute(db: DatabaseConfig, sql: String): IO[Unit] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void)

  private def eventually[A](io: IO[A])(done: A => Boolean): IO[A] =
    (io <* IO.sleep(20.millis)).iterateUntil(done).timeout(30.seconds)

  private val dir: Path = Files.createTempDirectory("ragbox-schedules")
  Seq("a", "b", "c").foreach(n => Files.writeString(dir.resolve(s"$n.txt"), s"Text $n."))

  private def config(schedules: (String, String)*): IngestionConfig = IngestionConfig(
    enabled = true,
    sources = Seq("docs", "wiki").map(DirectorySourceConfig(_, dir.toString, Set("*.txt"))),
    sourceSchedules = schedules.map { case (source, schedule) => source -> SourceScheduleConfig(Some(schedule), Some("UTC")) }.toMap
  )

  /** Documents of a source: 50 in the index already. While `gate` is closed, storing one waits, and can be cancelled. */
  private final class Documents(val reached: Deferred[IO, Unit], val gate: Deferred[IO, Unit]) extends MockRAGService() {
    @volatile var deleted = 0
    override def upsertSourceDocument(
      sourceId: String, documentId: String, content: String, metadata: Map[String, String], outdated: Map[String, String] => Boolean, check: DocumentCheck
    ): IO[DocumentUpsertResponse] = reached.complete(()) *> gate.get.as(DocumentUpsertResponse(documentId, 1, "created", "ok"))
    override def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = IO.pure((1 to 50).map(n => s"old-$n"))
    override def deleteDocument(documentId: String, check: DocumentCheck): IO[Unit] = IO { deleted += 1 }
  }

  private def documents(open: Boolean): IO[Documents] =
    (Deferred[IO, Unit], Deferred[IO, Unit]).mapN(new Documents(_, _)).flatTap(d => IO.whenA(open)(d.gate.complete(()).void))

  private final class Server(val service: IngestionService, val schedules: IngestionSchedules, config: IngestionConfig) {
    /** Its schedule, while in use. */
    def scheduling: Resource[IO, Unit] = Supervisor[IO].evalMap(IngestionScheduler(service, schedules, config, 100.millis).start)

    def call(method: Method, path: String, body: Option[String] = None, as: Principal = Admin): IO[(Status, Json)] = {
      val request = Request[IO](method, Uri.unsafeFromString(s"/api/v1/ingest/$path"))
      IngestionRoutes.routes(service).asPrincipal(as).orNotFound
        .run(body.fold(request)(b => request.withEntity(parse(b).toOption.get))).flatMap(r => r.as[Json].map(r.status -> _))
    }

    def runs: IO[Seq[IngestionRun]] = service.listRuns(None, 100, 0).map(_._1)
    def state(source: String): IO[SourceSchedule] = schedules.read(Seq(source)).map(_._2.head)
  }

  private def server(
    db: DatabaseConfig, documents: Documents, config: IngestionConfig = config(), metrics: Option[AppMetrics] = None
  ): Resource[IO, Server] =
    pool(db, maxPoolSize = 4).evalMap { ds =>
      val schedules = new PgIngestionSchedules(ds)
      val service = IngestionService(
        documents, config, lock = IngestionLock.forDatabase(db), metrics = metrics, history = Some(new IngestionHistory(ds)), schedules = Some(schedules)
      )
      service.registerSchedules.as(new Server(service, schedules, config))
    }

  private final case class Claim(due: Instant, waited: Boolean, at: Instant)

  private def readClaims(db: DatabaseConfig): IO[List[Claim]] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      val rs = stmt.executeQuery("SELECT * FROM claims ORDER BY claimed_at")
      Iterator.continually(rs).takeWhile(_.next()).map(r => Claim(r.getTimestamp(1).toInstant, r.getBoolean(2), r.getTimestamp(3).toInstant)).toList
    }))

  private def makeDue(db: DatabaseConfig, source: String, ago: String = "0s"): IO[Unit] =
    execute(db, s"UPDATE ingestion_schedules SET next_due_at = now() - INTERVAL '$ago' WHERE source = '$source'")

  "Two servers" should "run each due time of an interval once, however short the run" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config("docs" -> "1s")
    val (first, claims, last, runs) = run(documents(open = true).flatMap(d => (server(db, d, cfg), server(db, d, cfg)).tupled.use { case (a, b) =>
      for {
        first <- a.state("docs")
        // Whenever a due time was claimed or a run began to wait: a slow machine skips due times, and answers several with one run
        _ <- execute(db,
          """CREATE TABLE claims (due TIMESTAMPTZ, waited BOOLEAN, claimed_at TIMESTAMPTZ);
            |CREATE FUNCTION note_claim() RETURNS trigger LANGUAGE plpgsql AS
            |  $$ BEGIN INSERT INTO claims VALUES (NEW.counted_from, OLD.waiting IS NOT NULL, now()); RETURN NULL; END $$;
            |CREATE TRIGGER note_claim AFTER UPDATE ON ingestion_schedules FOR EACH ROW
            |  WHEN (NEW.counted_from <> OLD.counted_from OR (OLD.waiting IS NULL AND NEW.waiting IS NOT NULL))
            |  EXECUTE FUNCTION note_claim()""".stripMargin)
        _ <- (a.scheduling, b.scheduling).tupled.surround(eventually(b.runs)(_.size >= 4))
        // What was claimed last may not have begun
        last <- b.state("docs")
        runs <- a.runs
        claims <- readClaims(db)
      } yield (first, claims, last, runs)
    }))
    runs.map(r => (r.source, r.trigger)).distinct shouldBe Seq(("docs", "schedule"))
    runs.size + last.waiting.size shouldBe claims.count(!_.waited)
    // Each is claimed once, and none is skipped that was still to come at the claim before
    claims.map(_.due) shouldBe first.nextDue.toList ++
      claims.init.map(c => first.countedFrom.plusSeconds(Duration.between(first.countedFrom, c.at).toSeconds + 1))
  }

  they should "run the due time of a cron schedule once" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config("docs" -> "0 2 * * *")
    run(documents(open = true).flatMap(d => (server(db, d, cfg), server(db, d, cfg)).tupled.use { case (a, b) =>
      (a.scheduling, b.scheduling).tupled.surround(for {
        _ <- makeDue(db, "docs")
        _ <- eventually(a.runs)(_.nonEmpty)
        _ <- IO.sleep(1.second)
        runs <- b.runs
        states <- List(a, b).traverse(_.service.getStatus)
      } yield {
        runs.map(r => (r.source, r.trigger, r.state)) shouldBe Seq(("docs", "schedule", "succeeded"))
        // The removal limit stays
        (runs.head.removalsHeldBack, d.deleted) shouldBe (Some(50), 0)
        states.distinct should have size 1
        states.head.nextScheduledRun.get.toString should endWith("T02:00:00Z")
      })
    }))
  }

  "Triggers during a run" should "give one more run, on whichever server they arrive, and none give none" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(documents(open = false).flatMap(d => (server(db, d), server(db, d)).tupled.use { case (a, b) =>
      (a.scheduling, b.scheduling).tupled.surround(for {
        first <- a.service.runSource("docs").start
        _ <- d.reached.get
        refused <- b.call(Method.POST, "run/docs")
        both <- b.call(Method.POST, "run/docs?followUp=true&maxRemovals=5")
        _ <- makeDue(db, "docs")
        answers <- (1 to 10).toList.parTraverse(n => (if (n % 2 == 0) a else b).call(Method.POST, "run/docs?followUp=true"))
        waiting <- b.call(Method.GET, "sources")
        during <- a.runs
        _ <- d.gate.complete(())
        _ <- first.joinWithNever
        _ <- eventually(a.runs)(_.size == 2)
        _ <- IO.sleep(1.second)
        after <- a.runs
        // Nothing to follow
        free <- b.call(Method.POST, "run/docs?followUp=true")
        _ <- IO.sleep(1.second)
        last <- a.runs
      } yield {
        refused._1 shouldBe Status.Conflict
        both._1 shouldBe Status.BadRequest
        answers.map(_._1).distinct shouldBe List(Status.Accepted)
        waiting._2.hcursor.downN(0).downField("schedule").get[Boolean]("waiting") shouldBe Right(true)
        during should have size 1
        after.map(r => (r.source, r.trigger, r.state)) shouldBe Seq(("docs", "manual", "succeeded"), ("docs", "manual", "succeeded"))
        after.head.startedAt.isBefore(after.last.endedAt.get) shouldBe false
        free._1 shouldBe Status.Ok
        last should have size 3
      })
    }))
  }

  "A trigger as the run ends" should "not be lost, nor answered twice" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(documents(open = true).flatMap(d => server(db, d).use { a =>
      for {
        // Refused while the run held the lock, but stored after it ended
        _ <- a.service.requestRun("docs")
        _ <- a.scheduling.surround(eventually(a.runs)(_.size == 1) *> IO.sleep(500.millis))
        one <- a.runs
        // Stored just before another run begins, which then sees all there was to see
        _ <- a.service.requestRun("docs")
        _ <- a.service.runSource("docs")
        _ <- a.scheduling.surround(IO.sleep(500.millis))
        two <- a.runs
      } yield (one.size, two.size) shouldBe (1, 2)
    }))
  }

  "A run whose server dies" should "begin on another server if it had not begun, and else be interrupted until the next due time" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config("docs" -> "0 2 * * *")
    run(documents(open = true).flatMap(d => (server(db, d, cfg), server(db, d, cfg)).tupled.use { case (a, b) =>
      for {
        _ <- makeDue(db, "docs")
        claimed <- a.schedules.change("docs")(_.claimed(_, runMissed = false))
        _ <- b.scheduling.surround(eventually(b.runs)(_.exists(_.endedAt.isDefined)))
        _ <- makeDue(db, "docs") *> a.schedules.change("docs")(_.claimed(_, runMissed = false))
        _ <- pool(db).use(new IngestionHistory(_).startedWaiting("docs", "directory", IngestionTrigger.Schedule))
        _ <- b.scheduling.surround(IO.sleep(500.millis))
        runs <- b.runs
      } yield {
        claimed.waiting shouldBe Some(IngestionTrigger.Schedule)
        runs.map(_.state) shouldBe Seq("interrupted", "succeeded")
      }
    }))
  }

  "The schedule" should "go on after its connections were lost" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config("docs" -> "0 2 * * *")
    run(documents(open = true).flatMap(d => server(db, d, cfg).use(a => a.scheduling.surround(for {
      _ <- execute(db, "ALTER TABLE ingestion_schedules RENAME TO hidden") *> IO.sleep(500.millis)
      _ <- execute(db, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()")
      _ <- execute(db, "ALTER TABLE hidden RENAME TO ingestion_schedules")
      _ <- makeDue(db, "docs")
      runs <- eventually(a.runs.handleError(_ => Nil))(_.nonEmpty)
    } yield runs should have size 1))))
  }

  it should "skip what was missed, or run it once, and wait for room on the server" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config("docs" -> "0 2 * * *", "wiki" -> "0 2 * * *").copy(maxConcurrentRuns = 1)
    run((documents(open = false), documents(open = true)).tupled.flatMap { case (closed, open) =>
      for {
        _ <- server(db, open, cfg).use(_ => makeDue(db, "docs", "3 hours"))
        skipped <- server(db, open, cfg).use(s => s.scheduling.surround(eventually(s.state("docs"))(!_.nextDue.exists(_.isBefore(java.time.Instant.now()))) *> s.runs))
        _ <- makeDue(db, "docs", "3 hours")
        _ <- server(db, closed, cfg.copy(runMissed = true)).use(s => s.scheduling.surround(for {
          _ <- closed.reached.get
          _ <- makeDue(db, "wiki")
          waiting <- eventually(s.state("wiki"))(_.waiting.isDefined) *> IO.sleep(300.millis) *> s.runs
          _ <- closed.gate.complete(())
          done <- eventually(s.runs)(_.count(_.endedAt.isDefined) == 2)
        } yield {
          skipped shouldBe Nil
          waiting.map(_.source) shouldBe Seq("docs")
          done.map(_.source) shouldBe Seq("wiki", "docs")
        }))
      } yield ()
    })
  }

  "A paused source" should "stay paused after a restart and on another server, but run when asked" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config("docs" -> "1s")
    val metrics = new AppMetrics
    run(documents(open = true).flatMap(d => for {
      paused <- server(db, d, cfg).use(_.call(Method.POST, "sources/docs/pause"))
      _ <- (server(db, d, cfg), server(db, d, cfg, Some(metrics))).tupled.use { case (a, b) =>
        (a.scheduling, b.scheduling).tupled.surround(for {
          _ <- IO.sleep(2500.millis)
          startup <- a.service.runAll(IngestionTrigger.Startup)
          none <- a.runs.map(_.filter(_.source == "docs"))
          status <- b.call(Method.GET, "status")
          _ <- b.service.refreshMetrics
          text <- metrics.scrape
          asked <- a.call(Method.POST, "run/docs")
          resumed <- a.call(Method.POST, "sources/docs/resume")
          _ <- eventually(b.runs)(_.exists(r => r.source == "docs" && r.trigger == "schedule"))
        } yield {
          paused._1 shouldBe Status.Ok
          startup.map(_.sourceName) shouldBe Seq("wiki")
          none shouldBe Nil
          val docs = status._2.hcursor.downField("sources").downN(0).downField("schedule")
          (docs.get[Boolean]("paused"), docs.get[Option[String]]("nextRun"), docs.get[String]("schedule")) shouldBe (Right(true), Right(None), Right("1s"))
          status._2.hcursor.get[Option[String]]("nextScheduledRun") shouldBe Right(None)
          text should include("""ragbox_ingestion_paused{source="docs"} 1.0""")
          text should include("""ragbox_ingestion_paused{source="wiki"} 0.0""")
          asked._1 shouldBe Status.Ok
          resumed._2.hcursor.downField("schedule").get[Boolean]("paused") shouldBe Right(false)
        })
      }
    } yield ()))
  }

  "A schedule set through the API" should "apply on every server, survive restarts, and go back to the configured one" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config().copy(schedule = Some("daily"), scheduleTimeZone = Some("Europe/London"))
    run(documents(open = true).flatMap { d =>
      def schedule(json: Json) = json.hcursor.downField("schedule")
      def summary(json: Json) = {
        val s = schedule(json)
        (s.get[String]("schedule").toOption.get, s.get[String]("timeZone").toOption.get, s.get[Option[String]]("origin").toOption.get,
          s.downField("configured").get[String]("schedule").toOption.get)
      }
      def docs(s: Server) = s.call(Method.GET, "sources").map(_._2.asArray.get.head)
      def put(s: Server, body: String, path: String = "docs", as: Principal = Admin) = s.call(Method.PUT, s"sources/$path/schedule", Some(body), as)
      for {
        _ <- (server(db, d, cfg), server(db, d, cfg)).tupled.use { case (a, b) =>
          for {
            before <- docs(b)
            bad <- put(a, """{"schedule": "often"}""")
            badZone <- put(a, """{"schedule": "daily", "timeZone": "Mars"}""")
            missing <- put(a, """{"schedule": "daily"}""", "other")
            refused <- List(
              put(a, """{"schedule": "1h"}""", as = user("bob")),
              a.call(Method.POST, "sources/docs/pause", as = user("bob")), a.call(Method.POST, "run/docs/cancel", as = user("bob"))
            ).sequence
            set <- put(a, """{"schedule": "0 5 * * *", "timeZone": "UTC"}""")
            seen <- docs(b)
            same <- put(b, """{"schedule": "0 0 * * *"}""")
            off <- put(b, """{"schedule": "off"}""")
            ownSchedules <- List(a, b).traverse(_.state("wiki"))
          } yield {
            summary(before) shouldBe ("daily", "Europe/London", Some("default"), "daily")
            List(bad, badZone).map(_._1).distinct shouldBe List(Status.BadRequest)
            missing._1 shouldBe Status.NotFound
            refused.map(_._1).distinct shouldBe List(Status.Forbidden)
            summary(set._2) shouldBe ("0 5 * * *", "UTC", Some("api"), "daily")
            schedule(set._2).get[String]("nextRun").toOption.get should endWith("T05:00:00Z")
            seen shouldBe set._2
            // The configured schedule in other words
            summary(same._2) shouldBe summary(before)
            schedule(off._2).get[Option[String]]("nextRun") shouldBe Right(None)
            ownSchedules.map(_.changed) shouldBe List(None, None)
          }
        }
        _ <- server(db, d, cfg.copy(schedule = Some("6h"))).use(s => for {
          restarted <- docs(s)
          back <- s.call(Method.DELETE, "sources/docs/schedule")
        } yield {
          summary(restarted) shouldBe ("off", "Europe/London", Some("api"), "6h")
          summary(back._2) shouldBe ("6h", "Europe/London", Some("default"), "6h")
        })
        _ <- server(db, d, cfg.copy(sources = cfg.sources.map { case s: DirectorySourceConfig => s.copy(enabled = false); case s => s })).use(s => for {
          disabled <- s.call(Method.POST, "sources/docs/pause")
          source <- docs(s)
        } yield {
          disabled._1 shouldBe Status.Conflict
          source.hcursor.get[Option[Json]]("schedule") shouldBe Right(None)
        })
      } yield ()
    })
  }

  "Cancelling a run" should "work from another server, and remove nothing" in withContainers { pg =>
    val db = freshDatabase(pg)
    val metrics = new AppMetrics
    run(documents(open = false).flatMap(d => (server(db, d, metrics = Some(metrics)), server(db, d)).tupled.use { case (a, b) =>
      for {
        idle <- b.call(Method.POST, "run/docs/cancel")
        unknown <- b.call(Method.POST, "run/other/cancel")
        request <- a.call(Method.POST, "run/docs").start
        _ <- d.reached.get
        asked <- b.call(Method.POST, "run/docs/cancel")
        result <- request.joinWithNever
        runs <- b.runs
        running <- b.service.getStatus.map(_.running)
        text <- metrics.scrape
        _ <- d.gate.complete(())
        again <- b.call(Method.POST, "run/docs")
      } yield {
        (idle._1, unknown._1, asked._1) shouldBe (Status.Conflict, Status.NotFound, Status.Accepted)
        result._2.hcursor.get[String]("error").toOption.get should include("cancelled")
        (result._2.hcursor.get[Boolean]("cancelled"), again._2.hcursor.get[Boolean]("cancelled")) shouldBe (Right(true), Right(false))
        runs.map(r => (r.state, r.endedAt.isDefined, r.documentsAdded, r.error)) shouldBe
          Seq(("cancelled", true, None, Some("The run was cancelled by an administrator")))
        running shouldBe false
        d.deleted shouldBe 0
        text should include("""ragbox_ingestion_runs_total{outcome="cancelled",source="docs"} 1.0""")
        again._1 shouldBe Status.Ok
      }
    }))
  }

  it should "work while the source waits for its turn in a run of all, also if its last run was interrupted" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(documents(open = false).flatMap(d => (server(db, d, config().copy(maxConcurrentRuns = 1)), server(db, d)).tupled.use { case (a, b) =>
      for {
        _ <- pool(db).use(new IngestionHistory(_).started("wiki", "directory", IngestionTrigger.Manual))
        request <- a.call(Method.POST, "run").start
        _ <- d.reached.get
        during <- b.runs
        asked <- b.call(Method.POST, "run/wiki/cancel")
        _ <- d.gate.complete(())
        results <- request.joinWithNever
        runs <- b.runs
      } yield {
        during.map(r => (r.source, r.state)) shouldBe Seq(("wiki", "running"), ("docs", "running"), ("wiki", "interrupted"))
        asked._1 shouldBe Status.Accepted
        results._2.asArray.get.map(_.hcursor).map(c => (c.get[String]("sourceName"), c.get[Boolean]("cancelled"), c.get[Int]("documentsAdded"))) shouldBe
          Seq((Right("docs"), Right(false), Right(3)), (Right("wiki"), Right(true), Right(0)))
        runs.map(r => (r.source, r.state)) shouldBe Seq(("wiki", "cancelled"), ("docs", "succeeded"), ("wiki", "interrupted"))
      }
    }))
  }

  "A run of all sources" should "leave none running in the history if its server stops" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(documents(open = false).flatMap(d => server(db, d, config().copy(maxConcurrentRuns = 1)).use { a =>
      for {
        request <- a.service.runAll().start
        _ <- d.reached.get
        _ <- request.cancel
        runs <- a.runs
      } yield runs.map(r => (r.source, r.state)) shouldBe Seq(("wiki", "cancelled"), ("docs", "cancelled"))
    }))
  }

  "A run at startup" should "be the one that makes up for a missed run" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config("docs" -> "0 2 * * *").copy(runMissed = true)
    run(documents(open = false).flatMap(d => for {
      _ <- server(db, d, cfg).use(_ => makeDue(db, "docs", "3 hours"))
      _ <- server(db, d, cfg).use(a => for {
        startup <- a.service.runAll(IngestionTrigger.Startup).start
        _ <- d.reached.get
        // The schedule looks while it runs
        _ <- a.scheduling.surround(IO.sleep(500.millis) *> d.gate.complete(()) *> startup.joinWithNever *> IO.sleep(500.millis))
        runs <- a.runs
        next <- a.state("docs")
      } yield {
        runs.map(r => (r.source, r.trigger)).toSet shouldBe Set(("docs", "startup"), ("wiki", "startup"))
        runs should have size 2
        (next.waiting, next.nextDue.exists(_.isAfter(java.time.Instant.now()))) shouldBe (None, true)
      })
    } yield ()))
  }

  "Stopping a server" should "cancel its runs of several sources, whose locks are free then" in withContainers { pg =>
    val db = freshDatabase(pg)
    val cfg = config("docs" -> "0 2 * * *", "wiki" -> "0 2 * * *")
    run(documents(open = false).flatMap(d => (server(db, d, cfg), server(db, d, cfg)).tupled.use { case (a, b) =>
      for {
        _ <- a.scheduling.surround(makeDue(db, "docs") *> makeDue(db, "wiki") *>
          eventually(b.service.getStatus)(_.sources.values.forall(_.running)) *> eventually(b.runs)(_.size == 2))
        runs <- b.runs
        status <- b.service.getStatus
      } yield {
        runs.map(r => (r.source, r.state)).toSet shouldBe Set(("docs", "cancelled"), ("wiki", "cancelled"))
        status.running shouldBe false
      }
    }))
  }
}
