package org.llm4s.ragbox.config

import com.typesafe.config.{ConfigException, ConfigFactory}
import org.llm4s.ragbox.ConfigLoader
import org.llm4s.ragbox.testkit.TestFixtures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters._

class DocumentsConfigSpec extends AnyFlatSpec with Matchers {

  /** application.conf's `documents` section with MAX_DOCUMENT_TEXT_MB set to `value`. */
  private def maxTextMb(value: Option[String]): Int =
    ConfigLoader.parseConfig(
      ConfigFactory.parseResources("application.conf")
        .withFallback(ConfigFactory.parseMap(value.map("MAX_DOCUMENT_TEXT_MB" -> _).toMap.asJava))
        .resolve()
    ).documents.maxTextMb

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
}
