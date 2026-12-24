package org.llm4s.ragbox.ingestion

import com.typesafe.config.{Config, ConfigException}
import org.llm4s.rag.loader.internal.UrlNormalizer
import org.llm4s.security.Secret

import java.time.ZoneId
import scala.jdk.CollectionConverters._
import scala.util.Try

/**
 * Configuration for ingestion sources.
 */
sealed trait SourceConfig {
  def name: String
  def enabled: Boolean
  def metadata: Map[String, String]
}

/**
 * When a run of a source holds back its removals: when the source lists no documents, or no longer lists
 * more than `percent` of the documents it had, and at least `min`.
 */
final case class RemovalLimit(percent: Int = 20, min: Int = 10)

object RemovalLimit {
  /** Why a request that approved `maxRemovals` may not remove `unlisted` documents; None when it may. */
  def overApproved(unlisted: Int, maxRemovals: Int): Option[String] =
    Option.when(unlisted > maxRemovals)(s"Removed nothing: $unlisted document(s) are no longer listed, and this request may remove $maxRemovals")
}

/**
 * Directory source configuration.
 *
 * @param removalLimit When a run removes nothing, although documents are no longer listed; None for no limit
 */
final case class DirectorySourceConfig(
  name: String,
  path: String,
  patterns: Set[String] = DirectorySourceConfig.DefaultPatterns,
  recursive: Boolean = true,
  maxDepth: Int = 10,
  metadata: Map[String, String] = Map.empty,
  enabled: Boolean = true,
  removalLimit: Option[RemovalLimit] = Some(RemovalLimit())
) extends SourceConfig {

  /**
   * Convert glob patterns to extensions.
   * "*.md" -> "md", "*.txt" -> "txt"
   */
  def extensions: Set[String] =
    patterns.map(_.stripPrefix("*.").stripPrefix("."))
}

object DirectorySourceConfig {
  val DefaultPatterns: Set[String] = Set("*.md", "*.txt", "*.pdf")
}

/**
 * URL source configuration.
 *
 * @param secretQueryParams Query parameters left out of document ids and metadata (see [[SecretQueryParams]])
 */
final case class UrlSourceConfig(
  name: String,
  urls: Seq[String],
  metadata: Map[String, String] = Map.empty,
  enabled: Boolean = true,
  secretQueryParams: Seq[String] = Seq.empty
) extends SourceConfig

/**
 * Database source configuration for SQL ingestion.
 *
 * @param name Source name
 * @param url JDBC connection URL
 * @param user Database user
 * @param password Database password
 * @param query SQL query to fetch documents. Must return: id (text), content (text), and optionally updated_at (timestamp)
 * @param idColumn Column name for document ID (default: "id")
 * @param contentColumn Column name for document content (default: "content")
 * @param updatedAtColumn Optional column for tracking updates (enables incremental sync)
 * @param metadata Additional metadata to attach to all documents
 * @param enabled Whether this source is enabled
 */
final case class DatabaseSourceConfig(
  name: String,
  url: String,
  user: String,
  password: String,
  query: String,
  idColumn: String = "id",
  contentColumn: String = "content",
  updatedAtColumn: Option[String] = None,
  metadata: Map[String, String] = Map.empty,
  enabled: Boolean = true
) extends SourceConfig {

  /**
   * `text`, which may quote `url` (or be it), without the URL's passwords. Text around the whole URL
   * is kept; if only part of the URL is quoted, text after it may be masked too.
   */
  def maskPasswords(text: String): String =
    if (text.contains(url)) text.replace(url, DatabaseSourceConfig.mask(url)) else DatabaseSourceConfig.mask(text)
}

object DatabaseSourceConfig {

  /** Parameters first (`password`, `sslpassword`), as their values may contain an `@`; then `user:password@`. */
  private def mask(url: String): String =
    url
      .replaceAll("(?i)([?&;][^=&;]*password=)[^&]*", "$1****")
      .replaceAll("(?s)(//[^:]*:).+@", "$1****@") // to the last `@`: an unencoded password may contain `:` and `@`
      .replaceAll(":[^:@]+@", ":****@")
}

