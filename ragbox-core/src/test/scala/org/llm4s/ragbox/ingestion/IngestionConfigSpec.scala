package org.llm4s.ragbox.ingestion

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import com.typesafe.config.ConfigFactory

class IngestionConfigSpec extends AnyFlatSpec with Matchers {

  "DirectorySourceConfig" should "convert patterns to extensions" in {
    val config = DirectorySourceConfig(
      name = "test",
      path = "/data",
      patterns = Set("*.md", "*.txt", "*.pdf")
    )

    config.extensions should contain allOf ("md", "txt", "pdf")
  }

  it should "handle extensions with dots" in {
    val config = DirectorySourceConfig(
      name = "test",
      path = "/data",
      patterns = Set(".md", ".txt")
    )

    config.extensions should contain allOf ("md", "txt")
  }

  "UrlSourceConfig" should "store URLs" in {
    val config = UrlSourceConfig(
      name = "web",
      urls = Seq("https://example.com", "https://test.com")
    )

    config.urls.size `shouldBe` 2
    config.sourceType `shouldBe` "url"
  }

  private implicit class SourceConfigOps(sc: SourceConfig) {
    def sourceType: String = sc match {
      case _: DirectorySourceConfig => "directory"
      case _: UrlSourceConfig => "url"
      case _: DatabaseSourceConfig => "database"
      case _: WebCrawlerSourceConfig => "web"
      case _: S3SourceConfig => "s3"
    }
  }

  "DatabaseSourceConfig" should "store connection details" in {
    val config = DatabaseSourceConfig(
      name = "mydb",
      url = "jdbc:postgresql://localhost:5432/test",
      user = "user",
      password = "pass",
      query = "SELECT id, content FROM docs"
    )

    config.url should include ("postgresql")
    config.idColumn `shouldBe` "id"
    config.contentColumn `shouldBe` "content"
  }

  it should "mask its URL's passwords in the middle of a text, keeping the text around the URL" in {
    def mask(url: String, text: String): String =
      DatabaseSourceConfig(name = "db", url = url, user = "", password = "", query = "SELECT 1").maskPasswords(text)

    mask("jdbc:x://db/kb?password=s3 cret", "Bad URL 'jdbc:x://db/kb?password=s3 cret': no driver & no port") shouldBe
      "Bad URL 'jdbc:x://db/kb?password=****': no driver & no port"
    mask("jdbc:x://me:s3:c@ret@db/kb", "Bad URL (jdbc:x://me:s3:c@ret@db/kb), ask a@b.c") shouldBe
      "Bad URL (jdbc:x://me:****@db/kb), ask a@b.c"
    // Only part of the URL
    mask("jdbc:x://me:s3cret@db/kb", "Unknown host me:s3cret@db") shouldBe "Unknown host me:****@db"
    mask("jdbc:x://db/kb?password=s3cret", "Bad query ?password=s3cret") shouldBe "Bad query ?password=****"
    mask("jdbc:x://db/kb", "Connection to db:5432 refused") shouldBe "Connection to db:5432 refused"
  }

  "IngestionConfig" should "load from typesafe config" in {
    val configString =
      """
        |ingestion {
        |  enabled = true
        |  run-on-startup = true
        |  schedule = "0 */6 * * *"
        |  sources = [
        |    {
        |      type = "directory"
        |      name = "docs"
        |      path = "/data/docs"
        |      patterns = ["*.md", "*.txt"]
        |      recursive = true
        |    }
        |  ]
        |}
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val ingestionConfig = IngestionConfig.fromConfig(config)

    ingestionConfig.enabled `shouldBe` true
    ingestionConfig.runOnStartup `shouldBe` true
    ingestionConfig.schedule `shouldBe` Some("0 */6 * * *")
    ingestionConfig.sources.size `shouldBe` 1

    ingestionConfig.sources.head match {
      case dir: DirectorySourceConfig =>
        dir.name `shouldBe` "docs"
        dir.path `shouldBe` "/data/docs"
        dir.recursive `shouldBe` true
      case _ => fail("Expected DirectorySourceConfig")
    }
  }

  it should "load URL sources" in {
    val configString =
      """
        |ingestion {
        |  enabled = true
        |  sources = [
        |    {
        |      type = "url"
        |      name = "web"
        |      urls = ["https://example.com/doc1", "https://example.com/doc2"]
        |    }
        |  ]
        |}
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val ingestionConfig = IngestionConfig.fromConfig(config)

    ingestionConfig.sources.head match {
      case url: UrlSourceConfig =>
        url.urls.size `shouldBe` 2
      case _ => fail("Expected UrlSourceConfig")
    }
  }

