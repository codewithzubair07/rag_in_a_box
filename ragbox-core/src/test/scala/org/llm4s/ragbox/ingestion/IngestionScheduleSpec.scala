package org.llm4s.ragbox.ingestion

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Supervisor
import cats.effect.testkit.TestControl
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all._
import org.llm4s.ragbox.testkit.InMemorySchedules
import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{Instant, ZoneId, ZoneOffset}
import scala.concurrent.duration._

class IngestionScheduleSpec extends AsyncFlatSpec with AsyncIOSpec with Matchers {

  private val utc = ZoneOffset.UTC
  private def at(iso: String): Instant = Instant.parse(iso)
  private def parse(s: String, zone: ZoneId = utc): IngestionSchedule =
    IngestionSchedule.parse(s, zone).fold(e => fail(e), identity)

  "IngestionSchedule.parse" should "read a daily cron as midnight, not 24h from startup" in {
    parse("0 0 * * *").nextRun(at("2026-03-10T15:42:00Z")) shouldBe Some(at("2026-03-11T00:00:00Z"))
    parse("daily").nextRun(at("2026-03-10T15:42:00Z")) shouldBe Some(at("2026-03-11T00:00:00Z"))
  }

  it should "use UNIX day-of-week numbering (Sunday = 0)" in {
    // 2026-03-10 is a Tuesday
    parse("30 2 * * 0").nextRun(at("2026-03-10T00:00:00Z")) shouldBe Some(at("2026-03-15T02:30:00Z"))
    parse("weekly").nextRun(at("2026-03-10T00:00:00Z")) shouldBe Some(at("2026-03-15T00:00:00Z"))
    parse("0 9 * * 1-5").nextRun(at("2026-03-13T10:00:00Z")) shouldBe Some(at("2026-03-16T09:00:00Z")) // Fri -> Mon
  }

  it should "support steps, lists and ranges" in {
    parse("*/15 * * * *").nextRun(at("2026-03-10T10:07:00Z")) shouldBe Some(at("2026-03-10T10:15:00Z"))
    parse("0 6,18 * * *").nextRun(at("2026-03-10T07:00:00Z")) shouldBe Some(at("2026-03-10T18:00:00Z"))
    parse("hourly").nextRun(at("2026-03-10T10:00:00Z")) shouldBe Some(at("2026-03-10T11:00:00Z"))
  }

  it should "evaluate cron in the configured time zone" in {
    parse("0 2 * * *", ZoneId.of("Europe/Berlin")).nextRun(at("2026-07-01T12:00:00Z")) shouldBe
      Some(at("2026-07-02T00:00:00Z")) // 02:00 CEST
  }

  it should "read durations as intervals" in {
    parse("30m") shouldBe IngestionSchedule.Every(30.minutes)
    parse("6h").nextRun(at("2026-03-10T10:00:00Z")) shouldBe Some(at("2026-03-10T16:00:00Z"))
    parse("1d") shouldBe IngestionSchedule.Every(1.day)
  }

  it should "reject invalid schedules instead of ignoring them" in {
    Seq("", "every day", "0 0 * *", "0 0 * * * *", "61 * * * *", "0 25 * * *", "0m", "0 0 31 2 *").foreach { s =>
      withClue(s"'$s': ") {
        IngestionSchedule.parse(s, utc).left.toOption.get should include("Invalid ingestion schedule")
      }
    }
    succeed
  }

  it should "have no run at a time that the change to summer time skips, and one at a time that the change back repeats" in {
    val berlin = ZoneId.of("Europe/Berlin")
    def runs(s: String, from: String, count: Int) =
      Iterator.iterate(at(from))(t => parse(s, berlin).nextRun(t).get).slice(1, count + 1).toList
    // 2026-03-29: 02:00 becomes 03:00. 2026-10-25: 03:00 becomes 02:00
    runs("30 2 * * *", "2026-03-28T00:00:00Z", 2) shouldBe List(at("2026-03-28T01:30:00Z"), at("2026-03-30T00:30:00Z"))
    runs("30 2 * * *", "2026-10-24T12:00:00Z", 2).last shouldBe at("2026-10-26T01:30:00Z")
    // The others do not move, and hourly ones go on every hour
    runs("0 4 * * *", "2026-10-24T12:00:00Z", 2) shouldBe List(at("2026-10-25T03:00:00Z"), at("2026-10-26T03:00:00Z"))
    runs("0 * * * *", "2026-10-24T23:30:00Z", 3) shouldBe List(at("2026-10-25T00:00:00Z"), at("2026-10-25T01:00:00Z"), at("2026-10-25T02:00:00Z"))
  }

