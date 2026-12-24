package org.llm4s.ragbox.config

import com.typesafe.config.{ConfigException, ConfigFactory}
import org.llm4s.ragbox.ConfigLoader
import org.llm4s.ragbox.testkit.TestFixtures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters._

class DocumentsConfigSpec extends AnyFlatSpec with Matchers {

  /** application.conf's `documents` section with these variables set. */
  private def documents(env: (String, String)*): DocumentsConfig =
    ConfigLoader.parseConfig(
      ConfigFactory.parseResources("application.conf").withFallback(ConfigFactory.parseMap(env.toMap.asJava)).resolve()
    ).documents

  private def maxTextMb(value: Option[String]): Int = documents(value.map("MAX_DOCUMENT_TEXT_MB" -> _).toSeq*).maxTextMb

  "MAX_DOCUMENT_TEXT_MB" should "be 50 unless set, and refuse a value that is not a number" in {
    maxTextMb(None) shouldBe 50
    maxTextMb(Some("")) shouldBe 50
    maxTextMb(Some("5")) shouldBe 5
    a[ConfigException] should be thrownBy maxTextMb(Some("large"))
  }

  it should "fail validation outside 1 to 500" in {
    def errors(mb: Int) =
      TestFixtures.testAppConfig.copy(documents = DocumentsConfig(mb)).validate().filter(_.contains("MAX_DOCUMENT_TEXT_MB"))
    Seq(0, 501).foreach(errors(_) should have size 1)
    Seq(1, 500).foreach(errors(_) shouldBe empty)
  }

  "INDEX_MAX_CONCURRENT_DOCUMENTS" should "be 4 unless set, and at least 1" in {
    documents().maxConcurrentIndexing shouldBe 4
    documents("INDEX_MAX_CONCURRENT_DOCUMENTS" -> "9").maxConcurrentIndexing shouldBe 9
    def errors(n: Int) = TestFixtures.testAppConfig.copy(documents = DocumentsConfig(maxConcurrentIndexing = n)).validate()
      .filter(_.contains("INDEX_MAX_CONCURRENT_DOCUMENTS"))
    errors(0) should have size 1
    errors(1) shouldBe empty
  }
}