  it should "load database sources" in {
    val configString =
      """
        |ingestion {
        |  enabled = true
        |  sources = [
        |    {
        |      type = "database"
        |      name = "mydb"
        |      url = "jdbc:postgresql://localhost/test"
        |      user = "testuser"
        |      password = "testpass"
        |      query = "SELECT id, content FROM documents"
        |      id-column = "doc_id"
        |      content-column = "body"
        |    }
        |  ]
        |}
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val ingestionConfig = IngestionConfig.fromConfig(config)

    ingestionConfig.sources.head match {
      case db: DatabaseSourceConfig =>
        db.url should include ("postgresql")
        db.user `shouldBe` "testuser"
        db.idColumn `shouldBe` "doc_id"
        db.contentColumn `shouldBe` "body"
      case _ => fail("Expected DatabaseSourceConfig")
    }
  }

  it should "load web crawler sources" in {
    val configString =
      """
        |ingestion {
        |  enabled = true
        |  sources = [
        |    {
        |      type = "web"
        |      name = "company-docs"
        |      seed-urls = ["https://docs.example.com", "https://help.example.com"]
        |      max-depth = 3
        |      max-pages = 100
        |      follow-patterns = ["docs.example.com/*", "help.example.com/*"]
        |      exclude-patterns = ["*/api/*", "*/changelog/*"]
        |      respect-robots-txt = true
        |      delay-ms = 1000
        |      timeout-ms = 60000
        |      same-domain-only = true
        |    }
        |  ]
        |}
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val ingestionConfig = IngestionConfig.fromConfig(config)

    ingestionConfig.sources.head match {
      case web: WebCrawlerSourceConfig =>
        web.name `shouldBe` "company-docs"
        web.seedUrls.size `shouldBe` 2
        web.maxDepth `shouldBe` 3
        web.maxPages `shouldBe` 100
        web.followPatterns.size `shouldBe` 2
        web.excludePatterns.size `shouldBe` 2
        web.respectRobotsTxt `shouldBe` true
        web.delayMs `shouldBe` 1000
        web.timeoutMs `shouldBe` 60000
        web.sameDomainOnly `shouldBe` true
      case _ => fail("Expected WebCrawlerSourceConfig")
    }
  }

  it should "load web crawler with default values" in {
    val configString =
      """
        |ingestion {
        |  enabled = true
        |  sources = [
        |    {
        |      type = "web"
        |      name = "simple-crawler"
        |      seed-urls = ["https://example.com"]
        |    }
        |  ]
        |}
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val ingestionConfig = IngestionConfig.fromConfig(config)

    ingestionConfig.sources.head match {
      case web: WebCrawlerSourceConfig =>
        web.name `shouldBe` "simple-crawler"
        web.seedUrls.size `shouldBe` 1
        web.maxDepth `shouldBe` 3  // default
        web.maxPages `shouldBe` 500  // default
        web.followPatterns `shouldBe` Seq("*")  // default
        web.excludePatterns `shouldBe` Seq.empty  // default
        web.respectRobotsTxt `shouldBe` true  // default
        web.delayMs `shouldBe` 500  // default
        web.timeoutMs `shouldBe` 30000  // default
        web.sameDomainOnly `shouldBe` true  // default
      case _ => fail("Expected WebCrawlerSourceConfig")
    }
  }

  it should "return empty config when ingestion section missing" in {
    val config = ConfigFactory.parseString("{}")
    val ingestionConfig = IngestionConfig.fromConfig(config)

    ingestionConfig.enabled `shouldBe` false
    ingestionConfig.sources `shouldBe` empty
  }

  it should "load metadata for sources" in {
    val configString =
      """
        |ingestion {
        |  enabled = true
        |  sources = [
        |    {
        |      type = "directory"
        |      name = "docs"
        |      path = "/data"
        |      metadata {
        |        source = "internal"
        |        team = "engineering"
        |      }
        |    }
        |  ]
        |}
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val ingestionConfig = IngestionConfig.fromConfig(config)

    ingestionConfig.sources.head.metadata should contain ("source" -> "internal")
    ingestionConfig.sources.head.metadata should contain ("team" -> "engineering")
  }

