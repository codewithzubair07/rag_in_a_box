package org.llm4s.ragbox.metrics

import cats.effect.unsafe.implicits.global
import org.http4s._
import org.http4s.implicits._
import org.llm4s.rag.permissions.CollectionPath
import org.llm4s.ragbox.BuildInfo
import org.llm4s.ragbox.model.CollectionStats
import org.llm4s.ragbox.routes.MetricsRoutes
import org.llm4s.ragbox.testkit.MockRAGService
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class AppMetricsSpec extends AnyFlatSpec with Matchers {

  "GET /metrics" should "keep the metrics it had before the registry, with their types and labels" in {
    val metrics = new AppMetrics
    metrics.refresh(MockRAGService()).unsafeRunSync()
    val response = MetricsRoutes.routes(metrics).orNotFound.run(Request(Method.GET, uri"/metrics")).unsafeRunSync()
    response.status shouldBe Status.Ok
    response.contentType.map(_.mediaType) shouldBe Some(MediaType.text.plain)
    val lines = response.as[String].unsafeRunSync().linesIterator.toSeq

    val gauges = Seq(
      "uptime_seconds", "info", "documents_total", "chunks_total", "vectors_total", "collections_total", "stats_available",
      "healthy", "ready", "component_status", "jvm_memory_used_bytes", "jvm_memory_max_bytes", "jvm_memory_committed_bytes",
      "jvm_threads_current", "jvm_threads_daemon", "jvm_threads_peak", "jvm_available_processors"
    )
    lines should contain allElementsOf gauges.map(name => s"# TYPE ragbox_$name gauge")
    lines should contain allElementsOf Seq("seconds", "count").map(name => s"# TYPE ragbox_jvm_gc_collection_${name}_total counter")
    lines should contain(s"""ragbox_info{version="${BuildInfo.version}"} 1.0""")
    lines should contain("""ragbox_component_status{component="database"} 1.0""")
    Seq("heap", "nonheap").foreach(area => lines.exists(_.startsWith(s"""ragbox_jvm_memory_used_bytes{area="$area"} """)) shouldBe true)
  }

  it should "leave out what has not been read from the database yet, rather than say it is 0" in {
    val text = (new AppMetrics).scrape.unsafeRunSync()
    text should include("ragbox_uptime_seconds ")
    text should not include regex("ragbox_(documents|ready|healthy|stats)")
  }

  "Collections" should "be limited to the largest, with the others summed" in {
    val collections = (1 to AppMetrics.MaxCollections + 5).map(n => CollectionStats(s"c$n", documentCount = n, chunkCount = 2 * n))
    val limited = AppMetrics.limited(collections)
    limited should have size (AppMetrics.MaxCollections + 1)
    limited.head.name shouldBe "c105"
    limited.last shouldBe CollectionStats(AppMetrics.OtherCollections, 1 + 2 + 3 + 4 + 5, 2 * (1 + 2 + 3 + 4 + 5))
    AppMetrics.limited(collections.take(AppMetrics.MaxCollections)).map(_.name) should not contain AppMetrics.OtherCollections
  }

  "The name of the others" should "not be a possible collection" in {
    CollectionPath.create(AppMetrics.OtherCollections).isLeft shouldBe true
  }
}