/**
 * Web crawler source configuration for crawling websites.
 *
 * @param name Source name
 * @param seedUrls Starting URLs to crawl from
 * @param maxDepth Maximum link depth to follow (0 = seed URLs only)
 * @param maxPages Maximum total pages to crawl, skipped and failed ones included. A crawl that reaches it removes nothing
 * @param followPatterns URL patterns to follow (glob syntax with * wildcards)
 * @param excludePatterns URL patterns to exclude
 * @param respectRobotsTxt Whether to respect robots.txt directives
 * @param delayMs Delay between requests in milliseconds (rate limiting)
 * @param timeoutMs HTTP request timeout in milliseconds
 * @param sameDomainOnly Whether to restrict crawling to seed domains
 * @param metadata Additional metadata to attach to all documents
 * @param enabled Whether this source is enabled
 * @param secretQueryParams Query parameters left out of document ids and metadata (see [[SecretQueryParams]])
 * @param removalLimit When a run removes nothing, although documents are no longer listed; None for no limit
 */
final case class WebCrawlerSourceConfig(
  name: String,
  seedUrls: Seq[String],
  maxDepth: Int = 3,
  maxPages: Int = 500,
  followPatterns: Seq[String] = Seq("*"),
  excludePatterns: Seq[String] = Seq.empty,
  respectRobotsTxt: Boolean = true,
  delayMs: Int = 500,
  timeoutMs: Int = 30000,
  sameDomainOnly: Boolean = true,
  metadata: Map[String, String] = Map.empty,
  enabled: Boolean = true,
  secretQueryParams: Seq[String] = Seq.empty,
  removalLimit: Option[RemovalLimit] = Some(RemovalLimit())
) extends SourceConfig

/**
 * S3 source configuration for ingesting documents from AWS S3.
 *
 * Supports multi-format document extraction including PDF, DOCX, DOC, and text formats
 * via the llm4s document extraction pipeline (Apache PDFBox, POI, Tika).
 *
 * @param name Source name
 * @param bucket S3 bucket name
 * @param prefix Key prefix to filter objects (e.g., "documents/")
 * @param region AWS region (e.g., "us-east-1")
 * @param accessKeyId AWS access key ID (optional, uses default credentials if not set)
 * @param secretAccessKey AWS secret access key (optional, uses default credentials if not set)
 * @param patterns File patterns to include (glob syntax, e.g., "*.md", "*.pdf", "*.docx")
 * @param metadata Additional metadata to attach to all documents
 * @param enabled Whether this source is enabled
 * @param removalLimit When a run removes nothing, although documents are no longer listed; None for no limit
 */
final case class S3SourceConfig(
  name: String,
  bucket: String,
  prefix: String = "",
  region: String = "us-east-1",
  accessKeyId: Option[Secret] = None,
  secretAccessKey: Option[Secret] = None,
  patterns: Set[String] = Set("*.md", "*.txt", "*.pdf", "*.docx", "*.json", "*.xml", "*.html", "*.csv"),
  metadata: Map[String, String] = Map.empty,
  enabled: Boolean = true,
  removalLimit: Option[RemovalLimit] = Some(RemovalLimit())
) extends SourceConfig {

  /**
   * Convert glob patterns to extensions for llm4s S3Loader.
   * "*.md" -> "md", "*.txt" -> "txt"
   */
  def extensions: Set[String] =
    patterns.map(_.stripPrefix("*.").stripPrefix("."))
}

/** The schedule and time zone of one source; the default ones apply where they are None. */
final case class SourceScheduleConfig(schedule: Option[String] = None, timeZone: Option[String] = None)

/**
 * Overall ingestion configuration.
 */
