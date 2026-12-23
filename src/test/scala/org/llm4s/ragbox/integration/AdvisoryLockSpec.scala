package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.ragbox.db.AdvisoryLock
import org.llm4s.ragbox.testkit.PgVectorFixture
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.Connection
import scala.concurrent.duration._

class AdvisoryLockSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val Key = 42L

  private def backend(conn: Connection): IO[Int] = IO.blocking {
    val rs = conn.createStatement().executeQuery("SELECT pg_backend_pid()")
    rs.next()
    rs.getInt(1)
  }

  "An advisory lock" should "end with its connection if it cannot be released" in withContainers { pg =>
    val db = freshDatabase(pg)
    pool(db, maxPoolSize = 1).use { ds =>
      for {
        locked <- AdvisoryLock.waitFor(ds, Key, 10.millis).use { conn =>
          // In a failed transaction every statement fails, the unlock too, but the session lives on
          backend(conn) <* IO.blocking {
            // Not setAutoCommit: Hikari resets that in close(), which fails if the eviction closed the connection first
            conn.createStatement().execute("BEGIN")
            conn.createStatement().execute("SELECT no_such_column")
          }.attempt.map(_.isLeft shouldBe true)
        }
        next <- IO.blocking(ds.getConnection()).bracket(backend)(conn => IO.blocking(conn.close()))
        // Another server gets the lock
        _ <- AdvisoryLock.waitFor(dataSource(db), Key, 10.millis).use_.timeout(10.seconds)
      } yield next should not be locked
    }.unsafeRunSync()
  }

  it should "leave its connection in the pool once it is released" in withContainers { pg =>
    pool(freshDatabase(pg), maxPoolSize = 1).use { ds =>
      for {
        locked <- AdvisoryLock.waitFor(ds, Key, 10.millis).use(backend)
        next <- IO.blocking(ds.getConnection()).bracket(backend)(conn => IO.blocking(conn.close()))
      } yield next shouldBe locked
    }.unsafeRunSync()
  }
}
