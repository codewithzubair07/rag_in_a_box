package org.llm4s.ragbox.metrics

import cats.effect.IO
import io.prometheus.metrics.core.metrics.{Counter, CounterWithCallback, Gauge, GaugeWithCallback, Histogram}
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import org.llm4s.metrics.{MetricsCollector, PrometheusMetrics}
import org.llm4s.ragbox.BuildInfo
import org.llm4s.ragbox.model.{CollectionStats, ReadinessResponse, StatsResponse}
import org.llm4s.ragbox.service.RAGService
import org.slf4j.LoggerFactory

import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/**
 * One server's metrics, in a registry of its own, for `/metrics`. Names and labels are a stable
 * interface, documented in `docs/api/health.md`. Label values come from fixed sets or the
 * configuration, never from a request; collection names are limited to [[AppMetrics.MaxCollections]].
 *
 * A scrape reads memory only. What needs the database is read by [[refresh]], in the background.
 */
final class AppMetrics {
  import AppMetrics._

  private val registry = new PrometheusRegistry()

  /** Where llm4s's clients report the model calls (`llm4s_*`). */
  val llm: MetricsCollector = new PrometheusMetrics(registry)

  // ---------------------------------------------------------------- HTTP (see HttpMetrics)

  val httpRequests: Counter = Counter.builder()
    .name("ragbox_http_requests_total").help("HTTP requests answered").labelNames("route", "method", "status")
    .register(registry)

  val httpDuration: Histogram = Histogram.builder()
    .name("ragbox_http_request_duration_seconds")
    .help("Time to answer an HTTP request; for a streamed answer, until its stream ended")
    .labelNames("route", "method").classicOnly()
    .classicUpperBounds(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60)
    .register(registry)

  val httpInProgress: Gauge = Gauge.builder()
    .name("ragbox_http_requests_in_progress").help("HTTP requests being answered, open streams included")
    .labelNames("route", "method")
    .register(registry)

  // ---------------------------------------------------------------- what refresh read last

  @volatile private var corpus: Option[Corpus] = None
  @volatile private var corpusRead: Option[Boolean] = None
  @volatile private var readiness: Option[Either[Throwable, ReadinessResponse]] = None

  /**
   * Read the index's size and the readiness from the database. What cannot be read is logged; the
   * last counts then stay.
   */
  def refresh(ragService: RAGService): IO[Unit] =
    for {
      ready <- ragService.readinessCheck.attempt
      _ <- IO { readiness = Some(ready) }
      stats <- ragService.getStats.attempt
      now <- IO.realTime
      _ <- IO {
        stats match {
          case Right(s) => corpus = Some(Corpus(s, limited(s.collections), now))
          case Left(e) => logger.warn(s"Could not read the index's size for the metrics, keeping the last counts: ${e.getMessage}")
        }
        corpusRead = Some(stats.isRight)
      }
    } yield ()

  /** [[refresh]] now and then every [[RefreshInterval]]. */
  def refreshPeriodically(ragService: RAGService): IO[Nothing] =
    (refresh(ragService) *> IO.sleep(RefreshInterval)).foreverM

  /** The metrics in the Prometheus text format. */
  def scrape: IO[String] = IO {
    val out = new ByteArrayOutputStream()
    PrometheusTextFormatWriter.create().write(out, registry.scrape())
    out.toString(StandardCharsets.UTF_8)
  }

  /** A gauge read at each scrape: its values with their label values; without any it is left out. */
  private def gauge(name: String, help: String, labels: String*)(values: => IterableOnce[(Seq[String], Double)]): Unit =
    GaugeWithCallback.builder().name(name).help(help).labelNames(labels*)
      .callback(gauge => values.iterator.foreach { case (labelValues, value) => gauge.call(value, labelValues*) })
      .register(registry)

  private def single(value: Double): Option[(Seq[String], Double)] = Some(Nil -> value)

  private def flag(value: Boolean): Double = if (value) 1 else 0

  private val startTime = System.currentTimeMillis()

  gauge("ragbox_uptime_seconds", "Time since service start")(single((System.currentTimeMillis() - startTime) / 1000.0))
  gauge("ragbox_info", "RAG in a Box version information", "version")(Seq(Seq(BuildInfo.version) -> 1.0))