  it should "have no runs when it is off, and refuse what does not fit an interval" in {
    parse(" Off ").nextRun(at("2026-03-10T10:00:00Z")) shouldBe None
    IngestionSchedule.parse("999999999d", utc).isLeft shouldBe true
  }

  "A source's schedule" should "count intervals from the last due time, whatever happens in between" in {
    val start = at("2026-03-10T10:00:00Z")
    val s = SourceSchedule("s", ScheduleSetting.Off, None, paused = false, start, None, None).configuredAs(ScheduleSetting("6h", "UTC"), start)
    s.nextDue shouldBe Some(at("2026-03-10T16:00:00Z"))
    // Seen late: the next one does not move
    val claimed = s.claimed(at("2026-03-10T16:00:30Z"), runMissed = false)
    (claimed.nextDue, claimed.waiting) shouldBe (Some(at("2026-03-10T22:00:00Z")), Some(IngestionTrigger.Schedule))
    claimed.claimed(at("2026-03-10T16:00:31Z"), runMissed = false) shouldBe claimed
    // A restart with the same configuration changes nothing, also if the due time has passed
    claimed.configuredAs(ScheduleSetting("6h", "UTC"), at("2026-03-12T00:00:00Z")) shouldBe claimed
    // A new interval: at most one from now, and at once for nobody
    claimed.configuredAs(ScheduleSetting("1h", "UTC"), at("2026-03-10T19:20:00Z")).nextDue shouldBe Some(at("2026-03-10T20:00:00Z"))
    claimed.configuredAs(ScheduleSetting("0 3 * * *", "Europe/Berlin"), at("2026-03-10T19:20:00Z")).nextDue shouldBe Some(at("2026-03-11T02:00:00Z"))
  }

  it should "be the changed one until that is taken back or is the configured one, also if the configuration changes" in {
    val now = at("2026-03-10T10:00:00Z")
    val daily = ScheduleSetting("daily", "UTC")
    val s = SourceSchedule("s", ScheduleSetting.Off, None, paused = false, now, None, None).configuredAs(daily, now)
    val changed = s.changedTo(Some(ScheduleSetting("1h", "UTC")), now)
    changed.nextDue shouldBe Some(at("2026-03-10T11:00:00Z"))
    val reconfigured = changed.configuredAs(ScheduleSetting("2h", "UTC"), now)
    (reconfigured.effective.schedule, reconfigured.nextDue) shouldBe ("1h", changed.nextDue)
    reconfigured.changedTo(None, now).nextDue shouldBe Some(at("2026-03-10T12:00:00Z"))
    changed.changedTo(Some(ScheduleSetting("0 0 * * *", "UTC")), now) shouldBe s
    changed.changedTo(Some(ScheduleSetting("off", "UTC")), now).nextDue shouldBe None
  }

  it should "have no due time while it is paused, and go on with the next one" in {
    val now = at("2026-03-10T10:00:00Z")
    val s = SourceSchedule("s", ScheduleSetting.Off, None, paused = false, now, None, None).configuredAs(ScheduleSetting("1h", "UTC"), now)
    val paused = s.copy(waiting = Some(IngestionTrigger.Schedule)).pausedAs(true, now)
    (paused.nextDue, paused.waiting) shouldBe (None, None)
    s.requested.pausedAs(true, now).waiting shouldBe Some(IngestionTrigger.Manual)
    val later = at("2026-03-12T10:20:00Z")
    paused.claimed(later, runMissed = true) shouldBe paused
    paused.configuredAs(ScheduleSetting("2h", "UTC"), later).nextDue shouldBe None
    paused.pausedAs(false, later).nextDue shouldBe Some(at("2026-03-12T11:00:00Z"))
  }