  private val hoconWithUrlSource = IngestionConfig.fromConfig(ConfigFactory.parseString(
    """ingestion {
      |  enabled = true
      |  sources = [{ type = "url", name = "site", urls = ["https://example.com/a"] }]
      |}""".stripMargin
  ))

  "IngestionConfig.withEnv" should "apply INGEST_ON_STARTUP and INGEST_SCHEDULE without INGEST_DIR" in {
    val config = IngestionConfig.withEnv(hoconWithUrlSource, Map("INGEST_ON_STARTUP" -> "true", "INGEST_SCHEDULE" -> "0 2 * * *"))
    config.runOnStartup shouldBe true
    config.schedule shouldBe Some("0 2 * * *")
    config.activeSources.map(_.name) shouldBe Seq("site")
  }

  it should "add the INGEST_DIR source to the configured ones" in {
    val config = IngestionConfig.withEnv(hoconWithUrlSource, Map("INGEST_DIR" -> "/data", "INGEST_PATTERNS" -> "*.md, *.rst", "INGEST_RECURSIVE" -> "false"))
    config.activeSources.map(_.name) shouldBe Seq("site", "env-directory")
    val dir = config.sources.collectFirst { case d: DirectorySourceConfig => d }.get
    (dir.path, dir.patterns, dir.recursive) shouldBe ("/data", Set("*.md", "*.rst"), false)
  }

  it should "enable ingestion for INGEST_DIR alone, and leave the HOCON settings without env vars" in {
    val dirOnly = IngestionConfig.withEnv(IngestionConfig(), Map("INGEST_DIR" -> "/data"))
    dirOnly.enabled shouldBe true
    dirOnly.activeSources.map(_.name) shouldBe Seq("env-directory")

    val hocon = hoconWithUrlSource.copy(runOnStartup = true, schedule = Some("daily"))
    IngestionConfig.withEnv(hocon, Map("INGEST_SCHEDULE" -> " ")) shouldBe hocon
  }

  "IngestionConfig.parsedSchedule" should "report an invalid schedule" in {
    IngestionConfig(schedule = Some("0 0 * *")).parsedSchedule.get.isLeft shouldBe true
    IngestionConfig(schedule = Some("0 0 * * *")).parsedSchedule.get.isRight shouldBe true
    IngestionConfig().parsedSchedule shouldBe None
  }

  "AppConfig.validate" should "fail startup on an invalid ingestion schedule" in {
    val config = org.llm4s.ragbox.testkit.TestFixtures.testAppConfig
    config.copy(ingestion = IngestionConfig(schedule = Some("every day"))).validate().exists(_.contains("Invalid ingestion schedule")) shouldBe true
    config.copy(ingestion = IngestionConfig(schedule = Some("0 3 * * 1"))).validate().exists(_.contains("schedule")) shouldBe false
  }

  "INGEST_SCHEDULE_TZ" should "set the time zone cron schedules are evaluated in" in {
    val config = IngestionConfig.withEnv(hoconWithUrlSource, Map("INGEST_SCHEDULE" -> "0 2 * * *", "INGEST_SCHEDULE_TZ" -> " Asia/Tokyo "))
    config.scheduleTimeZone shouldBe Some("Asia/Tokyo")
    config.scheduleZone shouldBe Right(java.time.ZoneId.of("Asia/Tokyo"))
    // 02:00 in Tokyo is 17:00 UTC the day before
    config.parsedSchedule.get.toOption.get.nextRun(java.time.Instant.parse("2026-03-10T12:00:00Z")) shouldBe
      Some(java.time.Instant.parse("2026-03-10T17:00:00Z"))
  }

