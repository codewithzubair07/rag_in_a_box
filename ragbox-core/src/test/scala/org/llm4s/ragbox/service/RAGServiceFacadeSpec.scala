package org.llm4s.ragbox.service

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.service.DocumentCheck
import org.llm4s.ragbox.service.Llm4sPipeline.ChatTurn
import org.llm4s.ragbox.testkit.{InMemoryChunkStore, InMemoryDocumentRegistry, StubSearchIndex, TestPrincipals, TestFixtures}
import org.llm4s.vectorstore.MetadataFilter
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable

/**
 * [[RAGService]]'s own decisions, with the services it delegates to stubbed out: the
 * authorization a caller gets, and how access lists are resolved. The paths themselves run against real stores in the integration
 * specs (`PermissionLifecycleSpec`, `Llm4sPipelineIntegrationSpec`).
 */
class RAGServiceFacadeSpec extends AnyFlatSpec with Matchers {

  private val answered = QueryResponse("answer", Nil)
  private val found = SearchResponse(Nil, 0)
  private val uploaded = DocumentUploadResponse("doc", 1, "ok")
  private val upserted = DocumentUpsertResponse("doc", 1, "created", "ok")

  /** Records which delegate each facade call reached, and with what. */
  private class Recording(index: StubSearchIndex = new StubSearchIndex) extends RAGService(
    TestFixtures.testAppConfig, new InMemoryDocumentRegistry, new InMemoryChunkStore, (_, _) => index
  ) {
    val calls = mutable.ListBuffer.empty[(String, Any)]

    override def queryWithPermissionsAndAnswer(question: String, auth: UserAuthorization, pattern: String, topK: Option[Int], overrides: RAGService.SettingsOverride, filter: Option[MetadataFilter]): IO[QueryResponse] =
      IO { calls += "queryWithPermissionsAndAnswer" -> (question, auth, pattern, topK, overrides, filter) }.as(answered)
    override def searchWithPermissions(query: String, auth: UserAuthorization, pattern: String, topK: Option[Int], filter: Option[MetadataFilter]): IO[SearchResponse] =
      IO { calls += "searchWithPermissions" -> (query, auth, pattern, topK, filter) }.as(found)
    override def chatAnswer(question: String, history: Seq[ChatTurn], auth: UserAuthorization, pattern: String, topK: Option[Int]): IO[QueryResponse] =
      IO { calls += "chatAnswer" -> (question, history, auth, pattern, topK) }.as(answered)
    override def ingestWithPermissions(path: String, documentId: String, content: String, metadata: Map[String, String], readableBy: Set[PrincipalId], indexLater: Boolean): IO[DocumentUploadResponse] =
      IO { calls += "ingestWithPermissions" -> (path, documentId, readableBy) }.as(uploaded)
    override def upsertWithPermissions(
      path: String, documentId: String, content: String, metadata: Map[String, String], readableBy: Set[PrincipalId],
      hash: Option[String], sourceId: Option[String], check: DocumentCheck, indexLater: Boolean
    ): IO[DocumentUpsertResponse] =
      IO { calls += "upsertWithPermissions" -> (path, documentId, readableBy, hash) }.as(upserted)
  }

  private val overrides = RAGService.SettingsOverride(fusionStrategy = Some("keyword_only"))
  private val english = Some(MetadataFilter.In("lang", Set("en")))
  private val history = Seq(ChatTurn("user", "q0"), ChatTurn("assistant", "a0"))
  private val alice = TestPrincipals.user("alice", groups = Set("eng", "admins-not"))

  "RAGService" should "filter a user's answers, searches and chats by their user and groups" in {
    val index = new StubSearchIndex
    val rag = new Recording(index)
    val auth = (for {
      auth <- rag.authorizationFor(alice)
      _ <- rag.answer(alice, "q", "docs/*", Some(3), overrides, english)
      _ <- rag.searchAs(alice, "s", "docs", None, english)
      _ <- rag.chatAs(alice, "c", history, "eng/**")
    } yield auth).unsafeRunSync()

    val user = index.principals.lookup(ExternalPrincipal.User("alice")).toOption.flatten.get
    val groups = Set("eng", "admins-not").map(g => index.principals.lookup(ExternalPrincipal.Group(g)).toOption.flatten.get)
    auth shouldBe UserAuthorization.forUser(user, groups)
    auth.isAdmin shouldBe false

    rag.calls.toList shouldBe List(
      "queryWithPermissionsAndAnswer" -> ("q", auth, "docs/*", Some(3), overrides, english),
      "searchWithPermissions" -> ("s", auth, "docs", None, english),
      "chatAnswer" -> ("c", history, auth, "eng/**", None)
    )
  }

