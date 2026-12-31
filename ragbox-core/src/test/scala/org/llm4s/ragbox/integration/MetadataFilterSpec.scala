package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.rag.RAGQueryOptions
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.service.{AnswerEvent, QueryService, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, FakeLLM, PgVectorFixture, TestPrincipals}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Searches and queries narrowed by document metadata (#169), on the vector and the keyword search of a real database:
 * a filter leaves out what does not match, and never adds what the caller may not read.
 */
class MetadataFilterSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val question = "photovoltaic solar panels"
  private val Overrides = RAGService.SettingsOverride

  private type Fields = Map[String, Seq[String]]

  private final case class Fixture(service: RAGService, llm: FakeLLM, embeddings: FakeEmbeddings) {

    /** Store a document that answers [[question]], and names itself in its text. */
    def put(id: String, metadata: Map[String, String], collection: Option[String] = None, readers: Seq[String] = Nil): IO[Unit] =
      service.upsertAs(id, s"Photovoltaic solar panels convert sunlight ($id).", metadata, collection, Some(readers), None).void

    private def streamed(events: fs2.Stream[IO, AnswerEvent]): IO[Set[String]] = events.compile.toList.map(_.flatMap {
      case AnswerEvent.Contexts(contexts) => contexts.flatMap(_.documentId)
      case AnswerEvent.Completed(response) => response.contexts.flatMap(_.documentId)
      case AnswerEvent.Delta(_) => Nil
    }.toSet)

    /** Every way to search with a filter, each with the documents it finds. */
    def paths(principal: Principal, fields: Fields, pattern: String): Seq[(String, IO[Set[String]])] = {
      val filter = QueryService.metadataFilter(fields)
      def answer(overrides: RAGService.SettingsOverride) =
        service.answer(principal, question, pattern, Some(10), overrides, filter).map(_.contexts.flatMap(_.documentId).toSet)
      Seq(
        "search" -> service.searchAs(principal, question, pattern, Some(10), filter).map(_.results.flatMap(_.documentId).toSet),
        "query" -> answer(Overrides.Empty),
        "query, vectors only" -> answer(Overrides(fusionStrategy = Some("vector_only"))),
        "query, keywords only" -> answer(Overrides(fusionStrategy = Some("keyword_only"))),
        "query, reranked by the model" -> answer(Overrides(reranking = Some("llm"))),
        "query stream" -> streamed(service.answerStream(principal, question, pattern, Some(10), Overrides.Empty, filter))
      )
    }

    /** Check that every path finds exactly `expected`, and shows the model no other document. */
    def finds(principal: Principal, fields: Fields, pattern: String = "*")(expected: String*): IO[Unit] =
      paths(principal, fields, pattern).traverse_ { case (path, run) =>
        for {
          before <- IO(llm.requests.size)
          found <- run
          asked <- IO(llm.requests.drop(before).flatMap(_._1.messages.map(_.content)).mkString("\n"))
        } yield withClue(s"$path, ${principal.id}, $fields: ") {
          found shouldBe expected.toSet
          """\((\w+)\)\.""".r.findAllMatchIn(asked).map(_.group(1)).toSet -- expected shouldBe empty
        }
      }
  }

  private def withFixture(test: Fixture => IO[Any]): Unit = withContainers { pg =>
    val (llm, embeddings) = (FakeLLM(), FakeEmbeddings())
    ragService(freshDatabase(pg), embeddings, Some(llm)).use(service => test(Fixture(service, llm, embeddings))).void.unsafeRunSync()
  }

  "A filter" should "find documents that have one of the values of every field, on every path" in withFixture { f =>
    val admin = TestPrincipals.Admin
    for {
      _ <- f.put("guide", Map("lang" -> "en", "team" -> "docs"))
      _ <- f.put("faq", Map("lang" -> "en", "team" -> "support"))
      _ <- f.put("anleitung", Map("lang" -> "de", "team" -> "docs"))
      _ <- f.put("untagged", Map.empty)
      _ <- f.finds(admin, Map.empty)("guide", "faq", "anleitung", "untagged")
      _ <- f.finds(admin, Map("lang" -> Seq("en")))("guide", "faq")
      _ <- f.finds(admin, Map("lang" -> Seq("en", "de")))("guide", "faq", "anleitung")
      _ <- f.finds(admin, Map("lang" -> Seq("en"), "team" -> Seq("docs", "support")))("guide", "faq")
      _ <- f.finds(admin, Map("lang" -> Seq("de"), "team" -> Seq("docs")))("anleitung")
      _ <- f.finds(admin, Map("lang" -> Seq("de"), "team" -> Seq("support")))()
    } yield succeed
  }

  it should "find nothing for an unknown field or value, and compare names and values exactly" in withFixture { f =>
    val admin = TestPrincipals.Admin
    val odd = "it's 100% \"odd\"; -- ?"
    for {
      _ <- f.put("guide", Map("lang" -> "en"))
      _ <- f.put("odd", Map(odd -> odd))
      _ <- Seq("colour" -> "en", "lang" -> "fr", "lang" -> "EN", "Lang" -> "en", "lang" -> "e", "lang" -> "%", "lang" -> "")
        .traverse_ { case (field, value) => f.finds(admin, Map(field -> Seq(value)))() }
      _ <- f.finds(admin, Map(odd -> Seq(odd)))("odd")
    } yield succeed
  }

  it should "answer without the model when nothing matches" in withFixture { f =>
    for {
      _ <- f.put("guide", Map("lang" -> "en"))
      answer <- f.service.answer(TestPrincipals.Admin, question, "*", None, filter = QueryService.metadataFilter(Map("lang" -> Seq("fr"))))
    } yield {
      answer.answer shouldBe RAGQueryOptions.DefaultNoContextAnswer
      f.llm.requests shouldBe empty
    }
  }

  it should "never find a document the caller may not read" in withFixture { f =>
    val (alice, bob) = (TestPrincipals.user("alice"), TestPrincipals.user("bob"))
    val teamToken = TestPrincipals.token(Set("query"), Some(Set("team")))
    val english = Map("lang" -> Seq("en"))
    for {
      _ <- createPublic(f.service, "team", "other")
      _ <- f.put("private", Map("lang" -> "en"), Some("team"), Seq("user:alice"))
      _ <- f.put("shared", Map("lang" -> "en"), Some("team"))
      _ <- f.put("elsewhere", Map("lang" -> "en"), Some("other"))
      _ <- f.put("geteilt", Map("lang" -> "de"), Some("team"))
      _ <- f.finds(alice, english)("private", "shared", "elsewhere")
      _ <- f.finds(bob, english)("shared", "elsewhere")
      // Naming the document, or its collection, does not open it
      _ <- f.finds(bob, Map("docId" -> Seq("private")))()
      _ <- f.finds(bob, Map("collection" -> Seq("team")))("shared", "geteilt")
      // The filter does not reach beyond the collections of the request, to which a token is restricted
      _ <- f.finds(teamToken, english, "team")("private", "shared")
      _ <- f.finds(teamToken, Map("collection" -> Seq("other")), "team")()
    } yield succeed
  }

  it should "find a match that many other documents are closer to the question than" in withFixture { f =>
    val german = QueryService.metadataFilter(Map("lang" -> Seq("de")))
    for {
      _ <- (1 to 60).toList.traverse_(i => f.put(s"near$i", Map("lang" -> "en")))
      _ <- f.service.upsertAs("far", "Solar energy, and much else about the weather, the sea and the hills.", Map("lang" -> "de"), None, None, None)
      vectors <- f.service.answer(TestPrincipals.Admin, question, "*", Some(3), Overrides(fusionStrategy = Some("vector_only")), german)
      hybrid <- f.service.searchAs(TestPrincipals.Admin, question, "*", Some(3), german)
    } yield {
      vectors.contexts.flatMap(_.documentId) shouldBe Seq("far")
      hybrid.results.flatMap(_.documentId) shouldBe Seq("far")
    }
  }

  it should "still apply when the question cannot be embedded" in withFixture { f =>
    for {
      _ <- f.put("guide", Map("lang" -> "en"))
      _ <- f.put("anleitung", Map("lang" -> "de"))
      _ <- IO { f.embeddings.failing = true }
      found <- f.service.searchAs(TestPrincipals.Admin, question, "*", None, QueryService.metadataFilter(Map("lang" -> Seq("de"))))
    } yield {
      found.keywordOnly shouldBe true
      found.results.flatMap(_.documentId) shouldBe Seq("anleitung")
    }
  }

  it should "use the metadata stored last, which unchanged content does not replace" in withFixture { f =>
    val admin = TestPrincipals.Admin
    def upsert(content: String, lang: String) = f.service.upsertAs("guide", content, Map("lang" -> lang), None, None, None)
    for {
      _ <- upsert("Photovoltaic solar panels (guide).", "en")
      // The known limit of #169, documented for `filter`
      _ <- upsert("Photovoltaic solar panels (guide).", "de")
      _ <- f.finds(admin, Map("lang" -> Seq("en")))("guide")
      _ <- f.finds(admin, Map("lang" -> Seq("de")))()
      _ <- upsert("Photovoltaic solar panels, revised (guide).", "de")
      _ <- f.finds(admin, Map("lang" -> Seq("en")))()
      _ <- f.finds(admin, Map("lang" -> Seq("de")))("guide")
    } yield succeed
  }
}
