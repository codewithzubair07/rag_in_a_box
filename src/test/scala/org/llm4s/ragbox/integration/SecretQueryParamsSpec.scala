package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import com.sun.net.httpserver.HttpServer
import org.llm4s.rag.permissions.{CollectionConfig, CollectionPath, PrincipalId, UserAuthorization}
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.ingestion._
import org.llm4s.ragbox.service.RAGService
import org.llm4s.ragbox.testkit.{FakeEmbeddings, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import scala.collection.mutable.ListBuffer
import scala.util.Using

/** `secret-query-params` (issue #149) against a real database: what is stored, and how old documents are replaced. */
class SecretQueryParamsSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private type ServiceFor = (DatabaseConfig, FakeEmbeddings) => Resource[IO, RAGService]

  private val oldSecret = "qz88zq"
  private val newSecret = "jx77xj"
  private val member = PrincipalId.user(7)

  /** A site that serves `page` for a path and query to those who send `token=<accepted>`; `accepted` can change. */
  private final class Site(page: String => String) extends AutoCloseable {
    @volatile var accepted: String = oldSecret
    private val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", exchange => {
      val uri = exchange.getRequestURI
      if (Option(uri.getQuery).exists(_.split("&").contains(s"token=$accepted"))) {
        val body = page(uri.getPath).getBytes("UTF-8")
        exchange.getResponseHeaders.add("Content-Type", "text/html")
        exchange.sendResponseHeaders(200, body.length.toLong)
        exchange.getResponseBody.write(body)
      } else exchange.sendResponseHeaders(403, -1)
      exchange.close()
    })
    server.start()
    val url: String = s"http://127.0.0.1:${server.getAddress.getPort}"
    def close(): Unit = server.stop(0)
  }

  private def ingestion(service: RAGService, lock: IngestionLock, sources: SourceConfig*): IngestionService =
    IngestionService(
      service,
      IngestionConfig(enabled = true, sources = sources, policy = IngestionPolicyConfig(url = UrlPolicyConfig(allowPrivateNetworks = true))),
      lock = lock
    )

  /** (added, updated, unchanged, deleted, failed) */
  private def run(service: RAGService, source: SourceConfig): (Int, Int, Int, Int, Int) = {
    val r = ingestion(service, IngestionLock.none, source).runAll().unsafeRunSync().head
    r.error shouldBe None
    (r.documentsAdded, r.documentsUpdated, r.documentsUnchanged, r.documentsDeleted, r.documentsFailed)
  }

  private def owned(service: RAGService, source: String): Set[String] = service.listSourceDocumentIds(source).unsafeRunSync().toSet

  /** The tables of `db` with a row that contains `text`. */
  private def tablesWith(db: DatabaseConfig, text: String): Set[String] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      val tables = ListBuffer[String]()
      Using.resource(stmt.executeQuery("SELECT tablename FROM pg_tables WHERE schemaname = 'public'"))(rs => while (rs.next()) tables += rs.getString(1))
      tables.toSet.filter { table =>
        Using.resource(stmt.executeQuery(s"""SELECT 1 FROM "$table" t WHERE t::text LIKE '%$text%' LIMIT 1"""))(_.next())
      }
    })).unsafeRunSync()

  /** In permission mode, the collection of the sources, which only `member` may query. */
  private def createCollection(service: RAGService): Unit =
    service.collections.foreach(
      _.create(CollectionConfig(CollectionPath.unsafe("guides"), queryableBy = Set(member))).fold(e => fail(e.message), _ => ())
    )

  private def found(service: RAGService, query: String, auth: UserAuthorization): Set[String] = {
    val response = if (service.collections.isEmpty) service.search(query, Some(10)) else service.searchWithPermissions(query, auth, "*", Some(10))
    response.unsafeRunSync().results.flatMap(_.documentId).toSet
  }

  private val memberAuth = UserAuthorization(Set(member))

  /** Only `member` may find the documents, and the registry agrees. */
  private def assertAccess(service: RAGService, ids: Set[String]): Unit = {
    found(service, "glaciers icebergs", memberAuth) shouldBe ids
    if (service.collections.nonEmpty) found(service, "glaciers icebergs", UserAuthorization.Anonymous) shouldBe empty
    service.getDocumentEntries(ids.toSeq).unsafeRunSync().map(_.collection).toSet shouldBe Set(Some("guides"))
  }

  private def replaceUrlDocuments(db: DatabaseConfig, serviceFor: ServiceFor): Unit =
    Using.resource(new Site(path => s"<p>About glaciers and icebergs $path</p>")) { site =>
      val embeddings = FakeEmbeddings()
      def urls(secret: String) = Seq(s"${site.url}/a?lang=en&token=$secret&v=%7e1", s"${site.url}/b?token=$secret")
      val metadata = Map("collection" -> "guides", "home" -> s"${site.url}/?token=$oldSecret&x=1")
      val before = UrlSourceConfig("pages", urls(oldSecret), metadata)
      val after = before.copy(secretQueryParams = Seq("TOKEN"))
      val newIds = Set(s"${site.url}/a?lang=en&v=%7e1", s"${site.url}/b")

      serviceFor(db, embeddings).use(service => IO {
        createCollection(service)
        // Without the setting nothing changes: ids as written, nothing embedded or removed by the next run
        run(service, before) shouldBe (2, 0, 0, 0, 0)
        val embedded = embeddings.embeddedCount
        run(service, before) shouldBe (0, 0, 2, 0, 0)
        embeddings.embeddedCount shouldBe embedded
        owned(service, "pages") shouldBe urls(oldSecret).toSet
        service.getDocumentEntries(urls(oldSecret).take(1)).unsafeRunSync().head.metadata("url") shouldBe urls(oldSecret).head
        tablesWith(db, oldSecret) should contain allOf ("document_registry", db.tableName)

        // A rotated secret adds documents
        site.accepted = newSecret
        run(service, before.copy(urls = urls(newSecret))) shouldBe (2, 0, 0, 0, 0)
      }).unsafeRunSync()

      serviceFor(db, embeddings).use(service => IO {
        // Documents of others stay, whatever their id
        val others = Seq("api" -> s"${site.url}/a?lang=en&token=other&v=%7e1", "other" -> s"${site.url}/b?token=other")
        others.foreach { case (source, id) => service.upsertSourceDocument(source, id, "volcanoes", Map("collection" -> "guides")).unsafeRunSync() }
        val old = (urls(oldSecret) ++ urls(newSecret)).toSet

        // Nothing is removed while a page cannot be fetched or stored
        run(service, after) shouldBe (0, 0, 0, 0, 2)
        embeddings.failing = true
        run(service, after.copy(urls = urls(newSecret))) shouldBe (0, 0, 0, 0, 2)
        embeddings.failing = false
        owned(service, "pages") shouldBe old
        assertAccess(service, old ++ found(service, "glaciers icebergs", memberAuth).filter(id => others.exists(_._2 == id)))

        // Each page replaces its own old documents: only /b is fetched here
        run(service, after.copy(urls = Seq(urls(oldSecret).head, urls(newSecret)(1)))) shouldBe (1, 0, 0, 2, 1)
        owned(service, "pages") shouldBe Set(urls(oldSecret).head, urls(newSecret).head, s"${site.url}/b")

        run(service, after.copy(urls = urls(newSecret))) shouldBe (1, 0, 1, 2, 0)
        owned(service, "pages") shouldBe newIds
        others.foreach { case (source, id) => owned(service, source) shouldBe Set(id) }
        others.foreach { case (_, id) => service.deleteDocument(id).unsafeRunSync() }
        assertAccess(service, newIds)
        tablesWith(db, oldSecret) shouldBe empty
        tablesWith(db, newSecret) shouldBe empty
        val entry = service.getDocumentEntries(Seq(s"${site.url}/a?lang=en&v=%7e1")).unsafeRunSync().head
        entry.metadata("source") shouldBe entry.documentId
        entry.metadata("home") shouldBe s"${site.url}/?x=1"
      }).unsafeRunSync()

      // After a restart, and with another secret, these are the same documents
      serviceFor(db, embeddings).use(service => IO {
        val embedded = embeddings.embeddedCount
        run(service, after.copy(urls = urls(newSecret))) shouldBe (0, 0, 2, 0, 0)
        site.accepted = "again99"
        run(service, after.copy(urls = urls("again99"))) shouldBe (0, 0, 2, 0, 0)
        embeddings.embeddedCount shouldBe embedded
        owned(service, "pages") shouldBe newIds

        // An old document left behind when a run stopped early goes, though its replacement is unchanged
        service.upsertSourceDocument("pages", urls(oldSecret).head, "glaciers", Map("collection" -> "guides")).unsafeRunSync()
        run(service, after.copy(urls = urls("again99"))) shouldBe (0, 0, 2, 1, 0)
        owned(service, "pages") shouldBe newIds
      }).unsafeRunSync()
    }

  "A url source with secret-query-params" should "replace its old documents (plain mode)" in withContainers { pg =>
    replaceUrlDocuments(freshDatabase(pg), (db, embeddings) => plainService(db, embeddings))
  }

  it should "replace its old documents (permission mode)" in withContainers { pg =>
    replaceUrlDocuments(freshDatabase(pg), (db, embeddings) => permissionService(db, embeddings))
  }

  it should "replace them once when two replicas run it together" in withContainers { pg =>
    val db = freshDatabase(pg)
    Using.resource(new Site(path => s"<p>About glaciers $path</p>")) { site =>
      val before = UrlSourceConfig("pages", (1 to 5).map(n => s"${site.url}/$n?token=$oldSecret"))
      (plainService(db), plainService(db)).tupled.use { case (one, two) =>
        IO(run(one, before)) *>
          Seq(one, two).parTraverse(ingestion(_, IngestionLock.forDatabase(db), before.copy(secretQueryParams = Seq("token"))).runAll().attempt).map { runs =>
            runs.collect { case Left(e) => e }.foreach(_ shouldBe a[IngestionAlreadyRunning])
            runs.collect { case Right(results) => results.map(_.documentsDeleted).sum }.sum shouldBe 5
            owned(two, "pages") shouldBe (1 to 5).map(n => s"${site.url}/$n").toSet
          }
      }.unsafeRunSync()
    }
  }

  private def refreshWebMetadata(db: DatabaseConfig, serviceFor: ServiceFor): Unit =
    Using.resource(new Site(path =>
      s"""<html><head><title>Try /x?token=$oldSecret</title></head><body>About glaciers and icebergs $path""" +
        s"""<a href="/linked?token=$oldSecret">more</a></body></html>"""
    )) { site =>
      val embeddings = FakeEmbeddings()
      val before = WebCrawlerSourceConfig(
        "site", Seq(s"${site.url}/start?token=$oldSecret&lang=en"), delayMs = 0, respectRobotsTxt = false, metadata = Map("collection" -> "guides")
      )
      val after = before.copy(secretQueryParams = Seq("token"))
      val ids = Set(s"${site.url}/start", s"${site.url}/linked")

      serviceFor(db, embeddings).use(service => IO {
        createCollection(service)
        run(service, before) shouldBe (2, 0, 0, 0, 0)
        run(service, before) shouldBe (0, 0, 2, 0, 0)
        tablesWith(db, oldSecret) should contain allOf ("document_registry", db.tableName)

        // The content is unchanged, but the metadata has the secret
        run(service, after) shouldBe (0, 2, 0, 0, 0)
        owned(service, "site") shouldBe ids
        assertAccess(service, ids)
        tablesWith(db, oldSecret) shouldBe empty
        service.getDocumentEntries(Seq(s"${site.url}/start")).unsafeRunSync().head.metadata("url") shouldBe s"${site.url}/start?lang=en"
      }).unsafeRunSync()

      serviceFor(db, embeddings).use(service => IO {
        val embedded = embeddings.embeddedCount
        run(service, after) shouldBe (0, 0, 2, 0, 0)
        embeddings.embeddedCount shouldBe embedded
      }).unsafeRunSync()
    }

  "A web source with secret-query-params" should "clean the metadata of unchanged pages once (plain mode)" in withContainers { pg =>
    refreshWebMetadata(freshDatabase(pg), (db, embeddings) => plainService(db, embeddings))
  }

  it should "clean the metadata of unchanged pages once (permission mode)" in withContainers { pg =>
    refreshWebMetadata(freshDatabase(pg), (db, embeddings) => permissionService(db, embeddings))
  }
}