  /** Servers that share `schedules` and a lock, each with its scheduler; a run takes `duration`. Records when runs begin. */
  private final class Cluster(val schedules: InMemorySchedules, val runs: Ref[IO, Vector[Instant]], duration: Instant => IO[Unit]) {
    val lock: IngestionLock = IngestionLock.inProcess

    def run(source: String): IO[Unit] = lock.tryLock(Seq(source)).use(held =>
      IO.whenA(held.nonEmpty)(schedules.begin(source).flatMap(IO.whenA(_)(IO.realTimeInstant.flatMap(now => runs.update(_ :+ now) *> duration(now))))))

    def server(runMissed: Boolean = false, run: (String, IngestionTrigger) => IO[Unit] = (s, _) => run(s)): Resource[IO, Unit] =
      Supervisor[IO].evalMap(new IngestionScheduler(schedules, Seq("s"), run, runMissed).start)
  }

  private def cluster(
    schedule: String,
    zone: String = "UTC",
    duration: Instant => IO[Unit] = _ => IO.unit,
    clock: IO[Instant] = IO.realTimeInstant
  ): IO[Cluster] =
    Ref.of[IO, Vector[Instant]](Vector.empty).map(new Cluster(new InMemorySchedules(clock), _, duration)).flatTap(_.schedules.configure("s", schedule, zone))

  private def seconds(from: Instant, to: Instant): Long = java.time.Duration.between(from, to).toSeconds

  // TestControl's clock starts at the epoch (1970-01-01T00:00Z, a Thursday)
  "IngestionScheduler" should "run on the cron schedule, against the clock" in {
    val program = cluster("30 2 * * *").flatMap(c => c.server().surround(IO.sleep(3.days) *> c.runs.get.product(c.schedules.read(Seq("s")))))
    TestControl.executeEmbed(program).asserting { case (ran, (_, state)) =>
      ran shouldBe Vector(at("1970-01-01T02:30:00Z"), at("1970-01-02T02:30:00Z"), at("1970-01-03T02:30:00Z"))
      state.map(_.nextDue) shouldBe Seq(Some(at("1970-01-04T02:30:00Z")))
    }
  }

  it should "keep its schedule when a run fails, and run once after a run that overruns" in {
    val program = cluster("0 * * * *", duration = now =>
      if (now == at("1970-01-01T01:00:00Z")) IO.raiseError(new RuntimeException("boom"))
      else if (now == at("1970-01-01T02:00:00Z")) IO.sleep(150.minutes) // overruns 03:00 and 04:00
      else IO.unit
    ).flatMap(c => c.server().surround(IO.sleep(6.hours + 1.minute) *> c.runs.get))
    TestControl.executeEmbed(program).asserting { ran =>
      ran.patch(2, Nil, 1) shouldBe Vector("01", "02", "05", "06").map(h => at(s"1970-01-01T$h:00:00Z"))
      seconds(at("1970-01-01T04:30:00Z"), ran(2)) should (be >= 0L and be <= 5L)
    }
  }

  it should "run once after another run that was in progress when runs came due, and not if none did" in {
    def program(held: FiniteDuration) = cluster("10m").flatMap(c =>
      c.server().surround(c.lock.tryLock(Seq("s")).surround(IO.sleep(held)) *> IO.sleep(1.minute) *> c.runs.get))
    for {
      after <- TestControl.executeEmbed(program(35.minutes))
      none <- TestControl.executeEmbed(program(5.minutes))
    } yield {
      after should have size 1
      seconds(at("1970-01-01T00:35:00Z"), after.head) should (be >= 0L and be <= 5L)
      none shouldBe empty
    }
  }

  it should "run a cron schedule in the configured INGEST_SCHEDULE_TZ" in {
    // 02:30 in New York (UTC-5 in January) is 07:30 UTC
    val setting = IngestionConfig(schedule = Some("30 2 * * *"), scheduleTimeZone = Some("America/New_York")).scheduleOf("s")
    val program = cluster(setting.schedule, setting.timeZone).flatMap(c => c.server().surround(IO.sleep(2.days) *> c.runs.get))
    TestControl.executeEmbed(program).asserting { ran =>
      ran shouldBe Vector(at("1970-01-01T07:30:00Z"), at("1970-01-02T07:30:00Z"))
      setting.parsed.map(_.describe).toOption.get should include("America/New_York")
    }
  }

