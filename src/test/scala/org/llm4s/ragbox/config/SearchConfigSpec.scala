package org.llm4s.ragbox.config

import org.llm4s.ragbox.testkit.TestFixtures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SearchConfigSpec extends AnyFlatSpec with Matchers {

  "RAG_TOP_K" should "fail validation outside 1 to 100, like a request's topK" in {
    def errors(topK: Int) = {
      val rag = TestFixtures.testAppConfig.rag
      TestFixtures.testAppConfig.copy(rag = rag.copy(search = rag.search.copy(topK = topK))).validate().filter(_.contains("RAG_TOP_K"))
    }
    errors(0) shouldBe List("RAG_TOP_K: topK must be at least 1 (got 0)")
    errors(101) shouldBe List("RAG_TOP_K: topK must be at most 100 (got 101)")
    errors(1) shouldBe empty
    errors(100) shouldBe empty
  }
}