  it should "default to the server's time zone, and be read from HOCON schedule-time-zone" in {
    IngestionConfig().scheduleZone shouldBe Right(java.time.ZoneId.systemDefault())
    IngestionConfig.withEnv(IngestionConfig(), Map("INGEST_SCHEDULE_TZ" -> "  ")).scheduleTimeZone shouldBe None
    val hocon = IngestionConfig.fromConfig(ConfigFactory.parseString(
      """ingestion { schedule = "daily", schedule-time-zone = "+02:00" }"""
    ))
    hocon.scheduleZone shouldBe Right(java.time.ZoneOffset.ofHours(2))
    IngestionConfig.withEnv(hocon, Map("INGEST_SCHEDULE_TZ" -> "UTC")).scheduleTimeZone shouldBe Some("UTC")
  }

  it should "fail startup when it is not a time zone, schedule or not" in {
    val config = org.llm4s.ragbox.testkit.TestFixtures.testAppConfig
    val withSchedule = config.copy(ingestion = IngestionConfig(schedule = Some("daily"), scheduleTimeZone = Some("Mars/Olympus")))
    val errors = withSchedule.validate()
    errors.filter(_.contains("INGEST_SCHEDULE_TZ")) shouldBe Seq(
      "Invalid INGEST_SCHEDULE_TZ 'Mars/Olympus': use an IANA time zone such as Europe/London or UTC, or an offset such as +02:00"
    )
    // Reported once, not again as a schedule error
    errors.exists(_.contains("Invalid ingestion schedule")) shouldBe false
    withSchedule.ingestion.parsedSchedule.get.isLeft shouldBe true
    config.copy(ingestion = IngestionConfig(scheduleTimeZone = Some("nowhere"))).validate().exists(_.contains("INGEST_SCHEDULE_TZ")) shouldBe true
    config.copy(ingestion = IngestionConfig(schedule = Some("daily"), scheduleTimeZone = Some("Europe/Berlin"))).validate()
      .exists(_.contains("INGEST_SCHEDULE_TZ")) shouldBe false
  }

  "AppConfig.validate" should "reject ingestion sources named like API sync sources" in {
    val config = org.llm4s.ragbox.testkit.TestFixtures.testAppConfig
    def errors(name: String) = config.copy(ingestion = IngestionConfig(sources = Seq(UrlSourceConfig(name, Seq("https://example.com/")))))
      .validate().filter(_.contains("reserved for API sync sources"))
    errors("api") should have size 1
    errors("api:url") should have size 1
    errors("api:directory:/data") should have size 1
    errors("apis") shouldBe empty
    errors("docs") shouldBe empty
  }

  "AppConfig.validate" should "reject duplicate ingestion source names" in {
    val config = org.llm4s.ragbox.testkit.TestFixtures.testAppConfig
    def errors(ingestion: IngestionConfig) = config.copy(ingestion = ingestion).validate().filter(_.contains("must be unique"))
    val docs = UrlSourceConfig("docs", Seq("https://example.com/"))
    val docsDir = DirectorySourceConfig("docs", "/data")
    errors(IngestionConfig(sources = Seq(docs, docsDir))) shouldBe Seq(
      "Ingestion source name 'docs' is used by 2 sources; source names must be unique"
    )
    // Disabled sources count too; each duplicated name is reported once
    errors(IngestionConfig(sources = Seq(docs, docsDir.copy(enabled = false), docs, UrlSourceConfig("a", Nil), UrlSourceConfig("a", Nil)))) shouldBe Seq(
      "Ingestion source name 'a' is used by 2 sources; source names must be unique",
      "Ingestion source name 'docs' is used by 3 sources; source names must be unique"
    )
    errors(IngestionConfig(sources = Seq(docs, docsDir.copy(name = "dir")))) shouldBe empty
    errors(IngestionConfig()) shouldBe empty
  }

  it should "reject unnamed HOCON sources of the same type, which are named after it" in {
    val hocon = IngestionConfig.fromConfig(ConfigFactory.parseString(
      """ingestion {
        |  enabled = true
        |  sources = [{ type = "directory", path = "/a" }, { type = "directory", path = "/b" }]
        |}""".stripMargin
    ))
    hocon.duplicateSourceNameErrors shouldBe Seq(
      "Ingestion source name 'directory' is used by 2 sources; source names must be unique " +
        "(a source without a name is named after its type, 'directory': give each source a unique name)"
    )
  }

