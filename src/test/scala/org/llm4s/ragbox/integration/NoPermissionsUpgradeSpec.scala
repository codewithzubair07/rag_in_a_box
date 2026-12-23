package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.model.DocumentUpsertResponse
import org.llm4s.ragbox.registry.DocumentEntry
import org.llm4s.ragbox.service.{DocumentIngestion, RAGService}
import org.llm4s.ragbox.testkit.PgVectorFixture
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Using

/**
 * Upgrading a database an earlier version wrote while it ran without permissions: every document
 * is found again, by nobody its collection does not admit, or the server refuses to start.
 */
class NoPermissionsUpgradeSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val text = "Photovoltaic solar panels convert sunlight into electricity for rooftops."

  private def sql(db: DatabaseConfig)(statements: String*): Unit =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(stmt => statements.foreach(stmt.execute)))).unsafeRunSync()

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

  "Vectors that the registry does not describe" should "be registered at the next start, unless their document was deleted" in withContainers { pg =>
    val db = freshDatabase(pg)
    val alice = ragService(db).use { service =>
      for {
        _ <- createPublic(service, "docs", "named")
        alice <- IO(service.principals.getOrCreate(ExternalPrincipal.User("alice")).fold(e => fail(e.message), identity))
        _ <- List("deleted", "misplaced", "fine").traverse_(service.upsertWithPermissions("docs", _, text))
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
      // Moved to a collection by an upgrade, though its entry names another
      "UPDATE document_registry SET collection = 'named' WHERE document_id = 'misplaced'"
    )

    ragService(db).use { service =>
      for {
        anyone <- found(service, UserAuthorization.Anonymous)
        byAlice <- found(service, UserAuthorization.forUser(alice))
        byAdmin <- found(service, UserAuthorization.Admin)
        registered <- entries(service)
        misplaced <- service.upsertWithPermissions("named", "misplaced", text)
        _ <- List("synced", "deleted").traverse_(service.deleteDocument(_))
      } yield {
        anyone shouldBe Set("synced", "misplaced", "fine")
        byAlice shouldBe anyone + "for-alice"
        byAdmin shouldBe byAlice
        registered.view.mapValues(e => (e.collection, e.readableBy, e.chunkCount, e.contentHash == "incomplete")).toMap shouldBe Map(
          "synced" -> (None, Set.empty, 1, true), "for-alice" -> (Some("docs"), Set(alice.value), 1, true),
          "misplaced" -> (Some("docs"), Set.empty, 1, true), "fine" -> (Some("docs"), Set.empty, 1, false)
        )
        registered("for-alice").metadata.get("title") shouldBe Some("Solar")
        misplaced.action shouldBe "updated"
      }
    }.unsafeRunSync()

    ragService(db).use(service => (found(service, UserAuthorization.Admin), entries(service)).tupled).map { case (found, registered) =>
      found shouldBe Set("misplaced", "fine", "for-alice")
      registered.keySet shouldBe found
      registered("misplaced").collection shouldBe Some("named")
    }.unsafeRunSync()
  }
}
