package org.llm4s.ragbox

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** ragbox-core is for programs without the HTTP server too: nothing may bring that back in. */
class CoreClasspathSpec extends AnyFlatSpec with Matchers {

  "ragbox-core" should "have neither http4s nor the server on its classpath" in {
    // Request is in http4s-core, which every http4s module needs
    Seq("org/http4s/Request.class", "org/llm4s/ragbox/Main.class")
      .filter(getClass.getClassLoader.getResource(_) != null) shouldBe empty
  }
}