  it should "reject a HOCON source named env-directory when INGEST_DIR is set" in {
    val hocon = IngestionConfig.fromConfig(ConfigFactory.parseString(
      """ingestion {
        |  enabled = true
        |  sources = [{ type = "directory", name = "env-directory", path = "/docs" }]
        |}""".stripMargin
    ))
    hocon.duplicateSourceNameErrors shouldBe empty
    val withDir = IngestionConfig.withEnv(hocon, Map("INGEST_DIR" -> "/data"))
    // Both are kept, not the HOCON source silently replaced
    withDir.sources.map(_.name) shouldBe Seq("env-directory", "env-directory")
    withDir.duplicateSourceNameErrors shouldBe Seq(
      "Ingestion source name 'env-directory' is used by 2 sources; source names must be unique " +
        "('env-directory' is the name of the INGEST_DIR source: rename the configured source or unset INGEST_DIR)"
    )
    // A differently named HOCON directory source alongside INGEST_DIR is fine
    IngestionConfig.withEnv(hoconWithUrlSource, Map("INGEST_DIR" -> "/data")).duplicateSourceNameErrors shouldBe empty
  }

  "The removal limit" should "be read for directory, web and s3 sources, and default to 20% and 10" in {
    def limits(settings: String) = IngestionConfig.fromConfig(ConfigFactory.parseString(
      s"""ingestion.sources = [
         |  { type = "directory", name = "d", path = "/data", $settings }
         |  { type = "web", name = "w", seed-urls = ["https://example.com/"], $settings }
         |  { type = "s3", name = "s", bucket = "b", $settings }
         |]""".stripMargin
    )).sources.collect {
      case d: DirectorySourceConfig => d.removalLimit
      case w: WebCrawlerSourceConfig => w.removalLimit
      case s: S3SourceConfig => s.removalLimit
    }
    limits("") shouldBe Seq.fill(3)(Some(RemovalLimit(percent = 20, min = 10)))
    limits("removal-limit-percent = 5, removal-limit-min = 3") shouldBe Seq.fill(3)(Some(RemovalLimit(percent = 5, min = 3)))
    limits("removal-limit = false") shouldBe Seq.fill(3)(None)

    // Ignoring the mistake could remove documents. 0.2 is not 20%
    Seq("removal-limit = maybe", "removal-limit-percent = lots", "removal-limit-percent = 0.2", "removal-limit-min = 1.5").foreach { bad =>
      val error = the[com.typesafe.config.ConfigException] thrownBy limits(bad)
      error.getMessage should include(bad.takeWhile(_ != ' '))
    }
  }

  it should "fail startup when it is out of range" in {
    def errors(limit: RemovalLimit) = org.llm4s.ragbox.testkit.TestFixtures.testAppConfig.copy(ingestion = IngestionConfig(sources = Seq(
      DirectorySourceConfig("docs", "/data", removalLimit = Some(limit))
    ))).validate().filter(_.contains("removal-limit"))

    errors(RemovalLimit(percent = 0, min = 1)) shouldBe empty
    errors(RemovalLimit(percent = 100)) shouldBe empty
    errors(RemovalLimit(percent = 101, min = 0)) shouldBe Seq(
      "Ingestion source 'docs': removal-limit-percent must be between 0 and 100 (got 101)",
      "Ingestion source 'docs': removal-limit-min must be at least 1 (got 0)"
    )
    errors(RemovalLimit(percent = -1)) should have size 1
  }