  gauge("ragbox_documents_total", "Total number of documents indexed")(corpus.map(c => Nil -> c.stats.documentCount.toDouble))
  gauge("ragbox_chunks_total", "Total number of chunks indexed")(corpus.map(c => Nil -> c.stats.chunkCount.toDouble))
  gauge("ragbox_vectors_total", "Total number of vectors in store")(corpus.map(c => Nil -> c.stats.vectorCount.toDouble))
  gauge("ragbox_collections_total", "Number of collections")(corpus.map(c => Nil -> c.stats.collections.size.toDouble))
  gauge("ragbox_collection_documents", "Documents per collection", "collection")(
    corpus.toSeq.flatMap(_.collections.map(c => Seq(c.name) -> c.documentCount.toDouble))
  )
  gauge("ragbox_collection_chunks", "Chunks per collection", "collection")(
    corpus.toSeq.flatMap(_.collections.map(c => Seq(c.name) -> c.chunkCount.toDouble))
  )
  gauge("ragbox_stats_last_refresh_timestamp_seconds", "When the document, chunk and vector counts were last read")(
    corpus.map(c => Nil -> c.readAt.toMillis / 1000.0)
  )
  gauge("ragbox_stats_available", "Whether stats are available")(corpusRead.map(ok => Nil -> flag(ok)))

  gauge("ragbox_healthy", "Whether the service is healthy")(corpusRead.map(ok => Nil -> flag(ok)))
  gauge("ragbox_ready", "Whether the service is ready")(readiness.map(r => Nil -> flag(r.exists(_.ready))))
  gauge("ragbox_component_status", "Status of each component (1=ok, 0=failed)", "component")(
    readiness.toSeq.flatMap {
      case Right(ready) => ready.checks.toSeq.map { case (name, check) => Seq(name) -> flag(check.status == "ok") }
      case Left(_) => Seq(Seq("readiness_check") -> 0.0)
    }
  )

  private val memory = ManagementFactory.getMemoryMXBean
  private val threads = ManagementFactory.getThreadMXBean

  gauge("ragbox_jvm_memory_used_bytes", "JVM memory currently used", "area")(Seq(
    Seq("heap") -> memory.getHeapMemoryUsage.getUsed.toDouble, Seq("nonheap") -> memory.getNonHeapMemoryUsage.getUsed.toDouble
  ))
  gauge("ragbox_jvm_memory_max_bytes", "JVM maximum memory", "area")(Seq(
    Seq("heap") -> memory.getHeapMemoryUsage.getMax.toDouble
  ))
  gauge("ragbox_jvm_memory_committed_bytes", "JVM committed memory", "area")(Seq(
    Seq("heap") -> memory.getHeapMemoryUsage.getCommitted.toDouble,
    Seq("nonheap") -> memory.getNonHeapMemoryUsage.getCommitted.toDouble
  ))
  gauge("ragbox_jvm_threads_current", "Current thread count")(single(threads.getThreadCount))
  gauge("ragbox_jvm_threads_daemon", "Daemon thread count")(single(threads.getDaemonThreadCount))
  gauge("ragbox_jvm_threads_peak", "Peak thread count")(single(threads.getPeakThreadCount))
  gauge("ragbox_jvm_available_processors", "Available CPU cores")(single(Runtime.getRuntime.availableProcessors()))

  private val collectors = ManagementFactory.getGarbageCollectorMXBeans.asScala.toSeq

  // A collector that does not know its figures says -1, which a counter refuses
  CounterWithCallback.builder().name("ragbox_jvm_gc_collection_seconds_total").help("Total GC collection time").labelNames("gc")
    .callback(counter => collectors.foreach(gc => counter.call(math.max(0L, gc.getCollectionTime) / 1000.0, gc.getName)))
    .register(registry)
  CounterWithCallback.builder().name("ragbox_jvm_gc_collection_count_total").help("Total GC collection count").labelNames("gc")
    .callback(counter => collectors.foreach(gc => counter.call(math.max(0L, gc.getCollectionCount).toDouble, gc.getName)))
    .register(registry)
}

object AppMetrics {

  private val logger = LoggerFactory.getLogger(classOf[AppMetrics])

  /** How often a server reads the index's size and its readiness for the metrics. */
  val RefreshInterval: FiniteDuration = 30.seconds

  /** The most collections with a label of their own; the others are summed as [[OtherCollections]]. */
  val MaxCollections: Int = 100

  /** The `collection` of those beyond [[MaxCollections]]. No collection name can have parentheses. */
  val OtherCollections: String = "(other)"

  private final case class Corpus(stats: StatsResponse, collections: Seq[CollectionStats], readAt: FiniteDuration)

  /** The [[MaxCollections]] collections with the most documents, and the sum of the rest. */
  private[metrics] def limited(collections: Seq[CollectionStats]): Seq[CollectionStats] = {
    val (shown, others) = collections.sortBy(c => (-c.documentCount, c.name)).splitAt(MaxCollections)
    shown ++ Option.when(others.nonEmpty)(
      CollectionStats(OtherCollections, others.map(_.documentCount).sum, others.map(_.chunkCount).sum)
    )
  }

  /** Record something in a metric; a failure is only logged. */
  def record(update: => Unit): IO[Unit] =
    IO(update).handleErrorWith(e => IO(logger.warn("A metric could not be recorded", e)))
}
