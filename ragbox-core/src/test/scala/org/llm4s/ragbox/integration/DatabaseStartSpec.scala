package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.testkit.{LogCapture, PgVectorFixture}
import org.llm4s.security.Secret
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{DataInputStream, DataOutputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import scala.concurrent.duration._
import scala.util.{Try, Using}

/** The connection pool of a server that starts before its database does. */
class DatabaseStartSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  /** A port of this machine, with nothing there. */
  private val freePort: IO[Int] = IO.blocking(Using.resource(new ServerSocket(0))(_.getLocalPort))

  /** Answer each connection to `port` with `serve`, each in a thread of its own. */
  private def listening(port: Int)(serve: Socket => Unit): Resource[IO, Unit] =
    Resource.make(IO.blocking(new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))))(s => IO.blocking(s.close())).evalMap(server => IO {
      thread(while (true) { val socket = server.accept(); thread(try serve(socket) finally socket.close()) })
    })

  private def thread(body: => Unit): Unit = {
    val t = new Thread(() => { Try(body); () })
    t.setDaemon(true)
    t.start()
  }

  private def forward(db: DatabaseConfig)(socket: Socket): Unit = Using.resource(new Socket(db.host, db.port)) { target =>
    thread(try target.getInputStream.transferTo(socket.getOutputStream) finally socket.close())
    socket.getInputStream.transferTo(target.getOutputStream)
    ()
  }

  /** As PostgreSQL answers while it starts. */
  private def starting(socket: Socket): Unit = {
    val (in, out) = (new DataInputStream(socket.getInputStream), new DataOutputStream(socket.getOutputStream))
    def request(): Int = { val body = in.readNBytes(in.readInt() - 4); java.nio.ByteBuffer.wrap(body).getInt }
    val SslRequest = 80877103
    if (request() == SslRequest) { out.writeByte('N'); out.flush(); request() }
    val fields = Seq("SFATAL", "VFATAL", "C57P03", "Mthe database system is starting up").map(_ + "\u0000").mkString + "\u0000"
    out.writeByte('E')
    out.writeInt(fields.length + 4)
    out.writeBytes(fields)
    out.flush()
  }

  private def answer(db: DatabaseConfig, timeout: FiniteDuration = ConnectionPool.DatabaseStartTimeout): IO[Unit] =
    ConnectionPool.create(db, startTimeout = timeout).use(ConnectionPool.withConnection(_)(conn => Using.resource(conn.createStatement())(_.execute("SELECT 1")))).void

  /** What is logged about the database at `port`: other suites start pools at the same time. */
  private def logged(logs: LogCapture, port: Int): IO[List[String]] = logs.messages.map(_.filter(_.contains(s":$port ")))

  "A pool" should "wait for a database that is not there yet, and then for one that starts" in {
    (for {
      db <- newDatabase
      port <- freePort
      late = db.copy(host = "127.0.0.1", port = port)
      _ <- LogCapture.of("org.llm4s.ragbox.db.ConnectionPool$").use { logs =>
        for {
          pool <- answer(late).start
          _ <- (IO.sleep(20.millis) *> logged(logs, port)).iterateUntil(_.exists(_.contains("Waiting up to")))
          _ <- listening(port)(starting).surround(IO.sleep(2500.millis))
          _ <- listening(port)(forward(db)).surround(pool.joinWithNever)
          messages <- logged(logs, port)
        } yield {
          messages should have size 2
          messages.last should include("answers now")
        }
      }
    } yield succeed).timeout(50.seconds).unsafeRunSync()
  }

  it should "fail as before if none comes in time" in {
    (for {
      port <- freePort
      failed <- answer(DatabaseConfig("127.0.0.1", port, "ragdb", "rag", Secret("rag"), "vectors", None), timeout = 2.seconds).attempt.timed
    } yield {
      failed._1 should be >= 2.seconds
      failed._2.left.toOption.get.getMessage should include("refused")
    }).timeout(30.seconds).unsafeRunSync()
  }

  it should "not wait for a database that refuses it" in {
    (for {
      db <- newDatabase
      _ <- LogCapture.of("org.llm4s.ragbox.db.ConnectionPool$").use { logs =>
        for {
          password <- answer(db.copy(password = Secret("wrong"))).attempt
          database <- answer(db.copy(database = "no_such_database")).attempt
          messages <- logged(logs, db.port)
        } yield {
          password.left.toOption.get.getMessage should include("password authentication failed")
          database.left.toOption.get.getMessage should include("\"no_such_database\" does not exist")
          messages shouldBe Nil
        }
      }
    } yield succeed).timeout(30.seconds).unsafeRunSync()
  }
}