final case class IngestionConfig(
  enabled: Boolean = false,
  runOnStartup: Boolean = false,
  schedule: Option[String] = None, // see IngestionSchedule.parse
  sources: Seq[SourceConfig] = Seq.empty,
  policy: IngestionPolicyConfig = IngestionPolicyConfig(),
  scheduleTimeZone: Option[String] = None, // INGEST_SCHEDULE_TZ; the server's time zone when None
  historyRetentionDays: Int = 90, // INGEST_HISTORY_RETENTION_DAYS
  sourceSchedules: Map[String, SourceScheduleConfig] = Map.empty, // by the name of the source
  runMissed: Boolean = false, // INGEST_RUN_MISSED
  maxConcurrentRuns: Int = 2 // INGEST_MAX_CONCURRENT_RUNS
) {

  /**
   * The time zone cron schedules are evaluated in: [[scheduleTimeZone]] (an IANA name such as
   * `Europe/London`, `UTC`, or an offset such as `+02:00`), or the server's time zone when it is
   * not set. Left(reason) when it is not a valid time zone.
   */
  def scheduleZone: Either[String, ZoneId] =
    scheduleTimeZone.fold[Either[String, ZoneId]](Right(ZoneId.systemDefault()))(IngestionSchedule.zone(_, "INGEST_SCHEDULE_TZ"))

  /** The schedule of `source`, its own or the default one; `off` without either. */
  def scheduleOf(source: String): ScheduleSetting = {
    val own = sourceSchedules.get(source)
    ScheduleSetting(
      own.flatMap(_.schedule).orElse(schedule).getOrElse(ScheduleSetting.Off.schedule),
      own.flatMap(_.timeZone).orElse(scheduleTimeZone).getOrElse(ZoneId.systemDefault().getId)
    )
  }

  /** What is wrong with the schedule settings (the time zone, then the schedule, then those of the sources); empty when valid. */
  def scheduleErrors: Seq[String] = {
    val default = scheduleZone.left.toSeq ++ scheduleZone.toOption.flatMap(_ => parsedSchedule.flatMap(_.left.toOption))
    if (default.nonEmpty) default
    else sourceSchedules.keys.toSeq.sorted.flatMap(name => scheduleOf(name).parsed.left.toOption.map(e => s"Ingestion source '$name': $e"))
  }

  /**
   * The directories directory ingestion may read under: `policy.allowedRoots` when configured,
   * otherwise the paths of the configured directory sources (so `INGEST_DIR`, when set).
   */
  def allowedRoots: Seq[String] =
    policy.allowedRoots.getOrElse(sources.collect { case d: DirectorySourceConfig => d.path })

  /**
   * The parsed [[schedule]], cron schedules in [[scheduleZone]]: None without one,
   * Some(Left(reason)) when it (or the time zone) is invalid.
   */
  def parsedSchedule: Option[Either[String, IngestionSchedule]] =
    schedule.map(s => scheduleZone.flatMap(IngestionSchedule.parse(s, _)))

  /**
   * One error per source name used by more than one configured source (enabled or not). Each
   * source's documents are tracked by its name, so two sources sharing a name would prune each
   * other's documents on every sync. Empty when the names are unique.
   */
  def duplicateSourceNameErrors: Seq[String] =
    sources.groupBy(_.name).toSeq.filter(_._2.size > 1).sortBy(_._1).map { case (name, dups) =>
      val hint =
        if (name == IngestionConfig.EnvDirectorySourceName)
          s" ('$name' is the name of the INGEST_DIR source: rename the configured source or unset INGEST_DIR)"
        else if (IngestionConfig.SourceTypeNames.contains(name))
          s" (a source without a name is named after its type, '$name': give each source a unique name)"
        else ""
      s"Ingestion source name '$name' is used by ${dups.size} sources; source names must be unique$hint"
    }

  /**
   * What is wrong with the `secret-query-params` of the sources (enabled or not): an entry that is not just a
   * name, and URLs that differ only in the parameters left out, whose documents would replace each other.
   * No message contains the value of an entry or of a parameter.
   */
  def secretQueryParamErrors: Seq[String] = {
    val badNames = sources.collect {
      case url: UrlSourceConfig => url.name -> url.secretQueryParams
      case web: WebCrawlerSourceConfig => web.name -> web.secretQueryParams
    }.filter(_._2.exists(name => name.isBlank || name.exists("?&;#=".contains(_)))).map { case (source, _) =>
      s"Ingestion source '$source': secret-query-params takes names of query parameters, such as token, without a value"
    }
    // (source, the document id without the setting, the document id)
    val ids = sources.flatMap {
      case url: UrlSourceConfig => url.urls.map(u => (url.name, u, SecretQueryParams(url.secretQueryParams).strip(u)))
      case web: WebCrawlerSourceConfig => web.seedUrls.map(UrlNormalizer.normalize(_)).map(u => (web.name, u, u))
      case _ => Seq.empty
    }
    val sameId = ids.groupBy(_._3).toSeq.filter(_._2.map(_._2).distinct.size > 1).sortBy(_._1).map { case (id, same) =>
      s"Ingestion sources ${same.map(_._1).distinct.map(n => s"'$n'").mkString(", ")}: several URLs become " +
        s"'${UrlPolicy.maskSecrets(id)}' without their secret-query-params, so their documents would replace each other; " +
        "keep one of them"
    }
    badNames ++ sameId
  }

  /** One error per removal limit setting of a source (enabled or not) that is out of range. */
  def removalLimitErrors: Seq[String] =
    sources.collect {
      case dir: DirectorySourceConfig => dir.name -> dir.removalLimit
      case web: WebCrawlerSourceConfig => web.name -> web.removalLimit
      case s3: S3SourceConfig => s3.name -> s3.removalLimit
    }.flatMap { case (source, limit) =>
      limit.toSeq.flatMap { l =>
        Option.when(l.percent < 0 || l.percent > 100)(s"removal-limit-percent must be between 0 and 100 (got ${l.percent})") ++
          Option.when(l.min < 1)(s"removal-limit-min must be at least 1 (got ${l.min})")
      }.map(error => s"Ingestion source '$source': $error")
    }

  /** Sources a run ingests from. */
  def activeSources: Seq[SourceConfig] = if (enabled) sources.filter(_.enabled) else Seq.empty
}

