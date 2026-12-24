package org.llm4s.ragbox.metrics

import cats.effect.IO
import cats.syntax.all._
import com.zaxxer.hikari.metrics.{IMetricsTracker, MetricsTrackerFactory, PoolStats}
import io.prometheus.metrics.core.metrics.{Counter, CounterWithCallback, Gauge, GaugeWithCallback, Histogram}
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import org.llm4s.metrics.{MetricsCollector, PrometheusMetrics}
import org.llm4s.ragbox.BuildInfo
import org.llm4s.ragbox.ingestion.IngestionResult
import org.llm4s.ragbox.model.{CollectionStats, IndexStatus, ReadinessResponse, StatsResponse}
import org.llm4s.ragbox.registry.{IndexBacklog, IndexRecord}
import org.llm4s.ragbox.service.RAGService
import org.slf4j.LoggerFactory

import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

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
    .classicUpperBounds(LatencyBuckets*)
    .register(registry)

  val httpInProgress: Gauge = Gauge.builder()
    .name("ragbox_http_requests_in_progress").help("HTTP requests being answered, open streams included")
    .labelNames("route", "method")
    .register(registry)

  // ---------------------------------------------------------------- database pools

  private val pools = TrieMap.empty[String, PoolStats]

  private val poolWait = Histogram.builder()
    .name("ragbox_db_pool_wait_seconds").help("Time to get a database connection from the pool, timeouts included")
    .labelNames("pool").classicOnly().classicUpperBounds(0.001, 0.005, 0.01, 0.05, 0.1, 0.5, 1, 5, 10, 30)
    .register(registry)

  private val poolTimeouts = Counter.builder()
    .name("ragbox_db_pool_timeouts_total").help("Requests for a database connection that timed out").labelNames("pool")
    .register(registry)

  /** Reports a Hikari pool here, labelled with its pool name, which must be a fixed one. */
  val poolTracker: MetricsTrackerFactory = (pool, stats) => {
    pools.put(pool, stats)
    val waits = poolWait.labelValues(pool)
    val timeouts = poolTimeouts.labelValues(pool)
    new IMetricsTracker {
      override def recordConnectionAcquiredNanos(nanos: Long): Unit = safely(waits.observe(nanos / 1e9))
      override def recordConnectionTimeout(): Unit = safely(timeouts.inc())
    }
  }

  // ---------------------------------------------------------------- queries

  private val queries = Counter.builder()
    .name("ragbox_queries_total").help("Searches, answers and chat replies, by how they ended").labelNames("kind", "outcome")
    .register(registry)

  private val keywordOnlyQueries = Counter.builder()
    .name("ragbox_queries_keyword_only_total").help("Queries answered from keyword matches alone, as the embedding failed")
    .register(registry)

  private val chunksDropped = Counter.builder()
    .name("ragbox_search_chunks_dropped_total").help("Chunks found but left out, as their document does not admit them any more")
    .register(registry)

  private val stageDuration = Histogram.builder()
    .name("ragbox_query_stage_duration_seconds").help("Time a completed query spent in each stage")
    .labelNames("stage").classicOnly().classicUpperBounds(LatencyBuckets*)
    .register(registry)

  def queryEnded(kind: QueryKind, outcome: Outcome, keywordOnly: Boolean = false): IO[Unit] = record {
    queries.labelValues(kind.label, outcome.label).inc()
    if (keywordOnly) keywordOnlyQueries.inc()
  }

  def searchChunksDropped(count: Int): Unit = safely(chunksDropped.inc(count))

  /** Record the stage durations llm4s measured for a query; it reports some stages that did not run as 0. */
  def queryStages(durations: Map[String, FiniteDuration]): Unit = safely {
    QueryStages.foreach(stage => durations.get(stage).filter(_ > Duration.Zero).foreach(d => stageDuration.labelValues(stage).observe(d.toNanos / 1e9)))
  }

  // ---------------------------------------------------------------- ingestion

  private val ingestionRuns = Counter.builder()
    .name("ragbox_ingestion_runs_total").help("Ingestion runs, by how they ended").labelNames("source", "outcome")
    .register(registry)

  private val ingestionLastSuccess = Gauge.builder()
    .name("ragbox_ingestion_last_success_timestamp_seconds").help("When a run of the source last reached its end, on any server")
    .labelNames("source")
    .register(registry)

  private val ingestionLastDuration = Gauge.builder()
    .name("ragbox_ingestion_last_run_duration_seconds").help("Duration of the source's last run").labelNames("source")
    .register(registry)

  private val ingestionDocuments = Counter.builder()
    .name("ragbox_ingestion_documents_total").help("Documents of completed runs, by what was done").labelNames("source", "result")
    .register(registry)

  private val ingestionHeldBack = Gauge.builder()
    .name("ragbox_ingestion_removals_held_back").help("Documents the last completed run kept because of the removal limit")
    .labelNames("source")
    .register(registry)

  private val ingestionIsPaused = Gauge.builder()
    .name("ragbox_ingestion_paused").help("Whether the source is paused (1) or not (0), on every server").labelNames("source")
    .register(registry)

  def ingestionPaused(source: String, paused: Boolean): IO[Unit] = record(ingestionIsPaused.labelValues(source).set(if (paused) 1 else 0))

  /** Start the counters of a configured source at 0, so that an alert on their increase sees its first run too. */
  def ingestionSource(source: String): Unit = safely {
    Seq(Outcome.Ok, Outcome.Error, Outcome.Cancelled).foreach(outcome => ingestionRuns.labelValues(source, outcome.label))
    Seq("added", "updated", "unchanged", "deleted", "failed").foreach(ingestionDocuments.labelValues(source, _))
    ingestionIsPaused.labelValues(source)
  }

  /** @param source a configured source's name, or a fixed one: never what a request names */
  def ingestionEnded(source: String, outcome: Outcome, duration: FiniteDuration, result: Option[IngestionResult]): IO[Unit] = record {
    ingestionRuns.labelValues(source, outcome.label).inc()
    ingestionLastDuration.labelValues(source).set(duration.toNanos / 1e9)
    result.filter(_.isSuccess).foreach { r =>
      showSuccess(source, r.endTime, r.removalsHeldBack)
      Seq(
        "added" -> r.documentsAdded, "updated" -> r.documentsUpdated, "unchanged" -> r.documentsUnchanged,
        "deleted" -> r.documentsDeleted, "failed" -> r.documentsFailed
      ).foreach { case (what, count) => ingestionDocuments.labelValues(source, what).inc(count) }
    }
  }

  /** The last run of the configured `source` that reached its end, whichever server ran it. */
  def ingestionSucceeded(source: String, at: Instant, removalsHeldBack: Int): IO[Unit] = record(showSuccess(source, at, removalsHeldBack))

  private def showSuccess(source: String, at: Instant, removalsHeldBack: Int): Unit = {
    ingestionLastSuccess.labelValues(source).set(at.toEpochMilli / 1000.0)
    ingestionHeldBack.labelValues(source).set(removalsHeldBack)
  }

  // ---------------------------------------------------------------- security (the rest is in the HTTP metrics)

  val rejectedCredentials: Counter = Counter.builder()
    .name("ragbox_rejected_credentials_total").help("Requests refused because their credential is not valid").labelNames("credential")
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
      stats <- (ragService.getStats, ragService.getDocumentRegistry.backlog(), ragService.indexStatuses).tupled.attempt
      now <- IO.realTime
      _ <- IO {
        stats match {
          case Right((s, backlog, indexes)) => corpus = Some(Corpus(s, limited(s.collections), backlog, indexes, now))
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
  gauge("ragbox_documents_waiting", "Documents stored or deleted whose index entries are not up to date yet")(
    corpus.map(c => Nil -> c.backlog.waiting.toDouble)
  )
  gauge("ragbox_documents_oldest_waiting_seconds", "How long the oldest of them waits, 0 if none does")(
    corpus.map(c => Nil -> c.backlog.since.fold(0.0)(since => math.max(0L, c.readAt.toMillis - since.toEpochMilli) / 1000.0))
  )
  gauge("ragbox_documents_without_text", "Documents that cannot be indexed again until they are sent again, as their text is not stored")(
    corpus.map(c => Nil -> c.backlog.withoutText.toDouble)
  )
  gauge("ragbox_index_matches_configuration", "Whether the index was built with the configured settings", "setting")(
    corpus.flatMap(_.indexes.find(_.state == IndexRecord.Active)).map(_.index).toSeq.flatMap(i => Seq(Seq("embedding") -> flag(i.embeddingMatches), Seq("chunking") -> flag(i.chunkingMatches)))
  )
  // By state, as an id would make a new series with each rebuild. Several retired indexes are added up
  private def byState(value: Seq[IndexStatus] => Seq[(Seq[String], Double)]): Seq[(Seq[String], Double)] =
    corpus.toSeq.flatMap(_.indexes.groupBy(_.state).toSeq.flatMap { case (state, all) => value(all).map { case (labels, v) => (state +: labels) -> v } })

  gauge("ragbox_index_documents", "Documents in the active, building and retired indexes, by whether they are up to date", "state", "status")(byState(all =>
    Seq[(String, IndexStatus => Long)]("done" -> (_.done), "waiting" -> (_.waiting), "failed" -> (_.failed), "without_text" -> (_.withoutText))
      .map { case (status, count) => Seq(status) -> all.map(count).sum.toDouble }
  ))
  gauge("ragbox_index_state_since_timestamp_seconds", "Since when there is an active, a building and a retired index", "state")(byState(all =>
    Seq(Nil -> all.map(_.since.toEpochMilli).min / 1000.0)
  ))
  gauge("ragbox_index_paused", "Whether the building of an index is paused", "state")(byState(all => Seq(Nil -> flag(all.exists(_.paused)))))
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

  private def poolGauge(name: String, help: String)(value: PoolStats => Int): Unit =
    gauge(name, help, "pool")(pools.toSeq.map { case (pool, stats) => Seq(pool) -> value(stats).toDouble })

  poolGauge("ragbox_db_pool_active_connections", "Database connections in use")(_.getActiveConnections)
  poolGauge("ragbox_db_pool_idle_connections", "Database connections open and not in use")(_.getIdleConnections)
  poolGauge("ragbox_db_pool_max_connections", "Most database connections the pool may open")(_.getMaxConnections)
  poolGauge("ragbox_db_pool_waiting_requests", "Requests waiting for a database connection")(_.getPendingThreads)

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

  /** What a query is: an answer, a search without one, or a chat reply. */
  enum QueryKind(val label: String) {
    case Query extends QueryKind("query")
    case Search extends QueryKind("search")
    case Chat extends QueryKind("chat")
  }

  /** How a query or an ingestion run ended. Only queries end with [[Outcome.NoResults]]. */
  enum Outcome(val label: String) {
    case Ok extends Outcome("ok")
    case NoResults extends Outcome("no_results")
    case Error extends Outcome("error")
    case Cancelled extends Outcome("cancelled")
  }

  /** The stages of llm4s's `RAGOperationCompleted`; a label is only ever one of these. */
  private val QueryStages = Seq("rewrite", "embedding", "search", "rerank", "answer")

  private val LatencyBuckets = Seq[Double](0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60)

  private final case class Corpus(stats: StatsResponse, collections: Seq[CollectionStats], backlog: IndexBacklog, indexes: Seq[IndexStatus], readAt: FiniteDuration)

  /** The [[MaxCollections]] collections with the most documents, and the sum of the rest. */
  private[metrics] def limited(collections: Seq[CollectionStats]): Seq[CollectionStats] = {
    val (shown, others) = collections.sortBy(c => (-c.documentCount, c.name)).splitAt(MaxCollections)
    shown ++ Option.when(others.nonEmpty)(
      CollectionStats(OtherCollections, others.map(_.documentCount).sum, others.map(_.chunkCount).sum)
    )
  }

  /** Record something in a metric; a failure is only logged. */
  def record(update: => Unit): IO[Unit] = IO(safely(update))

  private def safely(update: => Unit): Unit =
    try update
    catch { case NonFatal(e) => logger.warn("A metric could not be recorded", e) }
}
