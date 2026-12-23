package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import com.sun.net.httpserver.HttpServer
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.headers.`Content-Type`
import org.http4s.multipart.{Multiparts, Part}
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.rag.permissions.{ExternalPrincipal, UserAuthorization}
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.config.{DatabaseConfig, DocumentsConfig}
import org.llm4s.ragbox.ingestion._
import org.llm4s.ragbox.registry.{CollectionScope, PgDocumentRegistry}
import org.llm4s.ragbox.service.{DocumentIngestion, RAGService}
import org.llm4s.ragbox.testkit.{FakeEmbeddings, PgVectorFixture}
import org.postgresql.ds.PGSimpleDataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import java.nio.file.{Files, Path}
import java.time.Instant
import scala.util.Using

/** The text and revision the registry keeps of each document (issue #182). */
class StoredTextSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val oldText = "Photovoltaic solar panels convert sunlight into electricity for rooftops."
  private val newText = "Offshore wind turbines harvest strong coastal breezes."

  /** What is stored of a document. `row` changes with every write of its row. */
  private final case class Stored(text: Option[String], current: Boolean, revision: Option[Long], updatedAt: Instant, row: String)

  private final case class Fixture(service: RAGService, embeddings: FakeEmbeddings, db: DatabaseConfig, http: HttpApp[IO]) {

    def execute(sql: String): Unit =
      connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql)))).void.unsafeRunSync()

    def all: Map[String, Stored] =
      connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
        val rs = stmt.executeQuery(
          "SELECT document_id, full_text, text_hash = content_hash, revision, updated_at, xmin::text || ctid::text FROM document_registry")
        Iterator.continually(rs).takeWhile(_.next()).map(r => r.getString(1) -> Stored(
          Option(r.getString(2)), r.getBoolean(3), Option(r.getObject(4)).map(_ => r.getLong(4)), r.getTimestamp(5).toInstant, r.getString(6)
        )).toMap
      })).unsafeRunSync()

    def stored: Stored = all("doc")

    def upsert(text: String, id: String = "doc"): String =
      service.upsertWithPermissions(RAGService.DefaultCollection, id, text).unsafeRunSync().action

    /** As documents of an earlier version are after the migration. */
    def forgetTexts(): Unit = execute("UPDATE document_registry SET full_text = NULL, text_hash = NULL, revision = NULL")

    def call(request: Request[IO]): (Status, Json) =
      http.run(request).flatMap(r => r.as[Json].map(r.status -> _)).unsafeRunSync()

    def post(text: String): (Status, Json) =
      call(Request[IO](Method.POST, Uri.unsafeFromString("/api/v1/documents")).withEntity(Json.obj("content" -> text.asJson)))
    def put(text: String): (Status, Json) =
      call(Request[IO](Method.PUT, Uri.unsafeFromString("/api/v1/documents/doc")).withEntity(Json.obj("content" -> text.asJson)))
    def upload(content: String, filename: String): (Status, Json) = {
      val part = Part.fileData[IO]("file", filename, fs2.Stream.emits(content.getBytes("UTF-8")), `Content-Type`(MediaType.application.`octet-stream`))
      call(Multiparts.forSync[IO].flatMap(_.multipart(Vector(part))).map(m =>
        Request[IO](Method.POST, Uri.unsafeFromString("/api/v1/documents/upload")).withEntity(m).withHeaders(m.headers)).unsafeRunSync())
    }
  }

  private def withFixture(maxTextMb: Int = DocumentsConfig.DefaultMaxTextMb)(test: Fixture => Any): Unit = withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    val base = testConfig(db)
    val config = base.copy(
      documents = DocumentsConfig(maxTextMb),
      security = base.security.copy(apiKey = None),
      rag = base.rag.copy(chunking = base.rag.chunking.copy(strategy = "sentence")) // the default
    )
    (for {
      ds <- pool(db)
      service <- ragService(db, embeddings, configure = _ => config)
      app <- RagboxApp.resource(config, ds, service)
    } yield (service, app)).use { case (service, app) =>
      WebSocketBuilder2[IO].flatMap(wsb => IO(test(Fixture(service, embeddings, db, app.httpApp(wsb)))))
    }.void.unsafeRunSync()
  }

  private def directory(files: (String, String)*): Path = {
    val dir = Files.createTempDirectory("ragbox-stored-text")
    files.foreach { case (name, text) => Files.writeString(dir.resolve(name), text) }
    dir
  }

  private def ingestion(service: RAGService, sources: SourceConfig*): IngestionService = IngestionService(service, IngestionConfig(
    enabled = true, sources = sources, policy = IngestionPolicyConfig(url = UrlPolicyConfig(allowPrivateNetworks = true))))

  private def directorySource(dir: Path): SourceConfig = DirectorySourceConfig(name = "files", path = dir.toString, patterns = Set("*.txt"))

  "Every write path" should "store exactly the extracted text" in withFixture() { f =>
    // More than one chunk, with white space and characters that chunking or the database could change
    val text = "\n  Zoë's 1st line \uD83C\uDF0A.\r\n\n" + (1 to 60).map(n => s"Sentence $n is about tides \\ and 100% 'waves'. ").mkString + "\t\n"
    def newest(write: => Any): Stored = {
      write
      val stored = f.all.values.maxBy(_.revision)
      stored.current shouldBe true
      stored
    }

    newest(f.post(text)._1 shouldBe Status.Created).text shouldBe Some(text)
    newest(f.put(text)._1 shouldBe Status.Created).text shouldBe Some(text)
    newest(f.upload(text, "notes.txt")._1 shouldBe Status.Created).text shouldBe Some(text)
    val html = "<html><body><h1>Tides</h1><p>High &amp; low.</p></body></html>"
    val extracted = f.service.extractText(html.getBytes("UTF-8"), "page.html").unsafeRunSync()._1
    extracted should (include("High & low.") and not include "<p>")
    newest(f.upload(html, "page.html")._1 shouldBe Status.Created).text shouldBe Some(extracted)

    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", exchange => {
      val body = text.getBytes("UTF-8")
      exchange.getResponseHeaders.add("Content-Type", "text/plain; charset=utf-8")
      exchange.sendResponseHeaders(200, body.length.toLong)
      exchange.getResponseBody.write(body)
      exchange.close()
    })
    server.start()
    try {
      val dir = directory("a.txt" -> text)
      f.execute("CREATE TABLE rows AS SELECT 1 AS id, full_text AS content FROM document_registry WHERE document_id = 'doc'")
      val url = s"http://127.0.0.1:${server.getAddress.getPort}/page"
      val service = ingestion(
        f.service, directorySource(dir), UrlSourceConfig(name = "pages", urls = Seq(url)),
        DatabaseSourceConfig(name = "rows", url = f.db.connectionString, user = f.db.user, password = f.db.password.reveal, query = "SELECT * FROM rows")
      )
      def added(result: IngestionResult) = result.documentsAdded shouldBe 1
      for (source <- Seq("files", "pages", "rows")) withClue(s"$source: ") {
        newest(added(service.runSource(source).unsafeRunSync().get)).text shouldBe Some(text)
      }
      // The same documents, now written by one-shot runs
      f.service.clearAll.unsafeRunSync()
      newest(added(service.ingestDirectory(dir.toString, Set("*.txt")).unsafeRunSync())).text shouldBe Some(text)
      newest(added(service.ingestUrls(Seq(url)).unsafeRunSync())).text shouldBe Some(text)
    } finally server.stop(0)
  }

  "A write" should "replace the text and raise the revision, unless nothing changed" in withFixture() { f =>
    f.upsert(oldText) shouldBe "created"
    val first = f.stored
    f.upsert(newText) shouldBe "updated"
    val second = f.stored
    second.text shouldBe Some(newText)
    second.revision.get should be > first.revision.get

    f.upsert(newText) shouldBe "unchanged"
    f.stored shouldBe second

    val alice = f.service.principals.getOrCreate(ExternalPrincipal.User("alice")).toOption.get
    f.service.upsertWithPermissions(RAGService.DefaultCollection, "doc", newText, readableBy = Set(alice)).unsafeRunSync().action shouldBe "updated"
    f.stored.revision.get should be > second.revision.get
  }

  it should "leave the text and revision of the indexed version when embedding fails" in withFixture() { f =>
    f.upsert(oldText)
    val before = f.stored
    f.embeddings.failing = true
    a[RuntimeException] should be thrownBy f.upsert(newText)
    a[RuntimeException] should be thrownBy f.upsert(newText, "new")
    f.embeddings.failing = false
    f.all shouldBe Map("doc" -> before)
  }

  it should "not pass off the old text as the indexed one when it stops part way" in withFixture() { f =>
    f.upsert(oldText)
    val before = f.stored
    // The vectors are written, then the chunk store fails
    f.execute("ALTER TABLE chunk_registry RENAME TO chunk_registry_gone")
    an[Exception] should be thrownBy f.upsert(newText)
    f.execute("ALTER TABLE chunk_registry_gone RENAME TO chunk_registry")
    f.stored.current shouldBe false
    f.stored.revision shouldBe before.revision

    f.upsert(newText) shouldBe "updated"
    (f.stored.text, f.stored.current) shouldBe (Some(newText), true)
  }

  "A document without a text" should "get it when it is written again unchanged, without being embedded" in withFixture() { f =>
    val service = ingestion(f.service, directorySource(directory("a.txt" -> oldText)))
    f.upsert(newText)
    service.runAll().unsafeRunSync().map(_.documentsAdded) shouldBe Seq(1)
    val before = f.all
    val fileId = (before.keySet - "doc").head
    val embedded = f.embeddings.embeddedCount
    f.forgetTexts()

    f.upsert(newText) shouldBe "unchanged"
    service.runAll().unsafeRunSync().map(_.documentsUnchanged) shouldBe Seq(1)
    val after = f.all
    after.view.mapValues(_.text).toMap shouldBe Map("doc" -> Some(newText), fileId -> Some(oldText))
    after.values.map(_.current).toSet shouldBe Set(true)
    after.values.flatMap(_.revision).min should be > before.values.flatMap(_.revision).max
    // Clients that sync by time do not see it as a change
    after.view.mapValues(_.updatedAt).toMap shouldBe before.view.mapValues(_.updatedAt).toMap

    // From then on nothing is written
    f.upsert(newText) shouldBe "unchanged"
    service.runAll().unsafeRunSync().map(_.documentsUnchanged) shouldBe Seq(1)
    f.all shouldBe after
    f.embeddings.embeddedCount shouldBe embedded
  }

  "A write by a server from before texts were stored" should "leave no text that passes for the indexed one" in withFixture() { f =>
    /** `PgDocumentRegistry.put` as it was. */
    def oldPut(id: String, hash: String): Unit = f.execute(
      s"""INSERT INTO document_registry (document_id, content_hash, chunk_count, metadata, collection, indexed_at, updated_at, readable_by, source_id)
         |VALUES ('$id', '$hash', 1, '{}', NULL, now(), now(), '{}', NULL)
         |ON CONFLICT (document_id) DO UPDATE SET content_hash = EXCLUDED.content_hash, chunk_count = EXCLUDED.chunk_count,
         |  metadata = EXCLUDED.metadata, collection = EXCLUDED.collection, updated_at = EXCLUDED.updated_at,
         |  readable_by = EXCLUDED.readable_by, source_id = EXCLUDED.source_id""".stripMargin)
    f.upsert(oldText)
    val embedded = f.embeddings.embeddedCount
    for (id <- Seq("doc", "new")) {
      oldPut(id, DocumentIngestion.IncompleteHash)
      f.all(id).current shouldBe false
      oldPut(id, DocumentIngestion.contentHash(newText))
      f.all(id).current shouldBe false

      f.upsert(newText, id) shouldBe "unchanged"
      (f.all(id).text, f.all(id).current) shouldBe (Some(newText), true)
    }
    f.embeddings.embeddedCount shouldBe embedded
  }

  "Deleting" should "remove the texts of a document, of what a source no longer lists, and of all" in withFixture() { f =>
    val dir = directory("a.txt" -> oldText, "b.txt" -> newText)
    val service = ingestion(f.service, directorySource(dir))
    service.runAll().unsafeRunSync()
    f.upsert(oldText)
    f.upsert(newText, "other")
    def texts = f.all.values.flatMap(_.text).toSeq.sorted
    texts shouldBe Seq(newText, newText, oldText, oldText)

    f.service.deleteDocument("doc").unsafeRunSync()
    texts shouldBe Seq(newText, newText, oldText)
    Files.delete(dir.resolve("a.txt"))
    service.runAll().unsafeRunSync().map(_.documentsDeleted) shouldBe Seq(1)
    texts shouldBe Seq(newText, newText)
    f.service.pruneDocuments(Set("other")).unsafeRunSync() shouldBe 1
    texts shouldBe Seq(newText)
    f.service.clearAll.unsafeRunSync()
    f.all shouldBe empty
  }

  it should "remove the texts first, even if it then stops part way" in withFixture() { f =>
    f.upsert(oldText)
    f.upsert(newText, "other")
    val other = f.all("other")
    f.execute("ALTER TABLE chunk_registry RENAME TO chunk_registry_gone")
    an[Exception] should be thrownBy f.service.deleteDocument("doc").unsafeRunSync()
    f.stored.text shouldBe None
    f.all("other") shouldBe other
    an[Exception] should be thrownBy f.service.clearAll.unsafeRunSync()
    f.all.values.map(_.text).toSet shouldBe Set(None)
  }

  "A text over the limit" should "be refused by the API before anything is embedded or written" in withFixture(maxTextMb = 1) { f =>
    // Under 1 MB in characters: the limit counts bytes
    val tooLarge = "é" * (512 * 1024 + 1)
    val largest = "a " * (512 * 1024)
    for ((name, write) <- Seq[(String, () => (Status, Json))](
        "post" -> (() => f.post(tooLarge)), "put" -> (() => f.put(tooLarge)), "upload" -> (() => f.upload(tooLarge, "large.txt")))) withClue(s"$name: ") {
      val (status, body) = write()
      status shouldBe Status.BadRequest
      body.hcursor.get[String]("message").toOption.get should (include("MAX_DOCUMENT_TEXT_MB") and include("1048578 bytes"))
    }
    f.embeddings.embeddedCount shouldBe 0
    f.all shouldBe empty
    f.put(largest)._1 shouldBe Status.Created
    f.stored.text.map(_.length) shouldBe Some(largest.length)
  }

  it should "count as failed in a source's run, which keeps the indexed version and goes on" in withFixture(maxTextMb = 1) { f =>
    val dir = directory("a.txt" -> oldText)
    val service = ingestion(f.service, directorySource(dir))
    service.runAll().unsafeRunSync()
    val before = f.all
    Files.writeString(dir.resolve("a.txt"), "a" * (1024 * 1024 + 1))
    Files.writeString(dir.resolve("b.txt"), newText)

    service.runAll().unsafeRunSync().map(r => (r.documentsFailed, r.documentsAdded, r.documentsDeleted, r.error)) shouldBe Seq((1, 1, 0, None))
    f.all.values.flatMap(_.text).toSet shouldBe Set(oldText, newText)
    before.toSet.subsetOf(f.all.toSet) shouldBe true
  }

  "A text with U+0000" should "be stored without it where the document can be indexed" in withFixture() { f =>
    // The sentence chunker trims it at the edge of a chunk
    val text = s"\u0000$oldText\n\u0000\u0000"
    f.upsert(text) shouldBe "created"
    (f.stored.text, f.stored.current) shouldBe (Some(s"$oldText\n"), true)
    f.upsert(text) shouldBe "unchanged"
    // Within one, the vector table refuses it, as before texts were stored
    a[RuntimeException] should be thrownBy f.upsert("nul\u0000within", "within")
    f.all.keySet shouldBe Set("doc")
  }

  "Reads of the registry" should "not need the text" in withFixture() { f =>
    f.upsert(oldText)
    // A user who may read every column but the text
    f.execute(
      """DO $$ BEGIN
        |  CREATE ROLE no_text LOGIN PASSWORD 'no_text';
        |  EXECUTE (SELECT format('GRANT SELECT (%s) ON document_registry TO no_text', string_agg(quote_ident(column_name), ', '))
        |           FROM information_schema.columns WHERE table_name = 'document_registry' AND column_name <> 'full_text');
        |END $$""".stripMargin)
    val ds = new PGSimpleDataSource()
    ds.setURL(f.db.connectionString)
    ds.setUser("no_text")
    ds.setPassword("no_text")
    val registry = new PgDocumentRegistry(ds)
    val all = CollectionScope.All
    val reads = List[IO[Any]](
      registry.get("doc"), registry.contains("doc"), registry.listIds(), registry.listEntries(), registry.listEntriesSince(Instant.EPOCH),
      registry.listEntriesPage(None, all, 0, 10), registry.listReadablePage(all, UserAuthorization.Anonymous, None, Some("doc"), 0, 10),
      registry.ingestionTimes(), registry.getMultiple(Seq("doc")), registry.listIdsByCollection("default"), registry.listIdsBySource("api"),
      registry.listCollections(), registry.count(), registry.countByCollection("default"), registry.countsByCollection(),
      registry.readableCounts(UserAuthorization.Anonymous), registry.findOrphans(Set.empty, all, None)
    )
    noException should be thrownBy reads.sequence_.unsafeRunSync()
    registry.get("doc").unsafeRunSync().map(_.textStored) shouldBe Some(true)
  }
}