object IngestionConfig {

  /**
   * Load ingestion configuration from Typesafe Config.
   */
  def fromConfig(config: Config): IngestionConfig = {
    val ingestionPath = "ingestion"

    if (!config.hasPath(ingestionPath)) {
      return IngestionConfig()
    }

    val ingestion = config.getConfig(ingestionPath)

    val enabled = Try(ingestion.getBoolean("enabled")).getOrElse(false)
    val runOnStartup = Try(ingestion.getBoolean("run-on-startup")).getOrElse(false)
    val schedule = Try(ingestion.getString("schedule")).toOption.map(_.trim).filter(_.nonEmpty)
    val scheduleTimeZone = Try(ingestion.getString("schedule-time-zone")).toOption.map(_.trim).filter(_.nonEmpty)

    val sourceConfigs = if (ingestion.hasPath("sources")) ingestion.getConfigList("sources").asScala.toSeq else Seq.empty
    val sources = sourceConfigs.flatMap(parseSource)
    // A value of the wrong type fails startup
    def text(source: Config, path: String): Option[String] =
      Option.when(source.hasPath(path))(source.getString(path).trim).filter(_.nonEmpty)
    val sourceSchedules = sourceConfigs.map(s =>
      sourceName(s) -> SourceScheduleConfig(text(s, "schedule"), text(s, "schedule-time-zone"))
    ).filter(_._2 != SourceScheduleConfig()).toMap
    def setting[A](path: String, default: A)(read: String => A): A =
      if (Try(ingestion.getString(path)).toOption.forall(_.isBlank)) default else read(path)

    IngestionConfig(
      enabled = enabled,
      runOnStartup = runOnStartup,
      schedule = schedule,
      sources = sources,
      policy = policyFromConfig(config),
      scheduleTimeZone = scheduleTimeZone,
      // A value that is not a number, or not a boolean, fails startup
      historyRetentionDays = setting("history-retention-days", IngestionConfig().historyRetentionDays)(ingestion.getInt),
      sourceSchedules = sourceSchedules,
      runMissed = setting("run-missed", IngestionConfig().runMissed)(ingestion.getBoolean),
      maxConcurrentRuns = setting("max-concurrent-runs", IngestionConfig().maxConcurrentRuns)(ingestion.getInt)
    )
  }

  /**
   * Load the ingestion policy (allowed roots, URL restrictions) from Typesafe Config.
   *
   * `ingestion.allowed-roots` and `ingestion.url.allowed-hosts` are lists or comma-separated
   * strings; a blank value means "not set".
   */
  def policyFromConfig(config: Config): IngestionPolicyConfig = {
    def list(path: String): Option[Seq[String]] =
      if (!config.hasPath(path)) None
      else
        Try(config.getStringList(path).asScala.toSeq)
          .orElse(Try(config.getString(path).split(",").toSeq))
          .toOption
          .map(_.map(_.trim).filter(_.nonEmpty))
          .filter(_.nonEmpty)

    IngestionPolicyConfig(
      allowedRoots = list("ingestion.allowed-roots"),
      url = UrlPolicyConfig(
        allowedHosts = list("ingestion.url.allowed-hosts").getOrElse(Seq.empty),
        allowPrivateNetworks = Try(config.getBoolean("ingestion.url.allow-private-networks")).getOrElse(false)
      )
    )
  }

