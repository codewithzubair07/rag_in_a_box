package org.llm4s.ragbox

import cats.effect.{IO, Selector}
import cats.effect.unsafe.IORuntime
import com.sun.net.httpserver.HttpServer
import org.http4s.Uri
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.{InetAddress, InetSocketAddress}
import java.nio.channels.{SelectableChannel, SelectionKey}
import java.nio.channels.spi.SelectorProvider
import scala.concurrent.duration._

class OidcHttpClientSpec extends AnyFlatSpec with Matchers {

  "The HTTP client for the sign-in provider" should "not wait for cats-effect's own selector (typelevel/cats-effect#4628)" in {
    // One that never reports an event, as in that issue
    val stuck = new Selector {
      def provider: SelectorProvider = SelectorProvider.provider()
      def select(channel: SelectableChannel, ops: Int): IO[Int] =
        if (ops == SelectionKey.OP_CONNECT) IO.pure(ops) else IO.never
    }
    val runtime = IORuntime.builder().setCompute(IORuntime.global.compute, () => ()).addPoller(stuck, () => ()).build()
    given IORuntime = runtime

    val provider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
    provider.createContext("/", { exchange =>
      Thread.sleep(500) // so that the client has to wait for the answer
      exchange.sendResponseHeaders(200, 2)
      exchange.getResponseBody.write("ok".getBytes)
      exchange.close()
    })
    provider.start()
    try
      RagboxApp.defaultOidcHttpClient
        .use(_.expect[String](Uri.unsafeFromString(s"http://127.0.0.1:${provider.getAddress.getPort}/")))
        .timeout(10.seconds).unsafeRunSync() shouldBe "ok"
    finally {
      provider.stop(0)
      runtime.shutdown()
    }
  }
}
