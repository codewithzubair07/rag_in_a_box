package org.llm4s.ragbox.db

import cats.effect.IO
import org.llm4s.rag.permissions._
import org.llm4s.rag.permissions.pg.PgSearchIndex
import org.llm4s.types.Result
import org.llm4s.vectorstore.{KeywordSearchResult, MetadataFilter, PgVectorStore, ScoredRecord}

import java.sql.Connection
import javax.sql.DataSource
import scala.util.Using
import scala.util.control.NonFatal

/**
 * The HNSW index on llm4s's vector table: created on an empty table at startup, and kept from
 * hiding results from users who may read few documents.
 */
object VectorIndex {

  /** The key of the advisory lock [[ensure]] holds: "ragv" in ASCII, then 0. */
  val LockKey: Long = 0x72616776L << 32

  // llm4s's (and pgvector's) defaults
  private val M = 16
  private val EfConstruction = 64

  /**
   * Create the index for vectors of `dimensions` on `table` if the table is empty and has none.
   * A table with vectors is left alone, as building the index blocks writes; a hint is logged
   * instead. Servers starting together do this one at a time. Never fails: searches work without
   * the index, so a failure is logged.
   */
  def ensure(dataSource: DataSource, table: String, dimensions: Option[Int]): IO[Unit] =
    dimensions match {
      case None =>
        IO(logger.warn(s"No vector index on '$table': the embedding model's dimensions are unknown. Set EMBEDDING_DIMENSIONS to the length of its vectors"))
      case Some(dims) if dims > PgVectorStore.MaxIndexedDimensions =>
        IO(logger.warn(
          s"No vector index on '$table': pgvector indexes at most ${PgVectorStore.MaxIndexedDimensions} dimensions and the embedding model has $dims, so searches get slower as documents are added"
        ))
      case Some(dims) =>
        AdvisoryLock.waitFor(dataSource, LockKey, Migrations.LockRetryInterval)
          .use(conn => IO.blocking(ensureLocked(dataSource, conn, table, dims)))
          .handleError(e => logger.warn(s"Could not create the vector index on '$table'; searches work without it, but slower: ${e.getMessage}"))
    }

  private def ensureLocked(dataSource: DataSource, conn: Connection, table: String, dims: Int): Unit = {
    // On the lock's connection, so that a pool of one is enough
    val onLock = new DelegatingDataSource(dataSource) {
      override def getConnection(): Connection = Migrations.unclosable(conn)
    }
    // Also creates the table, if llm4s's pipeline could not be built yet
    val store = orThrow(PgVectorStore.create(onLock, table))
    if (!hasIndex(conn, table, dims)) {
      if (holdsVectors(conn, table))
        logger.info(
          s"'$table' holds vectors but has no index for $dims dimensions, so searches get slower as documents are added. To add one, see \"Vector Index\" in docs/production-deployment.md"
        )
      else {
        orThrow(store.createHnswIndex(dims, M, EfConstruction))
        logger.info(s"Created the vector index on '$table' for $dims dimensions")
      }
    }
  }

  /** Whether `table` has a valid index, whatever its name, on the expression llm4s's searches order by. */
  private def hasIndex(conn: Connection, table: String, dims: Int): Boolean =
    Using.resource(conn.prepareStatement(
      """SELECT EXISTS (SELECT 1 FROM pg_index
        |WHERE indrelid = to_regclass(?) AND indisvalid
        |AND position(? IN pg_get_indexdef(indexrelid)) > 0)""".stripMargin
    )) { stmt =>
      stmt.setString(1, table)
      stmt.setString(2, s"USING hnsw (((embedding)::vector($dims)) vector_cosine_ops)")
      single(stmt.executeQuery())
    }

  private def holdsVectors(conn: Connection, table: String): Boolean =
    Using.resource(conn.createStatement())(stmt => single(stmt.executeQuery(s"SELECT EXISTS (SELECT 1 FROM $table)")))

  private def single(result: java.sql.ResultSet): Boolean = Using.resource(result) { rs =>
    rs.next()
    rs.getBoolean(1)
  }