  "Several servers" should "run each due time once, for cron and intervals, however short the run and whenever they start" in {
    def program(schedule: String) = cluster(schedule).flatMap { c =>
      // The third starts at a due time, the first is replaced
      c.server().surround(IO.sleep(100.minutes)).start *> c.server().surround(
        IO.sleep(1.hour) *> c.server().surround(IO.sleep(1.hour + 1.minute) *> c.runs.get))
    }
    val expected = (1 to 4).map(n => at("1970-01-01T00:00:00Z").plusSeconds(n * 1800L))
    for {
      cron <- TestControl.executeEmbed(program("*/30 * * * *"))
      interval <- TestControl.executeEmbed(program("30m"))
    } yield {
      cron shouldBe expected
      interval shouldBe expected
    }
  }

  they should "go by the database's clock, not their own" in {
    // Theirs is 25 minutes behind it
    val program = cluster("0 * * * *", clock = IO.realTimeInstant.map(_.plusSeconds(1500))).flatMap(c =>
      (c.server(), c.server()).tupled.surround(IO.sleep(2.hours) *> c.runs.get))
    TestControl.executeEmbed(program).asserting(_ shouldBe Vector(at("1970-01-01T00:35:00Z"), at("1970-01-01T01:35:00Z")))
  }

  they should "take over a run whose server died after it claimed the due time" in {
    val program = cluster("30m").flatMap { c =>
      // It claims, and then never begins the run
      c.server(run = (_, _) => IO.never).surround(IO.sleep(30.minutes + 1.second)) *>
        c.runs.get.product(IO.sleep(5.minutes) *> c.server().surround(IO.sleep(1.minute) *> c.runs.get))
    }
    TestControl.executeEmbed(program).asserting { case (before, after) =>
      before shouldBe empty
      after shouldBe Vector(at("1970-01-01T00:35:01Z"))
    }
  }

  "A due time that passed while no server was running" should "be skipped, or made up for by one run, as configured" in {
    def program(runMissed: Boolean) = cluster("1h").flatMap(c =>
      IO.sleep(3.hours + 10.minutes) *> c.server(runMissed).surround(IO.sleep(1.hour) *> c.runs.get))
    for {
      skipped <- TestControl.executeEmbed(program(runMissed = false))
      made <- TestControl.executeEmbed(program(runMissed = true))
    } yield {
      skipped shouldBe Vector(at("1970-01-01T04:00:00Z"))
      made shouldBe Vector(at("1970-01-01T03:10:00Z"), at("1970-01-01T04:00:00Z"))
    }
  }

  "The scheduler" should "go on after the database was away" in {
    val program = cluster("30m").flatMap(c => c.server().surround(for {
      _ <- IO.sleep(29.minutes) *> IO { c.schedules.down = true } *> IO.sleep(80.seconds) *> IO { c.schedules.down = false }
      _ <- IO.sleep(30.minutes)
      ran <- c.runs.get
    } yield ran))
    TestControl.executeEmbed(program).asserting { ran =>
      ran should have size 2
      seconds(at("1970-01-01T00:30:20Z"), ran.head) should (be >= 0L and be <= 5L)
      ran.last shouldBe at("1970-01-01T01:00:00Z")
    }
  }

  it should "run the other sources while the due time of one cannot be claimed, and try again every few seconds" in {
    val program = for {
      schedules <- IO(new InMemorySchedules(IO.realTimeInstant))
      _ <- Seq("a", "b").traverse_(schedules.configure(_, "30m"))
      _ <- IO { schedules.broken = Some("a") }
      runs <- IO.ref(Vector.empty[String])
      scheduler = new IngestionScheduler(schedules, Seq("a", "b"), (source, _) => schedules.begin(source).flatMap(IO.whenA(_)(runs.update(_ :+ source))))
      _ <- Supervisor[IO].use(scheduler.start(_) *> IO.sleep(30.minutes + 58.seconds))
      ran <- runs.get
    } yield (ran, schedules.refused.get)
    TestControl.executeEmbed(program).asserting { case (ran, refused) =>
      ran shouldBe Vector("b")
      refused should (be >= 10 and be <= 13)
    }
  }
}