  "secret-query-params" should "be read for url and web sources, and refused when not a list" in {
    def sources(value: String) = IngestionConfig.fromConfig(ConfigFactory.parseString(
      s"""ingestion.sources = [
         |  { type = "url", name = "u", urls = ["https://example.com/"], $value }
         |  { type = "web", name = "w", seed-urls = ["https://example.com/"], $value }
         |]""".stripMargin
    )).sources
    def names(value: String) = sources(value).collect {
      case u: UrlSourceConfig => u.secretQueryParams
      case w: WebCrawlerSourceConfig => w.secretQueryParams
    }
    names("""secret-query-params = [" token ", "sig"]""") shouldBe Seq(Seq("token", "sig"), Seq("token", "sig"))
    names("") shouldBe Seq(Nil, Nil)
    // Ignoring the mistake would store the secrets
    val error = the[com.typesafe.config.ConfigException] thrownBy names("""secret-query-params = "token=s3cret"""")
    error.getMessage should not include "s3cret"
  }

  it should "fail startup when an entry is not a name, or two documents would get the same id" in {
    val config = org.llm4s.ragbox.testkit.TestFixtures.testAppConfig
    def errors(sources: SourceConfig*) = {
      val all = config.copy(ingestion = IngestionConfig(sources = sources)).validate().filter(_.contains("secret-query-params"))
      all.foreach(_ should not include "s3cret")
      all
    }
    val page = "https://example.com/page"
    def pages(name: String, urls: String*) = UrlSourceConfig(name, urls, secretQueryParams = Seq("token"))

    Seq("token=s3cret", "?token", " ").foreach { bad =>
      errors(pages("u", page).copy(secretQueryParams = Seq("sig", bad))) shouldBe
        Seq("Ingestion source 'u': secret-query-params takes names of query parameters, such as token, without a value")
      errors(WebCrawlerSourceConfig("w", Seq(page), secretQueryParams = Seq(bad))) should have size 1
    }

    errors(pages("u", s"$page?token=s3cret1&key=s3cret", s"$page?token=s3cret2&key=s3cret")) shouldBe Seq(
      s"Ingestion sources 'u': several URLs become '$page?key=****' without their secret-query-params, " +
        "so their documents would replace each other; keep one of them"
    )
    errors(pages("a", s"$page?token=s3cret"), UrlSourceConfig("b", Seq(page), enabled = false)).head should include("'a', 'b'")
    // The document of a crawled page has no query in its id
    errors(pages("a", s"$page?token=s3cret"), WebCrawlerSourceConfig("w", Seq(s"$page?token=s3cret"))) should have size 1

    errors(pages("u", s"$page?token=s3cret&id=1", s"$page?token=s3cret&id=2", s"$page?token=s3cret&id=2")) shouldBe empty
    // Without the setting nothing is new, also where sources share a URL
    errors(UrlSourceConfig("a", Seq(page, s"$page?token=1", s"$page?token=2")), UrlSourceConfig("b", Seq(page)),
      WebCrawlerSourceConfig("w", Seq(page, s"$page?token=1"))) shouldBe empty
  }

  "The schedule of a source" should "be its own, or the default one, or off" in {
    val config = IngestionConfig.fromConfig(ConfigFactory.parseString(
      """ingestion { schedule = "daily", schedule-time-zone = "Europe/London", sources = [
        |  { type = "url", name = "default", urls = [] }
        |  { type = "url", name = "own", urls = [], schedule = " 30m " }
        |  { type = "url", name = "zone", urls = [], schedule-time-zone = "UTC" }
        |  { type = "url", name = "off", urls = [], schedule = off }
        |  { type = "url", urls = [], schedule = "2h" }
        |] }""".stripMargin
    ))
    config.scheduleOf("default") shouldBe ScheduleSetting("daily", "Europe/London")
    config.scheduleOf("own") shouldBe ScheduleSetting("30m", "Europe/London")
    config.scheduleOf("zone") shouldBe ScheduleSetting("daily", "UTC")
    config.scheduleOf("off").parsed shouldBe Right(IngestionSchedule.Off)
    config.scheduleOf("url").schedule shouldBe "2h"
    config.scheduleErrors shouldBe empty
    IngestionConfig().scheduleOf("x").parsed shouldBe Right(IngestionSchedule.Off)
    // The environment sets the default only
    IngestionConfig.withEnv(config, Map("INGEST_SCHEDULE" -> "6h")).scheduleOf("own").schedule shouldBe "30m"

    val errors = config.copy(sourceSchedules = Map(
      "a" -> SourceScheduleConfig(schedule = Some("often")), "b" -> SourceScheduleConfig(timeZone = Some("Mars"))
    )).scheduleErrors
    errors.map(_.takeWhile(_ != ':')) shouldBe Seq("Ingestion source 'a'", "Ingestion source 'b'")
    errors.last should include("Invalid time zone 'Mars'")
  }
}