  /**
   * Apply the environment variables to `base` (the HOCON `ingestion` section):
   *
   *  - `INGEST_DIR` adds a directory source named `env-directory` (with `INGEST_PATTERNS` and
   *    `INGEST_RECURSIVE`) to the configured sources and enables ingestion;
   *  - `INGEST_ON_STARTUP` and `INGEST_SCHEDULE` set `run-on-startup`, which applies to every
   *    configured source, and `schedule`, for those without their own, whether or not `INGEST_DIR` is set;
   *  - `INGEST_SCHEDULE_TZ` sets `schedule-time-zone`, the time zone of a cron schedule.
   */
  def withEnv(base: IngestionConfig, env: Map[String, String] = sys.env): IngestionConfig = {
    def value(name: String): Option[String] = env.get(name).map(_.trim).filter(_.nonEmpty)

    val envDirectory = value("INGEST_DIR").map { path =>
      DirectorySourceConfig(
        name = EnvDirectorySourceName,
        path = path,
        patterns = value("INGEST_PATTERNS").map(_.split(",").map(_.trim).filter(_.nonEmpty).toSet)
          .getOrElse(DirectorySourceConfig.DefaultPatterns),
        recursive = value("INGEST_RECURSIVE").forall(_.equalsIgnoreCase("true"))
      )
    }

    base.copy(
      enabled = base.enabled || envDirectory.isDefined,
      runOnStartup = value("INGEST_ON_STARTUP").map(_.equalsIgnoreCase("true")).getOrElse(base.runOnStartup),
      schedule = value("INGEST_SCHEDULE").orElse(base.schedule),
      scheduleTimeZone = value("INGEST_SCHEDULE_TZ").orElse(base.scheduleTimeZone),
      // Appended, not replacing a configured source of the same name: that is a duplicate name,
      // reported by duplicateSourceNameErrors, rather than a HOCON source silently dropped
      sources = base.sources ++ envDirectory
    )
  }

  /** The `type` values of a configured source: an unnamed source is named after its type. */
  private[ingestion] val SourceTypeNames: Set[String] = Set("directory", "url", "database", "web", "crawler", "web-crawler", "s3")

  /** Name of the directory source `INGEST_DIR` adds. */
  val EnvDirectorySourceName: String = "env-directory"

  private def sourceType(config: Config): String = Try(config.getString("type")).getOrElse("directory")

  private def sourceName(config: Config): String = Try(config.getString("name")).getOrElse(sourceType(config))