  private def orThrow[A](result: Result[A]): A = result.fold(e => throw new IllegalStateException(e.message), identity)

  /**
   * `index`, a `PgSearchIndex` on `table`, except that a vector search that finds fewer than `topK`
   * chunks is run again without the HNSW index. pgvector applies the permission filter after its
   * index scan, which gives up after `hnsw.max_scan_tuples` (20,000) vectors or `work_mem`: a user
   * whose documents are all further from the query than that would get few of them, or none.
   */
  def withExactFallback(index: SearchIndex, dataSource: DataSource, table: String): Result[SearchIndex] =
    PgSearchIndex.fromDataSource(new WithoutIndexScans(dataSource), table).map(new ExactFallback(index, _))

  /**
   * Connections that do not use an HNSW index (bitmap scans still use the permission indexes). They
   * are in a transaction the pool rolls back on `close()`, which ends the settings.
   */
  private final class WithoutIndexScans(pool: DataSource) extends DelegatingDataSource(pool) {
    override def getConnection(): Connection = {
      val conn = pool.getConnection()
      try {
        conn.setAutoCommit(false)
        // The second setting: a plan the connection has cached for the same query may use the index
        Using.resource(conn.createStatement())(_.execute(
          "SET LOCAL enable_indexscan = off; SET LOCAL plan_cache_mode = force_custom_plan"
        ))
        conn
      } catch {
        case NonFatal(e) =>
          conn.close()
          throw e
      }
    }
  }

  private final class ExactFallback(index: SearchIndex, exact: SearchIndex) extends SearchIndex {
    override def query(
      auth: UserAuthorization,
      collectionPattern: CollectionPattern,
      queryVector: Array[Float],
      topK: Int,
      additionalFilter: Option[MetadataFilter]
    ): Result[Seq[ScoredRecord]] =
      index.query(auth, collectionPattern, queryVector, topK, additionalFilter).flatMap { found =>
        if (found.size >= topK) Right(found)
        else exact.query(auth, collectionPattern, queryVector, topK, additionalFilter)
      }

    // Everything else is the index's own
    override def principals: PrincipalStore = index.principals
    override def collections: CollectionStore = index.collections
    override def pgConfig: Option[SearchIndex.PgConfig] = index.pgConfig
    override def keywordQuery(
      auth: UserAuthorization,
      collectionPattern: CollectionPattern,
      queryText: String,
      topK: Int,
      additionalFilter: Option[MetadataFilter]
    ): Result[Seq[KeywordSearchResult]] = index.keywordQuery(auth, collectionPattern, queryText, topK, additionalFilter)
    override def ingest(
      collectionPath: CollectionPath,
      documentId: String,
      chunks: Seq[ChunkWithEmbedding],
      metadata: Map[String, String],
      readableBy: Set[PrincipalId]
    ): Result[Seq[String]] = index.ingest(collectionPath, documentId, chunks, metadata, readableBy)
    override def moveDocument(
      collectionPath: CollectionPath,
      documentId: String,
      chunks: Seq[ChunkWithEmbedding],
      metadata: Map[String, String],
      readableBy: Set[PrincipalId]
    ): Result[Seq[String]] = index.moveDocument(collectionPath, documentId, chunks, metadata, readableBy)
    override def deleteDocument(collectionPath: CollectionPath, documentId: String): Result[Long] =
      index.deleteDocument(collectionPath, documentId)
    override def deleteDocumentFromAllCollections(documentId: String): Result[Long] =
      index.deleteDocumentFromAllCollections(documentId)
    override def clearCollection(collectionPath: CollectionPath): Result[Long] = index.clearCollection(collectionPath)
    override def initializeSchema(): Result[Unit] = index.initializeSchema()
    override def dropSchema(): Result[Unit] = index.dropSchema()
    override def close(): Unit = index.close()
  }

  private val logger = org.slf4j.LoggerFactory.getLogger("org.llm4s.ragbox.db.VectorIndex")
}
