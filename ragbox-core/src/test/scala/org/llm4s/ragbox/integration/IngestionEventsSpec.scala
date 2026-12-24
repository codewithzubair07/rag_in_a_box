package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import com.dimafeng.testcontainers.GenericContainer
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.ingestion.{IngestionEvent, IngestionEvents}
import org.llm4s.ragbox.testkit.PgVectorFixture
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using

/** Ingestion events between servers on one database (issue #187). */
class IngestionEventsSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private final class Server(val events: IngestionEvents) {
    private val queue = new ConcurrentLinkedQueue[IngestionEvent]
    def received: List[IngestionEvent] = queue.asScala.toList.filterNot(_.source.startsWith("probe"))

    /** Fails for an event of the source `refused`. */
    def receive(event: IngestionEvent): IO[Unit] = IO.raiseWhen(event.source == "refused")(new RuntimeException("refused")) *> IO(queue.add(event)).void

    /** Until an event of `other` arrives, and with it all that it sent before. */
    def catchUpWith(other: Server): IO[Unit] = IO.randomUUID.map(id => s"probe-$id").flatMap(probe =>
      (other.events.publish(IngestionEvent.started(probe)) *> IO.sleep(50.millis)).untilM_(IO(queue.asScala.exists(_.source == probe))).timeout(30.seconds))
  }

  private def server(db: DatabaseConfig): Resource[IO, Server] =
    pool(db, maxPoolSize = 2).map(ds => new Server(IngestionEvents.forDatabase(ds, db))).flatTap(s => s.events.listen(s.receive, 100.millis))

  /** Two servers that hear each other, and a check that both have all that was sent. */
  private def twoServers(pg: GenericContainer)(test: (DatabaseConfig, Server, Server, IO[Unit]) => IO[Any]): Unit = {
    val db = freshDatabase(pg)
    (server(db), server(db)).tupled.use { (a, b) =>
      val settle = b.catchUpWith(a) *> a.catchUpWith(b)
      settle *> test(db, a, b, settle)
    }.timeoutAndForget(90.seconds).void.unsafeRunSync()
  }

  private def execute(db: DatabaseConfig, sql: String): IO[Unit] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void)

  "An event" should "reach the other servers once, in order, and not come back" in withContainers { pg =>
    twoServers(pg) { (_, a, b, settle) =>
      val sent = (1 to 50).toList.flatMap(n => List(IngestionEvent.started(s"s$n"), IngestionEvent(s"s$n", "completed", 1.0, Some(s"added=$n"))))
      sent.traverse_(a.events.publish) *> settle *> IO {
        b.received shouldBe sent
        a.received shouldBe empty
      }
    }
  }

  it should "leave its server without secrets, and with a short message" in withContainers { pg =>
    twoServers(pg) { (_, a, b, settle) =>
      a.events.publish(IngestionEvent("https://me:hunter2@example.com/", "failed", 1.0,
        Some("no answer from https://example.com/x?key=hunter3 " + "é\u0000" * 5000))) *> settle *> IO {
        val event = b.received.head
        event.toString should not include "hunter"
        event.message.get should startWith("no answer from https://example.com/x")
        event.message.get.length should be <= 500
      }
    }
  }

  it should "stay on its server if it is too large for a notification, without harm to the next" in withContainers { pg =>
    twoServers(pg) { (_, a, b, settle) =>
      a.events.publish(IngestionEvent.started("x" * 8000)) *> a.events.publish(IngestionEvent.started("next")) *> settle *>
        IO(b.received.map(_.source) shouldBe List("next"))
    }
  }

  "What a server receives" should "be ignored unless it is an event, and a failure should not end the listening" in withContainers { pg =>
    twoServers(pg) { (db, a, b, settle) =>
      List("", "{}", "not JSON", """{"server":"x","event":{"source":"forged","status":"<b>","progress":1.0,"message":null}}""")
        .traverse_(payload => execute(db, s"SELECT pg_notify('${IngestionEvents.Channel}', '$payload')")) *>
        a.events.publish(IngestionEvent.started("refused")) *> a.events.publish(IngestionEvent.started("next")) *> settle *>
        IO(b.received.map(_.source) shouldBe List("next"))
    }
  }

  "A server" should "listen again after it lost its connection" in withContainers { pg =>
    twoServers(pg) { (db, a, b, settle) =>
      // Waits until they are gone
      execute(db, s"SELECT pg_terminate_backend(pid, 10000) FROM pg_stat_activity WHERE application_name = '${IngestionEvents.ApplicationName}'") *>
        settle *> a.events.publish(IngestionEvent.started("later")) *> settle *> IO(b.received.map(_.source) shouldBe List("later"))
    }
  }

  it should "publish and listen without an error while the database is away" in withContainers { pg =>
    val away = freshDatabase(pg).copy(port = 1)
    val events = IngestionEvents.forDatabase(dataSource(away), away)
    events.listen(_ => IO.unit, 10.millis).surround(events.publish(IngestionEvent.started("docs")) *> IO.sleep(200.millis))
      .timeoutAndForget(30.seconds).unsafeRunSync()
  }
}
