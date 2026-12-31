package org.llm4s.ragbox.service

import org.llm4s.vectorstore.MetadataFilter
import org.llm4s.vectorstore.MetadataFilter.{And, In}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The llm4s filter a request's `filter` becomes. What it finds is in `MetadataFilterSpec`. */
class MetadataFilterMappingSpec extends AnyFlatSpec with Matchers {

  "metadataFilter" should "ask for one of the values of a field" in {
    QueryService.metadataFilter(Map("lang" -> Seq("en", "de", "en"))) shouldBe Some(In("lang", Set("en", "de")))
  }

  it should "ask for every field" in {
    val filter = QueryService.metadataFilter(Map("lang" -> Seq("en"), "team" -> Seq("docs"), "year" -> Seq("2026")))
    def leaves(f: MetadataFilter): Set[MetadataFilter] = f match {
      case And(left, right) => leaves(left) ++ leaves(right)
      case leaf => Set(leaf)
    }
    filter.map(leaves) shouldBe Some(Set(In("lang", Set("en")), In("team", Set("docs")), In("year", Set("2026"))))
  }

  it should "be no filter without fields, and match nothing for a field without values" in {
    QueryService.metadataFilter(Map.empty) shouldBe None
    QueryService.metadataFilter(Map("lang" -> Nil)) shouldBe Some(In("lang", Set.empty))
  }
}
