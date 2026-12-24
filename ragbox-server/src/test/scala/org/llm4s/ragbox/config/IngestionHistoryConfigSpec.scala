package org.llm4s.ragbox.config

import com.typesafe.config.{ConfigException, ConfigFactory}
import org.llm4s.ragbox.ConfigLoader
import org.llm4s.ragbox.ingestion.IngestionConfig
import org.llm4s.ragbox.testkit.TestFixtures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters._

class IngestionHistoryConfigSpec extends AnyFlatSpec with Matchers {

  /** application.conf's `ingestion` section with these environment variables. */
  private def ingestion(env: (String, String)*): IngestionConfig =
    ConfigLoader.parseConfig(
      ConfigFactory.parseResources("application.conf").withFallback(ConfigFactory.parseMap(env.toMap.asJava)).resolve()
    ).ingestion

  private def retention(value: Option[String]): Int = ingestion(value.map("INGEST_HISTORY_RETENTION_DAYS" -> _).toSeq*).historyRetentionDays

  "INGEST_HISTORY_RETENTION_DAYS" should "be 90 unless set, and at least 1" in {
    retention(None) shouldBe 90
    retention(Some("")) shouldBe 90
    retention(Some("30")) shouldBe 30
    a[ConfigException] should be thrownBy retention(Some("a month"))
    def errors(days: Int) = TestFixtures.testAppConfig.copy(ingestion = TestFixtures.testAppConfig.ingestion.copy(historyRetentionDays = days))
      .validate().filter(_.contains("INGEST_HISTORY_RETENTION_DAYS"))
    errors(0) should have size 1
    errors(1) shouldBe empty
  }

  "INGEST_RUN_MISSED and INGEST_MAX_CONCURRENT_RUNS" should "be off and 2 unless set, and refused when they make no sense" in {
    def settings(env: (String, String)*) = { val i = ingestion(env*); (i.runMissed, i.maxConcurrentRuns) }
    settings() shouldBe (false, 2)
    settings("INGEST_RUN_MISSED" -> "", "INGEST_MAX_CONCURRENT_RUNS" -> "") shouldBe (false, 2)
    settings("INGEST_RUN_MISSED" -> "true", "INGEST_MAX_CONCURRENT_RUNS" -> "5") shouldBe (true, 5)
    a[ConfigException] should be thrownBy settings("INGEST_RUN_MISSED" -> "maybe")
    val none = TestFixtures.testAppConfig.copy(ingestion = IngestionConfig(maxConcurrentRuns = 0))
    none.validate().filter(_.contains("INGEST_MAX_CONCURRENT_RUNS")) should have size 1
  }
}