  private def parseSource(config: Config): Option[SourceConfig] = {
    val name = sourceName(config)
    val enabled = Try(config.getBoolean("enabled")).getOrElse(true)
    val metadata = Try {
      config.getConfig("metadata").entrySet().asScala.map { entry =>
        entry.getKey -> entry.getValue.unwrapped().toString
      }.toMap
    }.getOrElse(Map.empty)
    // Not in a Try, unlike the others: ignoring a mistake here would store the secrets
    def secretQueryParams: Seq[String] =
      if (config.hasPath("secret-query-params")) config.getStringList("secret-query-params").asScala.toSeq.map(_.trim)
      else Seq.empty
    // Nor these: ignoring a mistake here could remove documents
    def removalLimit: Option[RemovalLimit] = {
      def whole(path: String, default: Int): Int =
        if (!config.hasPath(path)) default
        else if (config.getDouble(path).isWhole) config.getInt(path)
        else throw new ConfigException.BadValue(config.getValue(path).origin, path, "must be a whole number")
      Option.when(!config.hasPath("removal-limit") || config.getBoolean("removal-limit"))(RemovalLimit(
        percent = whole("removal-limit-percent", RemovalLimit().percent),
        min = whole("removal-limit-min", RemovalLimit().min)
      ))
    }

    sourceType(config) match {
      case "directory" =>
        val path = config.getString("path")
        val patterns = Try(config.getStringList("patterns").asScala.toSet)
          .getOrElse(Set("*.md", "*.txt", "*.pdf"))
        val recursive = Try(config.getBoolean("recursive")).getOrElse(true)
        val maxDepth = Try(config.getInt("max-depth")).getOrElse(10)

        Some(DirectorySourceConfig(
          name = name,
          path = path,
          patterns = patterns,
          recursive = recursive,
          maxDepth = maxDepth,
          metadata = metadata,
          enabled = enabled,
          removalLimit = removalLimit
        ))

      case "url" =>
        val urls = Try(config.getStringList("urls").asScala.toSeq)
          .getOrElse(Seq.empty)

        Some(UrlSourceConfig(
          name = name,
          urls = urls,
          metadata = metadata,
          enabled = enabled,
          secretQueryParams = secretQueryParams
        ))

      case "database" =>
        val url = Try(config.getString("url")).getOrElse("")
        val user = Try(config.getString("user")).getOrElse("")
        val password = Try(config.getString("password")).getOrElse("")
        val query = Try(config.getString("query")).getOrElse("")
        val idColumn = Try(config.getString("id-column")).getOrElse("id")
        val contentColumn = Try(config.getString("content-column")).getOrElse("content")
        val updatedAtColumn = Try(config.getString("updated-at-column")).toOption

        if (url.nonEmpty && query.nonEmpty) {
          Some(DatabaseSourceConfig(
            name = name,
            url = url,
            user = user,
            password = password,
            query = query,
            idColumn = idColumn,
            contentColumn = contentColumn,
            updatedAtColumn = updatedAtColumn,
            metadata = metadata,
            enabled = enabled
          ))
        } else {
          None
        }

      case "web" | "crawler" | "web-crawler" =>
        val seedUrls = Try(config.getStringList("seed-urls").asScala.toSeq)
          .orElse(Try(config.getStringList("urls").asScala.toSeq))
          .getOrElse(Seq.empty)
        val maxDepth = Try(config.getInt("max-depth")).getOrElse(3)
        val maxPages = Try(config.getInt("max-pages")).getOrElse(500)
        val followPatterns = Try(config.getStringList("follow-patterns").asScala.toSeq)
          .getOrElse(Seq("*"))
        val excludePatterns = Try(config.getStringList("exclude-patterns").asScala.toSeq)
          .getOrElse(Seq.empty)
        val respectRobotsTxt = Try(config.getBoolean("respect-robots-txt")).getOrElse(true)
        val delayMs = Try(config.getInt("delay-ms")).getOrElse(500)
        val timeoutMs = Try(config.getInt("timeout-ms")).getOrElse(30000)
        val sameDomainOnly = Try(config.getBoolean("same-domain-only")).getOrElse(true)

        if (seedUrls.nonEmpty) {
          Some(WebCrawlerSourceConfig(
            name = name,
            seedUrls = seedUrls,
            maxDepth = maxDepth,
            maxPages = maxPages,
            followPatterns = followPatterns,
            excludePatterns = excludePatterns,
            respectRobotsTxt = respectRobotsTxt,
            delayMs = delayMs,
            timeoutMs = timeoutMs,
            sameDomainOnly = sameDomainOnly,
            metadata = metadata,
            enabled = enabled,
            secretQueryParams = secretQueryParams,
            removalLimit = removalLimit
          ))
        } else {
          None
        }

      case "s3" =>
        val bucket = Try(config.getString("bucket")).getOrElse("")
        val prefix = Try(config.getString("prefix")).getOrElse("")
        val region = Try(config.getString("region")).getOrElse("us-east-1")
        val accessKeyId = Try(config.getString("access-key-id")).toOption.map(Secret(_))
        val secretAccessKey = Try(config.getString("secret-access-key")).toOption.map(Secret(_))
        val patterns = Try(config.getStringList("patterns").asScala.toSet)
          .getOrElse(Set("*.md", "*.txt", "*.pdf", "*.docx", "*.json", "*.xml", "*.html", "*.csv"))

        if (bucket.nonEmpty) {
          Some(S3SourceConfig(
            name = name,
            bucket = bucket,
            prefix = prefix,
            region = region,
            accessKeyId = accessKeyId,
            secretAccessKey = secretAccessKey,
            patterns = patterns,
            metadata = metadata,
            enabled = enabled,
            removalLimit = removalLimit
          ))
        } else {
          None
        }

      case _ =>
        None
    }
  }
}
