package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.rag.permissions._
import org.llm4s.rag.permissions.pg.PgSearchIndex
import org.llm4s.ragbox.config.{AppConfig, DatabaseConfig}
import org.llm4s.ragbox.db.VectorIndex
import org.llm4s.ragbox.testkit.{FakeEmbeddings, LiveService, LogCapture, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger
import scala.util.Using

/** The HNSW index on llm4s's vector table (#168): when it is created, and that it hides nothing. */
class VectorIndexSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val Dims = FakeEmbeddings.Dimensions
  private val tables = new AtomicInteger(0)

  /** A name of its own per test, as suites run in parallel and share the logger. */
  private def newTable(): String = s"vector_index_spec_${tables.incrementAndGet()}"

  private def execute(db: DatabaseConfig, sql: String): IO[Unit] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void)

  private def rows(db: DatabaseConfig, sql: String*): IO[List[String]] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
      sql.init.foreach(stmt.execute)
      val rs = stmt.executeQuery(sql.last)
      Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
    }))

  /** Oid, name and validity of each HNSW index. */
  private def hnsw(db: DatabaseConfig): IO[List[String]] = rows(db,
    s"""SELECT concat_ws(' ', indexrelid, indexrelid::regclass, indisvalid) FROM pg_index
       |WHERE indrelid = to_regclass('${db.tableName}') AND pg_get_indexdef(indexrelid) LIKE '%USING hnsw%'""".stripMargin)

  private def definitions(db: DatabaseConfig): IO[List[String]] =
    rows(db, s"SELECT indexdef FROM pg_indexes WHERE tablename = '${db.tableName}' AND indexdef LIKE '%USING hnsw%'")

  /** What `VectorIndex` logs about `db`'s table during `io`. */
  private def logged(db: DatabaseConfig)(io: IO[Any]): IO[List[String]] =
    LogCapture.of("org.llm4s.ragbox.db.VectorIndex").use(log => io *> log.messages).map(_.filter(_.contains(s"'${db.tableName}'")))

  private def start(db: DatabaseConfig, permissions: Boolean, configure: AppConfig => AppConfig = identity): IO[Unit] =
    liveService(db, permissions, configure = configure).use_

  private def vector(first: String): String =
    s"array_agg(CASE WHEN g = 1 THEN $first ELSE (random() - 0.5) / 4 END ORDER BY g)::vector"

  private def insertPlain(db: DatabaseConfig, count: Int): IO[Unit] = execute(db,
    s"""INSERT INTO ${db.tableName} (id, embedding, embedding_dim, content, metadata)
       |SELECT 'v' || i, ${vector("1")}, $Dims, 'text', '{}'
       |FROM generate_series(1, $count) i, generate_series(1, $Dims) g GROUP BY i;
       |ANALYZE ${db.tableName}""".stripMargin)

  private val queryVector = Array.tabulate(Dims)(i => if (i == 0) 1f else 0f)

  /** The plan of llm4s's search, with nothing disabled. */
  private def plan(db: DatabaseConfig, where: String): IO[String] = {
    val distance = s"(embedding::vector($Dims)) <=> '${queryVector.mkString("[", ",", "]")}'::vector($Dims)"
    rows(db, s"EXPLAIN SELECT id, $distance FROM ${db.tableName} WHERE embedding_dim = $Dims AND ($where) ORDER BY $distance LIMIT 10")
      .map(_.mkString("\n"))
  }

  /** The command docs/production-deployment.md gives. */
  private def documentedCommand(db: DatabaseConfig): String =
    s"""CREATE INDEX CONCURRENTLY idx_${db.tableName}_hnsw_$Dims ON ${db.tableName}
       |  USING hnsw ((embedding::vector($Dims)) vector_cosine_ops)
       |  WITH (m = 16, ef_construction = 64)
       |  WHERE embedding_dim = $Dims""".stripMargin

  Seq(true -> "permission mode", false -> "plain mode").foreach { case (permissions, mode) =>
    s"Startup in $mode" should "create the index once, and searches use it" in withContainers { pg =>
      val db = freshDatabase(pg, newTable())
      val (first, second, searchPlan) = (for {
        _ <- start(db, permissions)
        first <- hnsw(db)
        _ <- start(db, permissions)
        second <- hnsw(db)
        _ <- insertPlain(db, Chunks)
        searchPlan <- plan(db, "TRUE")
      } yield (first, second, searchPlan)).unsafeRunSync()
      first.map(_.split(' ').toList.tail) shouldBe List(List(s"idx_${db.tableName}_hnsw_$Dims", "t"))
      second shouldBe first
      searchPlan should include(s"Index Scan using idx_${db.tableName}_hnsw_$Dims")
    }

    it should "leave a table with vectors alone, and hint at the documented command, which it recognises" in withContainers { pg =>
      val db = freshDatabase(pg, newTable())
      val (created, hint, untouched, documented, after) = (for {
        _ <- start(db, permissions)
        created <- definitions(db)
        _ <- execute(db, s"DROP INDEX idx_${db.tableName}_hnsw_$Dims")
        _ <- insertPlain(db, 3)
        hint <- logged(db)(start(db, permissions))
        untouched <- hnsw(db)
        _ <- execute(db, documentedCommand(db))
        documented <- definitions(db)
        after <- logged(db)(start(db, permissions))
      } yield (created, hint, untouched, documented, after)).unsafeRunSync()
      hint should have size 1
      hint.head should include("\"Vector Index\" in docs/production-deployment.md")
      untouched shouldBe Nil
      documented shouldBe created
      after shouldBe Nil
    }
  }

  "The index" should "be created for the length the embedding model has, whatever is configured" in withContainers { pg =>
    val db = freshDatabase(pg, newTable())
    start(db, permissions = true, c => c.copy(embedding = c.embedding.copy(dimensions = Some(32)))).unsafeRunSync()
    definitions(db).unsafeRunSync().mkString should include(s"vector($Dims)")
  }

  it should "be skipped over 2,000 dimensions, or when they are unknown" in withContainers { pg =>
    Seq(Some(3072) -> "at most 2000 dimensions", None -> "dimensions are unknown").foreach { case (dimensions, reason) =>
      val db = freshDatabase(pg, newTable())
      val log = logged(db)(start(db, permissions = true, c =>
        c.copy(embedding = c.embedding.copy(model = "unknown-model", dimensions = dimensions))
      )).unsafeRunSync()
      log should have size 1
      log.head should include(reason)
      hnsw(db).unsafeRunSync() shouldBe Nil
    }
  }

  it should "be created once by servers starting together" in withContainers { pg =>
    val db = freshDatabase(pg, newTable())
    val log = logged(db)(List.fill(4)(pool(db, maxPoolSize = 1)).parTraverse_(
      _.use(VectorIndex.ensure(_, db.tableName, Some(Dims)))
    )).unsafeRunSync()
    log should have size 1
    log.head should startWith("Created")
    hnsw(db).unsafeRunSync().map(_.split(' ').last) shouldBe List("t")
  }

  it should "replace an invalid one on an empty table" in withContainers { pg =>
    val db = freshDatabase(pg, newTable())
    (start(db, permissions = true) *>
      execute(db, s"UPDATE pg_index SET indisvalid = false WHERE indexrelid = 'idx_${db.tableName}_hnsw_$Dims'::regclass") *>
      start(db, permissions = true)).unsafeRunSync()
    hnsw(db).unsafeRunSync().map(_.split(' ').last) shouldBe List("t")
  }

  it should "not stop the server when it cannot be created" in withContainers { pg =>
    val db = freshDatabase(pg, newTable())
    val log = logged(db)(
      execute(db, s"CREATE VIEW ${db.tableName} AS SELECT 1 AS id") *>
        pool(db).use(VectorIndex.ensure(_, db.tableName, Some(Dims)))
    ).unsafeRunSync()
    log should have size 1
    log.head should startWith("Could not create the vector index")
  }

  // Restricted readers. Every fifth of 3,000 chunks is the reader's, and those are the furthest from the query.
  private val Chunks = 3000

  private final case class Readers(service: LiveService, fifth: UserAuthorization, twelve: UserAuthorization, three: UserAuthorization)

  private def readers(db: DatabaseConfig): Resource[IO, Readers] =
    liveService(db, permissions = true).evalMap { live =>
      def reader(name: String): IO[PrincipalId] =
        IO.fromEither(live.service.principals.get.getOrCreate(ExternalPrincipal.User(name)).left.map(e => new RuntimeException(e.message)))
      for {
        fifth <- reader("fifth@example.com")
        twelve <- reader("twelve@example.com")
        three <- reader("three@example.com")
        other <- reader("other@example.com")
        _ <- execute(db,
          s"""INSERT INTO ${db.tableName} (id, embedding, embedding_dim, content, metadata, collection_id, readable_by)
             |SELECT 'v' || i, ${vector("(CASE WHEN i % 5 = 0 THEN -1 ELSE 1 END)")}, $Dims, 'text', '{}',
             |  (SELECT id FROM llm4s_collections WHERE path = 'default'),
             |  CASE WHEN i % 5 <> 0 THEN ARRAY[${other.value}] WHEN i <= 15 THEN ARRAY[${fifth.value}, ${twelve.value}, ${three.value}]
             |       WHEN i <= 60 THEN ARRAY[${fifth.value}, ${twelve.value}] ELSE ARRAY[${fifth.value}] END
             |FROM generate_series(1, $Chunks) i, generate_series(1, $Dims) g GROUP BY i;
             |ANALYZE ${db.tableName}""".stripMargin)
      } yield Readers(live, UserAuthorization(Set(fifth)), UserAuthorization(Set(twelve)), UserAuthorization(Set(three)))
    }

  private def find(index: SearchIndex, auth: UserAuthorization): IO[Seq[String]] =
    IO.blocking(index.query(auth, CollectionPattern.All, queryVector, 10, None).fold(e => fail(e.message), _.map(_.record.id)))

  private def exactTop10(db: DatabaseConfig, auth: UserAuthorization): IO[List[String]] = rows(db,
    "SET enable_indexscan = off",
    s"""SELECT id FROM ${db.tableName} WHERE readable_by && ARRAY[${auth.asSeq.mkString(",")}]
       |ORDER BY embedding <=> '${queryVector.mkString("[", ",", "]")}' LIMIT 10""".stripMargin)

  "A user who may read few documents" should "get all of topK, also when the index scan gives up first" in withContainers { pg =>
    val db = freshDatabase(pg, newTable())
    // pgvector's 20,000, scaled down with the data; new connections read it
    execute(db, s"ALTER DATABASE ${db.database} SET hnsw.max_scan_tuples = 500").unsafeRunSync()
    readers(db).use { r =>
      for {
        searchPlan <- plan(db, s"collection_id IN (1) AND (readable_by = '{}' OR readable_by && ARRAY[${r.fifth.asSeq.mkString(",")}])")
        llm4sOnly <- find(PgSearchIndex.fromDataSource(r.service.dataSource, db.tableName).toOption.get, r.fifth)
        index = r.service.service.searchIndex.get
        found <- find(index, r.fifth)
        expected <- exactTop10(db, r.fifth)
        twelve <- find(index, r.twelve)
        three <- find(index, r.three)
        settings <- IO.blocking(Using.resource(r.service.dataSource.getConnection()) { conn =>
          val rs = conn.createStatement().executeQuery("SELECT current_setting('enable_indexscan'), current_setting('plan_cache_mode')")
          rs.next()
          (conn.getAutoCommit, rs.getString(1), rs.getString(2))
        })
      } yield {
        searchPlan should include(s"Index Scan using idx_${db.tableName}_hnsw_$Dims")
        // Without the fallback the reader loses results: this is the case under test
        llm4sOnly.size should be < 10
        found shouldBe expected
        twelve should have size 10
        three should have size 3
        settings shouldBe (true, "on", "auto")
      }
    }.unsafeRunSync()
  }

  it should "get topK with pgvector's own limits" in withContainers { pg =>
    val db = freshDatabase(pg, newTable())
    val counts = readers(db).use { r =>
      List(r.fifth, r.twelve, r.three).traverse(find(r.service.service.searchIndex.get, _).map(_.size))
    }.unsafeRunSync()
    counts shouldBe List(10, 10, 3)
  }
}
