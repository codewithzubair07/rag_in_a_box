package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.implicits._
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.model.DocumentUpsertResponse
import org.llm4s.ragbox.registry.DocumentEntry
import org.llm4s.ragbox.routes.DocumentRoutes
import org.llm4s.ragbox.service.{DocumentIngestion, RAGService}
import org.llm4s.ragbox.testkit.{LogCapture, PgVectorFixture, TestAuth}
import org.llm4s.ragbox.testkit.TestAuth.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Using

/**
 * Upgrading a database an earlier version wrote while it ran without permissions: every document
 * is found again, by nobody its collection does not admit, or the server refuses to start.
 */
class NoPermissionsUpgradeSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val text = "Photovoltaic solar panels convert sunlight into electricity for rooftops."

  /** Make the database what an earlier version left: it recorded nothing in `document_index`. */
  private def sql(db: DatabaseConfig)(statements: String*): Unit =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(stmt =>
      (statements :+ "DELETE FROM document_index").foreach(stmt.execute)))).unsafeRunSync()

  private def strings(db: DatabaseConfig)(query: String): List[String] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      val rs = stmt.executeQuery(query)
      Iterator.continually(rs).takeWhile(_.next()).map(r => String.valueOf(r.getString(1))).toList
    })).unsafeRunSync()

  /** Documents (id, the collection their metadata names) as a server without permissions left them. */
  private def writtenWithoutPermissions(db: DatabaseConfig, documents: (String, Option[String])*): Unit = {
    ragService(db).use(s => documents.toList.traverse_ { case (id, _) =>
      s.upsertWithPermissions(RAGService.DefaultCollection, id, text, Map("filename" -> s"$id.txt"))
    }).unsafeRunSync()
    documents.foreach { case (id, collection) =>
      val named = collection.fold("NULL")(c => s"'$c'")
      val metadata = collection.fold("metadata")(c => s"""metadata || '{"collection": "$c"}'""")
      sql(db)(
        s"""UPDATE vectors SET id = '$id-chunk-' || (metadata->>'chunkIndex'), collection_id = NULL, readable_by = '{}', metadata = $metadata
           |WHERE metadata->>'docId' = '$id'""".stripMargin,
        s"UPDATE document_registry SET collection = $named, metadata = $metadata WHERE document_id = '$id'",
        s"""UPDATE chunk_registry SET chunk_id = '$id-chunk-' || chunk_index, collection = $named, metadata = $metadata
           |WHERE document_id = '$id'""".stripMargin
      )
    }
  }

  private def found(service: RAGService, auth: UserAuthorization): IO[Set[String]] =
    service.searchWithPermissions("solar panels sunlight electricity", auth, "*", Some(50)).map(_.results.flatMap(_.documentId).toSet)

  private def entries(service: RAGService): IO[Map[String, DocumentEntry]] =
    service.getDocumentRegistry.listEntries().map(_.map(e => e.documentId -> e).toMap)

  "Documents indexed without permissions" should "go to the collection they name, and be found by those it admits" in withContainers { pg =>
    val db = freshDatabase(pg)
    // `hr` exists, from a time the server ran with permissions
    val alice = ragService(db).use { service =>
      IO {
        val alice = service.principals.getOrCreate(ExternalPrincipal.User("alice")).fold(e => fail(e.message), identity)
        service.collections.create(CollectionConfig.restrictedLeaf(CollectionPath.unsafe("hr"), Set(alice))).fold(e => fail(e.message), _ => ())
        UserAuthorization.forUser(alice)
      }
    }.unsafeRunSync()
    writtenWithoutPermissions(
      db, "none" -> None, "named-default" -> Some("default"), "for-hr" -> Some("hr"), "new" -> Some("finance/2024"), "new-2" -> Some("finance/2025")
    )

    ragService(db).use { service =>
      def upsertAgain(id: String, collection: Option[String]): IO[DocumentUpsertResponse] =
        service.upsertWithPermissions(collection.getOrElse(RAGService.DefaultCollection), id, text)
      for {
        anyone <- found(service, UserAuthorization.Anonymous)
        byAlice <- found(service, alice)
        byAdmin <- found(service, UserAuthorization.Admin)
        registered <- entries(service)
        again <- List("none" -> None, "for-hr" -> Some("hr"), "new" -> Some("finance/2024")).traverse(upsertAgain.tupled)
        _ <- IO(List("finance", "finance/2024").foreach(path =>
          service.collections.updateVisibility(CollectionPath.unsafe(path), Visibility.Public).fold(e => fail(e.message), identity)))
        afterOpening <- found(service, UserAuthorization.Anonymous)
      } yield {
        val open = Set("none", "named-default")
        anyone shouldBe open
        byAlice shouldBe open + "for-hr"
        byAdmin shouldBe open ++ Set("for-hr", "new", "new-2")
        registered.view.mapValues(e => (e.collection, e.readableBy)).toMap shouldBe Map(
          "none" -> (None, Set.empty), "named-default" -> (None, Set.empty), "for-hr" -> (Some("hr"), Set.empty),
          "new" -> (Some("finance/2024"), Set.empty), "new-2" -> (Some("finance/2025"), Set.empty)
        )
        again.map(_.action).toSet shouldBe Set("unchanged")
        afterOpening shouldBe open + "new"
      }
    }.unsafeRunSync()
  }

  it should "stop the server, unchanged, if a collection they name cannot be created" in withContainers { pg =>
    val db = freshDatabase(pg)
    writtenWithoutPermissions(db, "none" -> None, "spaced" -> Some("HR files"), "parent" -> Some("a"), "child" -> Some("a/b"), "fine" -> Some("c"))
    // It never had the permission tables
    val tables = strings(db)("SELECT tablename FROM pg_tables WHERE tablename LIKE 'llm4s%'")
    tables should contain("llm4s_collections")
    sql(db)("ALTER TABLE vectors DROP COLUMN collection_id, DROP COLUMN readable_by", s"DROP TABLE ${tables.mkString(", ")} CASCADE")
    def start = ragService(db).use(found(_, UserAuthorization.Admin)).attempt.unsafeRunSync()

    val refused = start.left.toOption.get.getMessage
    refused should include("'HR files', 'a'.")
    strings(db)("SELECT DISTINCT collection_id FROM vectors") shouldBe List("null")
    strings(db)("SELECT path FROM llm4s_collections") shouldBe empty
    strings(db)("SELECT content_hash FROM document_registry WHERE content_hash = 'incomplete'") shouldBe empty

    // What the message tells the administrator to do
    val fix = refused.drop(refused.indexOf("UPDATE vectors"))
    sql(db)(fix, fix.replace("HR files", "a"))
    start shouldBe Right(Set("none", "spaced", "parent", "child", "fine"))
    strings(db)("SELECT document_id FROM document_registry WHERE collection IS NULL ORDER BY 1") shouldBe List("none", "parent", "spaced")
  }

  it should "be updated and deleted without leaving a copy, also if an older one was left or they were never registered" in withContainers { pg =>
    val db = freshDatabase(pg)
    val newer = "Offshore wind turbines harvest steady ocean breezes."
    ragService(db).use(s => createPublic(s, "docs") *> s.upsertWithPermissions("docs", "replaced", text)).unsafeRunSync()
    // Without permissions, a new version did not replace the vectors in a collection
    sql(db)(
      s"""INSERT INTO vectors (id, embedding, embedding_dim, content, metadata)
         |SELECT 'replaced-chunk-0', embedding, embedding_dim, '$newer', metadata FROM vectors""".stripMargin,
      s"UPDATE document_registry SET content_hash = '${DocumentIngestion.contentHash(newer)}'"
    )
    writtenWithoutPermissions(db, "unregistered" -> None)
    sql(db)("DELETE FROM document_registry WHERE document_id = 'unregistered'")

    def contents(id: String) = strings(db)(s"SELECT content FROM vectors WHERE metadata->>'docId' = '$id'")
    ragService(db).use { service =>
      for {
        before <- found(service, UserAuthorization.Anonymous)
        replaced <- service.upsertWithPermissions("docs", "replaced", newer)
        unregistered <- service.upsertWithPermissions(RAGService.DefaultCollection, "unregistered", text)
        _ <- IO((contents("replaced"), contents("unregistered")) shouldBe (List(newer), List(text)))
        _ <- List("replaced", "unregistered").traverse_(service.deleteDocument(_))
      } yield {
        before shouldBe Set("replaced", "unregistered")
        (replaced.action, unregistered.action) shouldBe ("updated", "updated")
        strings(db)("SELECT id FROM vectors") shouldBe empty
      }
    }.unsafeRunSync()
  }

  "Vectors that the registry does not describe" should "be registered at the next start, unless their document was deleted or is registered elsewhere" in withContainers { pg =>
    val db = freshDatabase(pg)
    val alice = ragService(db).use { service =>
      for {
        _ <- createPublic(service, "docs", "named")
        alice <- IO(service.principals.getOrCreate(ExternalPrincipal.User("alice")).fold(e => fail(e.message), identity))
        _ <- List("deleted", "misplaced", "halted", "fine").traverse_(service.upsertWithPermissions("docs", _, text))
        _ <- service.upsertWithPermissions("docs", "for-alice", text, Map("title" -> "Solar"), Set(alice))
      } yield alice
    }.unsafeRunSync()
    writtenWithoutPermissions(db, "synced" -> None)
    sql(db)(
      // A source's run without a registry entry, one of them with readers
      "DELETE FROM document_registry WHERE document_id IN ('synced', 'for-alice')",
      "UPDATE vectors SET id = 'for-alice-chunk-0' WHERE metadata->>'docId' = 'for-alice'",
      // Deleted without permissions, which left the vectors in the collection
      "DELETE FROM document_registry WHERE document_id = 'deleted'",
      // Nothing says which collection is right, whatever the hash
      "UPDATE document_registry SET collection = 'named' WHERE document_id IN ('misplaced', 'halted')",
      "UPDATE document_registry SET content_hash = 'incomplete' WHERE document_id = 'halted'"
    )
    val misplacedRows = "SELECT r::text FROM document_registry r WHERE document_id IN ('misplaced', 'halted') UNION ALL " +
      "SELECT v::text FROM vectors v WHERE metadata->>'docId' IN ('misplaced', 'halted') ORDER BY 1"
    val untouched = strings(db)(misplacedRows)

    LogCapture.of(classOf[DocumentIngestion]).flatMap(log => ragService(db).map(log -> _)).use { case (log, service) =>
      for {
        messages <- log.messages
        _ <- IO(strings(db)(misplacedRows) shouldBe untouched)
        anyone <- found(service, UserAuthorization.Anonymous)
        byAlice <- found(service, UserAuthorization.forUser(alice))
        byAdmin <- found(service, UserAuthorization.Admin)
        registered <- entries(service)
        _ <- service.deleteDocument("misplaced")
        misplaced <- service.upsertWithPermissions("named", "misplaced", text)
        _ <- List("synced", "deleted").traverse_(service.deleteDocument(_))
      } yield {
        messages.filter(_.contains("halted, misplaced")).map(_.takeWhile(_ != '.')) shouldBe
          List("2 documents are registered in another collection than their vectors are in")
        messages.exists(m => m.contains("not registered") && m.endsWith("again: deleted")) shouldBe true
        anyone shouldBe Set("synced", "fine")
        byAlice shouldBe anyone + "for-alice"
        byAdmin shouldBe byAlice
        (registered - "halted" - "misplaced").view.mapValues(e => (e.collection, e.readableBy, e.chunkCount, e.contentHash == "incomplete")).toMap shouldBe Map(
          "synced" -> (None, Set.empty, 1, true), "for-alice" -> (Some("docs"), Set(alice.value), 1, true),
          "fine" -> (Some("docs"), Set.empty, 1, false)
        )
        registered("for-alice").metadata.get("title") shouldBe Some("Solar")
        misplaced.action shouldBe "created"
      }
    }.unsafeRunSync()

    ragService(db).use(service => (found(service, UserAuthorization.Admin), entries(service)).tupled).map { case (found, registered) =>
      found shouldBe Set("misplaced", "fine", "for-alice")
      registered.keySet shouldBe found + "halted"
      registered("misplaced").collection shouldBe Some("named")
    }.unsafeRunSync()
  }

  /** As an upgrade before #198 left what was written without permissions: in the public collection, whatever it names. */
  private def movedToDefault(db: DatabaseConfig): Unit =
    sql(db)("UPDATE vectors SET collection_id = (SELECT id FROM llm4s_collections WHERE path = 'default') WHERE collection_id IS NULL")

  "Documents an earlier upgrade made public" should "go to the collection they name, for searches and for the document endpoints" in withContainers { pg =>
    val db = freshDatabase(pg)
    ragService(db).use { service =>
      IO {
        val alice = service.principals.getOrCreate(ExternalPrincipal.User("alice")).fold(e => fail(e.message), identity)
        service.collections.create(CollectionConfig.restrictedLeaf(CollectionPath.unsafe("hr"), Set(alice))).fold(e => fail(e.message), _ => ())
      } *> createPublic(service, "docs")
    }.unsafeRunSync()
    writtenWithoutPermissions(
      db, "none" -> None, "for-hr" -> Some("hr"), "for-alice" -> Some("hr"), "incomplete" -> Some("hr"), "unregistered" -> Some("hr"),
      "in-metadata-only" -> Some("hr"), "entry-differs" -> Some("docs"), "new" -> Some("finance")
    )
    movedToDefault(db)
    sql(db)(
      "DELETE FROM document_registry WHERE document_id = 'unregistered'",
      "UPDATE document_registry SET content_hash = 'incomplete' WHERE document_id = 'incomplete'",
      "UPDATE document_registry SET collection = 'hr' WHERE document_id = 'entry-differs'",
      "UPDATE document_registry SET collection = NULL WHERE document_id = 'in-metadata-only'",
      "UPDATE vectors SET readable_by = '{0}' WHERE metadata->>'docId' = 'for-alice'"
    )
    val all = strings(db)("SELECT DISTINCT metadata->>'docId' FROM vectors").toSet
    val hr = Set("for-hr", "incomplete", "unregistered", "in-metadata-only", "entry-differs")

    // The second start changes nothing
    (1 to 2).foreach(_ => ragService(db).use { service =>
      def seen(principal: org.llm4s.ragbox.auth.Principal): IO[(Set[String], Set[String])] = for {
        auth <- service.authorizationFor(principal)
        bySearch <- found(service, auth)
        byId <- all.toList.filterA(id => DocumentRoutes.routes(service).asPrincipal(principal).orNotFound
          .run(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/v1/documents/$id"))).map(_.status == Status.Ok))
      } yield (bySearch, byId.toSet)
      for {
        bob <- seen(TestAuth.user("bob"))
        alice <- seen(TestAuth.user("alice"))
        admin <- seen(TestAuth.Admin)
        registered <- entries(service)
      } yield {
        bob shouldBe (Set("none"), Set("none"))
        alice shouldBe (hr + "none", hr + "none")
        admin shouldBe (all, all)
        registered.view.mapValues(_.collection).toMap shouldBe
          (hr + "for-alice").map(_ -> Some("hr")).toMap ++ Map("none" -> None, "new" -> Some("finance"))
        registered("for-alice").readableBy shouldBe Set(0)
      }
    }.unsafeRunSync())
  }

  it should "stop the server, unchanged, if that collection cannot be created" in withContainers { pg =>
    val db = freshDatabase(pg)
    writtenWithoutPermissions(db, "none" -> None, "spaced" -> Some("HR files"), "fine" -> Some("c"))
    movedToDefault(db)
    val rows = "SELECT r::text FROM document_registry r UNION ALL SELECT v::text FROM vectors v UNION ALL SELECT path FROM llm4s_collections ORDER BY 1"
    val before = strings(db)(rows)
    def start = ragService(db).use(found(_, UserAuthorization.Anonymous)).attempt.unsafeRunSync()

    val refused = start.left.toOption.get.getMessage
    refused should include("'HR files'.")
    strings(db)(rows) shouldBe before

    // What the message tells the administrator to do
    sql(db)(refused.drop(refused.indexOf("UPDATE vectors")))
    start shouldBe Right(Set("none", "spaced"))
    strings(db)("SELECT document_id FROM document_registry WHERE collection IS NULL ORDER BY 1") shouldBe List("none", "spaced")
  }
}