  it should "give administrators and access tokens unfiltered (admin) authorization" in {
    val rag = new Recording
    (for {
      admin <- rag.authorizationFor(TestPrincipals.Admin)
      token <- rag.authorizationFor(TestPrincipals.token(Set("query"), Some(Set("docs"))))
    } yield (admin, token) shouldBe (UserAuthorization.Admin, UserAuthorization.Admin)).unsafeRunSync()
  }

  it should "give a principal without an external id anonymous authorization" in {
    val rag = new Recording
    val anonymous = alice.copy(externalId = None)
    rag.authorizationFor(anonymous).unsafeRunSync() shouldBe UserAuthorization.Anonymous
  }

  it should "ingest into the named collection, or the default one, readable by the resolved principals" in {
    val index = new StubSearchIndex
    val rag = new Recording(index)
    (rag.createDocument("d1", "text", Map.empty, Some("docs/eng"), Some(Seq("user:bob", "group:eng"))) *>
      rag.createDocument("d2", "text", Map.empty, None, None) *>
      rag.upsertAs("d3", "text", Map.empty, None, Some(Seq("group:eng")), Some("h"))).unsafeRunSync()

    def id(e: ExternalPrincipal) = index.principals.lookup(e).toOption.flatten.get
    val bob = id(ExternalPrincipal.User("bob"))
    val eng = id(ExternalPrincipal.Group("eng"))
    rag.calls.toList shouldBe List(
      "ingestWithPermissions" -> ("docs/eng", "d1", Set(bob, eng)),
      "ingestWithPermissions" -> (RAGService.DefaultCollection, "d2", Set.empty),
      "upsertWithPermissions" -> (RAGService.DefaultCollection, "d3", Set(eng), Some("h"))
    )
  }

  it should "reject a malformed access list entry without ingesting" in {
    val rag = new Recording
    val result = rag.createDocument("d1", "text", Map.empty, None, Some(Seq("user:bob", "nobody"))).attempt.unsafeRunSync()
    result.left.toOption.get shouldBe a[InvalidRequestError]
    result.left.toOption.get.getMessage should include("Invalid principal 'nobody'")
    rag.calls shouldBe empty
  }

  // ------------------------------------------------------------ settings

  "pipelineSettingsFor" should "reject strategies llm4s does not have, and apply valid overrides" in {
    val rag = new Recording
    rag.pipelineSettingsFor(RAGService.SettingsOverride(fusionStrategy = Some("magic"))).isLeft shouldBe true
    rag.pipelineSettingsFor(RAGService.SettingsOverride(reranking = Some("sideways"))).isLeft shouldBe true
    rag.pipelineSettingsFor(RAGService.SettingsOverride.Empty) shouldBe Right(rag.currentPipelineSettings)
    rag.pipelineSettingsFor(RAGService.SettingsOverride(systemPrompt = Some("Be brief."))).map(_ == rag.currentPipelineSettings) shouldBe Right(false)
  }

  "chunkingConfig" should "bring sizes within llm4s's bounds" in {
    val effective = (target: Int, max: Int, overlap: Int) =>
      EffectiveCollectionConfig("simple", target, max, overlap, "runtime")
    val c = RAGService.chunkingConfig(effective(0, 0, 5))
    (c.targetSize, c.maxSize, c.overlap) shouldBe (1, 1, 0)
    val d = RAGService.chunkingConfig(effective(500, 300, 900))
    (d.targetSize, d.maxSize, d.overlap) shouldBe (500, 500, 499)
  }

  "sourceName" should "prefer the file name, then the path, then the source, then the id" in {
    RAGService.sourceName("id", Map("filename" -> "a.md", "path" -> "p", "source" -> "s")) shouldBe Some("a.md")
    RAGService.sourceName("id", Map("path" -> "p", "source" -> "s")) shouldBe Some("p")
    RAGService.sourceName("id", Map("source" -> "s")) shouldBe Some("s")
    RAGService.sourceName("id", Map.empty) shouldBe Some("id")
  }
}
