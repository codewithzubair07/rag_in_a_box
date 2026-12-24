package org.llm4s.ragbox.config

import com.typesafe.config.{ConfigException, ConfigFactory}
import org.llm4s.ragbox.ConfigLoader
import org.llm4s.ragbox.testkit.TestFixtures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters._

class IngestionHistoryConfigSpec extends AnyFlatSpec with Matchers {

  /** application.conf's `ingestion` section with INGEST_HISTORY_RETENTION_DAYS set to `value`. */
  private def retention(value: Option[String]): Int =
    ConfigLoader.parseConfig(
      ConfigFactory.parseResources("application.conf")
        .withFallback(ConfigFactory.parseMap(value.map("INGEST_HISTORY_RETENTION_DAYS" -> _).toMap.asJava))
        .resolve()
    ).ingestion.historyRetentionDays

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
}
