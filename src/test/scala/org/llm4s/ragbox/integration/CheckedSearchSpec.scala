package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.ragbox.auth.Principal
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.metrics.AppMetrics
import org.llm4s.ragbox.service.{AnswerEvent, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, FakeLLM, PgVectorFixture, TestPrincipals}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Using

/**
 * What searches find is checked against the registered documents (#182): the registry changes here, and the
 * vectors do not, as when they lag behind.
 */
class CheckedSearchSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val question = "photovoltaic solar panels"
  private val Overrides = RAGService.SettingsOverride

  private val alice = TestPrincipals.user("alice")
  private val bob = TestPrincipals.user("bob")
  private val anyToken = TestPrincipals.token(Set("query"))
  private val teamToken = TestPrincipals.token(Set("query"), Some(Set("team")))
  private val everyone = Seq(alice, bob, TestPrincipals.Admin, anyToken, teamToken)

  /** The documents that reached the caller, in every place an answer has them, and those that reached the model. */
  private type Reached = (Set[String], Set[String])

  private final case class Fixture(service: RAGService, llm: FakeLLM, embeddings: FakeEmbeddings, db: DatabaseConfig, metrics: AppMetrics) {

    def sql(statement: String): IO[Unit] =
      connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(statement))).void)

    private def streamed(events: fs2.Stream[IO, AnswerEvent]): IO[Seq[String]] = events.compile.toList.map(_.flatMap {
      case AnswerEvent.Contexts(contexts) => contexts.map(_.content)
      case AnswerEvent.Completed(response) => response.contexts.map(_.content)
      case AnswerEvent.Delta(_) => Nil
    })

    /** Every way to search, each with the chunks it gives the caller. */
    def paths(principal: Principal): Seq[(String, IO[Seq[String]])] = {
      val pattern = principal.collections.fold("*")(_.head)
      def answer(overrides: RAGService.SettingsOverride) =
        service.answer(principal, question, pattern, Some(10), overrides).map(_.contexts.map(_.content))
      Seq(
        "search" -> service.searchAs(principal, question, pattern, Some(10)).map(_.results.map(_.content)),
        "query" -> answer(Overrides.Empty),
        "query, vectors only" -> answer(Overrides(fusionStrategy = Some("vector_only"))),
        "query, keywords only" -> answer(Overrides(fusionStrategy = Some("keyword_only"))),
        "query, reranked by the model" -> answer(Overrides(reranking = Some("llm"))),
        "chat" -> service.chatAs(principal, question, Nil, pattern).map(_.contexts.map(_.content)),
        "query stream" -> streamed(service.answerStream(principal, question, pattern, Some(10))),
        "chat stream" -> streamed(service.chatStreamAs(principal, question, Nil, pattern))
      )
    }

    def reached(principal: Principal): IO[Seq[(String, Reached)]] = {
      def in(texts: Seq[String]) = Seq("target", "control", "public").filter(id => texts.exists(_.contains(s"($id)"))).toSet
      paths(principal).traverse { case (path, run) =>
        for {
          before <- IO(llm.requests.size)
          found <- run
          asked <- IO(llm.requests.drop(before).flatMap(_._1.messages.map(_.content)))
        } yield path -> (in(found), in(asked))
      }
    }

    /** Check who `target` reaches; the other documents reach everybody. */
    def targetReaches(state: String, admitted: Principal*): IO[Unit] = everyone.flatTraverse { principal =>
      val expected = Set("control") ++ Option.when(principal.collections.isEmpty)("public") ++ Option.when(admitted.contains(principal))("target")
      reached(principal).map(_.collect {
        // A search asks no model
        case (path, reached) if reached != (expected, if (path == "search") Set.empty else expected) => s"$path, ${principal.id}: $reached"
      })
    }.map(wrong => withClue(s"$state: ")(wrong shouldBe empty))
  }

  /** `target`, for alice and bob, and `control` in the collection `team`, and `public` in the default one. */
  private def withFixture(test: Fixture => IO[Any]): Unit = withContainers { pg =>
    val db = freshDatabase(pg)
    val (llm, embeddings, metrics) = (FakeLLM(), FakeEmbeddings(), new AppMetrics)
    liveService(db, embeddings, Some(llm), metrics = Some(metrics)).use { live =>
      def put(id: String, collection: Option[String], readers: String*) =
        live.service.upsertAs(id, s"Photovoltaic solar panels convert sunlight ($id).", Map.empty, collection, Some(readers), None)
      createPublic(live.service, "team", "other") *>
        put("target", Some("team"), "user:alice", "user:bob") *> put("control", Some("team")) *> put("public", None) *>
        test(Fixture(live.service, llm, embeddings, db, metrics))
    }.void.unsafeRunSync()
  }

  private def set(what: String) = s"UPDATE document_registry SET $what WHERE document_id = 'target'"
  private val aliceOnly = "readable_by = ARRAY(SELECT id FROM llm4s_principals WHERE external_id = 'user:alice')"

  "A document" should "reach only those its registry entry admits, and the model only for them, on every path" in withFixture { f =>
    for {
      _ <- f.targetReaches("as indexed", everyone*)
      counted <- f.metrics.scrape
      _ <- f.sql(set(aliceOnly))
      _ <- f.targetReaches("narrowed", alice, TestPrincipals.Admin, anyToken, teamToken)
      _ <- f.sql(set(s"$aliceOnly, content_hash = 'incomplete'"))
      _ <- f.targetReaches("update in progress", alice, TestPrincipals.Admin, anyToken, teamToken)
      _ <- f.sql(set("readable_by = '{0}'"))
      _ <- f.targetReaches("closed to all users", TestPrincipals.Admin, anyToken, teamToken)
      _ <- f.sql(set("readable_by = '{}', collection = 'other'"))
      _ <- f.targetReaches("moved")
      _ <- f.sql(set("collection = NULL"))
      _ <- f.targetReaches("moved to the default collection")
      _ <- f.sql(set("collection = '(moving)'"))
      _ <- f.targetReaches("move in progress")
      _ <- f.sql("DELETE FROM document_registry WHERE document_id = 'target'")
      _ <- f.targetReaches("deleted")
      after <- f.metrics.scrape
    } yield {
      counted should include("ragbox_search_chunks_dropped_total 0.0")
      after should not include "ragbox_search_chunks_dropped_total 0.0"
    }
  }

  "A search" should "fail if the check fails, also if only one half of it found something" in withFixture { f =>
    for {
      _ <- f.sql("ALTER TABLE document_registry RENAME TO gone")
      // No chunk holds all of these words, so the keyword search finds nothing to check
      noKeywords <- f.service.searchAs(TestPrincipals.Admin, "solar zeppelin", "*", None).attempt
      // The embedding fails, so the vector search finds nothing to check
      _ <- IO { f.embeddings.failing = true }
      noVectors <- f.service.searchAs(TestPrincipals.Admin, question, "*", None).attempt
      _ <- IO { f.embeddings.failing = false }
      results <- everyone.flatTraverse(f.paths(_).traverse { case (path, run) => run.attempt.map(path -> _) })
    } yield {
      (Seq("no keywords" -> noKeywords, "no vectors" -> noVectors) ++ results).foreach { case (path, result) =>
        withClue(s"$path: ")(result.left.map(_.getMessage) shouldBe Left("Could not check search results against the registered documents"))
      }
      f.llm.requests shouldBe empty
    }
  }
}
