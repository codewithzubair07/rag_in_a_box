package org.llm4s.ragbox.registry

import cats.effect.IO
import cats.syntax.all._
import org.llm4s.ragbox.config.ChunkingSettings
import org.llm4s.ragbox.db.ConnectionPool

import java.sql.{Connection, PreparedStatement, ResultSet, SQLException}
import java.time.Instant
import javax.sql.DataSource
import scala.util.Using

/**
 * An embedding model. Vectors of two models cannot be compared, also if they are equally long.
 *
 * @param baseUrl       where the provider is called, without anything secret; none for its default address
 * @param baseUrlUsable whether it may be called there when another provider is configured
 */
final case class IndexEmbedding(provider: String, model: String, dimensions: Option[Int], baseUrl: Option[String] = None, baseUrlUsable: Boolean = true) {

  /** Whether both are the same model, as far as is known, at whatever address. */
  def matches(other: IndexEmbedding): Boolean =
    provider == other.provider && model == other.model && dimensions.zip(other.dimensions).forall(_ == _)

  override def toString: String = s"$provider/$model" + dimensions.fold("")(d => s" ($d dimensions)")
}

/**
 * An index, and what it was built with.
 *
 * @param state     `building`, `active` or `retired`; exactly one is active, and at most one is being built
 * @param vectors   its vector table
 * @param embedding none if it is not known
 * @param chunking  the defaults: collections can have their own
 * @param paused    whether an administrator paused building it
 */
final case class IndexRecord(
  id: Int, state: String, vectors: String, embedding: Option[IndexEmbedding], chunking: Option[ChunkingSettings],
  createdAt: Instant, stateSince: Instant, paused: Boolean
) {
  def isActive: Boolean = state == IndexRecord.Active
}

object IndexRecord {
  val Building = "building"
  val Active = "active"
  val Retired = "retired"
}

/**
 * How far an index is.
 *
 * @param done        documents that are up to date in it
 * @param waiting     documents that are not up to date in it, or deleted but not yet from it; what a switch waits for
 * @param failed      those of them that failed at least once
 * @param withoutText documents that are not in it, as their text is not stored
 * @param failures    some of the failed ones, and why
 */
final case class IndexProgress(
  done: Long, waiting: Long, failed: Long, withoutText: Long, oldestWaitingSince: Option[Instant], failures: Seq[(String, String)]
)

/** What there is to build an index from. */
final case class RebuildSize(documents: Long, characters: Long, chunks: Long, calls: Long)

/**
 * The records of the search indexes (`search_indexes`). An index's embedding model changes only while it has no vectors and
 * no document is being written.
 *
 * What waits in an index is in `index_documents`. A trigger on `document_registry` adds to it for every index but the first.
 *
 * @param firstVectors the vector table of the first index, if it is not recorded yet
 */
final class PgIndexRegistry(dataSource: DataSource, firstVectors: String) {
  import PgIndexRegistry._

  private def noVectors(index: IndexRecord) = s"NOT EXISTS (SELECT 1 FROM ${index.vectors})"

  def all: IO[List[IndexRecord]] = records("true")

  def active: IO[IndexRecord] = records(s"state = '${IndexRecord.Active}'").map(_.head)

  def get(id: Int): IO[Option[IndexRecord]] = records("id = ?", id).map(_.headOption)

  private def records(condition: String, values: Any*): IO[List[IndexRecord]] = query(
    dataSource,
    s"""SELECT embedding_provider, embedding_model, embedding_dimensions, chunking_strategy, chunk_size, chunk_overlap, created_at,
       |  embedding_base_url, embedding_base_url_usable, id, state, table_name, state_since, paused
       |FROM search_indexes WHERE $condition ORDER BY id""".stripMargin, values*
  ) { rs =>
    IndexRecord(
      rs.getInt(10), rs.getString(11), Option(rs.getString(12)).getOrElse(firstVectors),
      Option(rs.getString(2)).map(IndexEmbedding(
        rs.getString(1), _, Option(rs.getObject(3)).map(_ => rs.getInt(3)), Option(rs.getString(8)), rs.getBoolean(9)
      )),
      Option(rs.getString(4)).map(ChunkingSettings(_, rs.getInt(5), rs.getInt(6))),
      rs.getTimestamp(7).toInstant, rs.getTimestamp(13).toInstant, rs.getBoolean(14)
    )
  }

  def isEmpty(index: IndexRecord): IO[Boolean] = query(dataSource, s"SELECT ${noVectors(index)}")(_.getBoolean(1)).map(_.head)

  /** How many vectors there are of each length. Reads the whole table. */
  def vectorLengths(index: IndexRecord): IO[Map[Int, Long]] =
    query(dataSource, s"SELECT embedding_dim, count(*) FROM ${index.vectors} GROUP BY 1")(rs => rs.getInt(1) -> rs.getLong(2)).map(_.toMap)

  /** Give an index without vectors other settings. Nothing may be written meanwhile (`DocumentLock.withAllLocked`). */
  def follow(index: IndexRecord, embedding: IndexEmbedding, chunking: ChunkingSettings): IO[Unit] = set(index, embedding, chunking, noVectors(index))

  /** Record the settings of an index that was built before they were recorded. */
  def adopt(index: IndexRecord, embedding: IndexEmbedding, chunking: ChunkingSettings): IO[Unit] = set(index, embedding, chunking, "embedding_model IS NULL")

  private def set(index: IndexRecord, embedding: IndexEmbedding, chunking: ChunkingSettings, condition: String): IO[Unit] = update(
    dataSource,
    s"""UPDATE search_indexes SET embedding_provider = ?, embedding_model = ?, embedding_dimensions = ?::integer,
       |  embedding_base_url = ?, embedding_base_url_usable = ?, chunking_strategy = ?, chunk_size = ?, chunk_overlap = ? WHERE id = ? AND $condition""".stripMargin,
    settings(embedding, chunking) :+ index.id*
  ).void

  /** Record another address of the same provider, with every index that uses it. */
  def moved(embedding: IndexEmbedding): IO[Unit] = update(
    dataSource,
    "UPDATE search_indexes SET embedding_base_url = ?, embedding_base_url_usable = ? WHERE embedding_provider = ?",
    embedding.baseUrl.orNull, embedding.baseUrlUsable, embedding.provider
  ).void

  /** Record that the first vectors will be of documents with this chunking. Does nothing if there are vectors. */
  def followChunking(index: IndexRecord, chunking: ChunkingSettings): IO[Unit] = update(
    dataSource,
    s"""UPDATE search_indexes SET chunking_strategy = ?, chunk_size = ?, chunk_overlap = ?
       |WHERE id = ? AND (chunking_strategy, chunk_size, chunk_overlap) IS DISTINCT FROM (?, ?, ?) AND ${noVectors(index)}""".stripMargin,
    chunking.strategy, chunking.size, chunking.overlap, index.id, chunking.strategy, chunking.size, chunking.overlap
  ).void

  // ------------------------------------------------------------ several indexes

  /** The id of an index to come, which is used for nothing else. */
  def nextId: IO[Int] = query(dataSource, "SELECT nextval(pg_get_serial_sequence('search_indexes', 'id'))")(_.getInt(1)).map(_.head)

  /**
   * Record an index whose empty table `vectors` exists. From then on every document waits in it, except those without a
   * stored text, which are never due.
   *
   * @return false if another one is being built
   */
  def start(id: Int, vectors: String, embedding: IndexEmbedding, chunking: ChunkingSettings): IO[Boolean] =
    withoutWrites { conn =>
      execute(conn,
        s"""INSERT INTO search_indexes (embedding_provider, embedding_model, embedding_dimensions, embedding_base_url, embedding_base_url_usable,
           |  chunking_strategy, chunk_size, chunk_overlap, id, state, table_name)
           |VALUES (?, ?, ?::integer, ?, ?, ?, ?, ?, ?, '${IndexRecord.Building}', ?)""".stripMargin,
        settings(embedding, chunking) :+ id :+ vectors*
      )
      execute(conn,
        s"""INSERT INTO index_documents (index_id, document_id, waiting_since, next_attempt_at)
           |SELECT ?, document_id, now(), CASE WHEN $HasText THEN now() ELSE 'infinity' END FROM document_registry r""".stripMargin, id
      )
    }.as(true).recover { case e: SQLException if e.getSQLState == ExclusionViolation => false }

  /**
   * Make an index the active one, and retire the one that was, unless documents wait in it.
   *
   * @param evenIfBehind activate it also if documents wait in it
   * @param automatic    only if it is still being built, and not paused
   * @return how many wait, if that kept it from becoming active
   */
  def activate(id: Int, evenIfBehind: Boolean, automatic: Boolean = false): IO[Option[Long]] = withoutWrites { conn =>
    val waiting = if (evenIfBehind) 0L else single(conn, s"SELECT count(*) FROM $Waiting WHERE i.index_id = ? AND $CanBeDone", id)
    if (waiting > 0) Some(waiting)
    else {
      // One statement, as there is always exactly one that is active. Nothing changes if the index was removed meanwhile
      execute(conn,
        s"""UPDATE search_indexes SET state = CASE id WHEN ? THEN '${IndexRecord.Active}' ELSE '${IndexRecord.Retired}' END, state_since = now(), paused = false
           |WHERE (id = ? OR state = '${IndexRecord.Active}') AND EXISTS (SELECT 1 FROM search_indexes WHERE id = ?${if (automatic) s" AND state = '${IndexRecord.Building}' AND NOT paused" else ""})""".stripMargin, id, id, id
      )
      // Only with other chunking
      execute(conn,
        s"""UPDATE document_registry r SET chunk_count = n.chunks
           |FROM (SELECT d.document_id, COALESCE(c.chunks, 0) AS chunks FROM document_registry d
           |  LEFT JOIN (SELECT document_id, count(*) AS chunks FROM index_chunks WHERE index_id = $Active GROUP BY 1) c USING (document_id)) n
           |WHERE n.document_id = r.document_id AND r.chunk_count <> n.chunks""".stripMargin
      )
      None
    }
  }

  /** Pause building an index, or go on. @return whether it is being built */
  def pause(id: Int, paused: Boolean): IO[Boolean] =
    update(dataSource, s"UPDATE search_indexes SET paused = ? WHERE id = ? AND state = '${IndexRecord.Building}'", paused, id).map(_ > 0)

  /**
   * Remove an index with all that is in it. Not the active one, nor one that was active a moment ago: another server may still search it.
   *
   * @return whether it was removed
   */
  def remove(index: IndexRecord): IO[Boolean] = ConnectionPool.withTransaction(dataSource) { conn =>
    val removable = s"""id = ? AND (state = '${IndexRecord.Building}'
      |  OR state = '${IndexRecord.Retired}' AND state_since < now() - interval '$StillSearchedMinutes minutes')""".stripMargin
    execute(conn, "SET LOCAL lock_timeout = '2s'")
    // The order matters: what takes long comes before what others wait for. Only this index's background work writes these
    if (single(conn, s"SELECT count(*) FROM search_indexes WHERE $removable", index.id) == 0) throw StillUsed
    execute(conn, "DELETE FROM index_chunks WHERE index_id = ?", index.id)
    // From here on writes wait, for this row and before they lock any of `index_documents`, which go with it
    if (execute(conn, s"DELETE FROM search_indexes WHERE $removable", index.id) == 0) throw StillUsed
    // What was added meanwhile goes with the row too, but not in the first index
    if (index.id == First) execute(conn, "DELETE FROM index_chunks WHERE index_id = ?", index.id)
    // From here on searches wait too. Dropping the table locks both: first the one that indexing a document locks first
    execute(conn, "LOCK TABLE llm4s_collections IN ACCESS EXCLUSIVE MODE")
    execute(conn, s"DROP TABLE IF EXISTS ${index.vectors}")
  }.as(true).recover {
    case StillUsed => false
    case e: SQLException if Busy(e.getSQLState) => false
  }

  /** Whether there is a table with this name. */
  def tableExists(name: String): IO[Boolean] = query(dataSource, "SELECT to_regclass(?) IS NOT NULL", name)(_.getBoolean(1)).map(_.head)

  /** Drop a table that no index was recorded for. */
  def dropTable(name: String): IO[Unit] = update(dataSource, s"DROP TABLE IF EXISTS $name").void

  /**
   * Delete vectors in the collection `path` of documents that are not in it any more, from the indexes that are not active and
   * wait to do so. The collection could not be deleted while there are any.
   */
  def deleteLeftovers(path: String): IO[Unit] = all.flatMap(_.filterNot(_.isActive).traverse_(index => update(
    dataSource,
    s"""DELETE FROM ${index.vectors} v USING llm4s_collections c WHERE c.id = v.collection_id AND c.path = ? AND NOT EXISTS (
       |  SELECT 1 FROM document_registry r WHERE r.document_id = v.metadata->>'docId' AND COALESCE(r.collection, 'default') = c.path)""".stripMargin, path
  )))

  def progress(id: Int): IO[IndexProgress] = for {
    failures <- query(dataSource,
      s"SELECT i.document_id, i.last_error FROM $Waiting WHERE i.index_id = ? AND i.attempts > 0 ORDER BY i.attempts DESC, i.document_id LIMIT $Examples", id
    )(rs => rs.getString(1) -> String.valueOf(rs.getString(2)))
    counts <- query(dataSource,
      s"""SELECT (SELECT count(*) FROM document_registry) - count(r.document_id), count(*) FILTER (WHERE $CanBeDone), count(*) FILTER (WHERE $CanBeDone AND i.attempts > 0),
         |  count(*) FILTER (WHERE NOT $CanBeDone), min(i.waiting_since) FILTER (WHERE $CanBeDone)
         |FROM $Waiting WHERE i.index_id = ?""".stripMargin, id
    )(rs => IndexProgress(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), Option(rs.getTimestamp(5)).map(_.toInstant), failures))
  } yield counts.head

  /** How many documents have no stored text, and the ids of some. */
  def withoutText: IO[(Long, List[String])] = (
    query(dataSource, s"SELECT count(*) FROM document_registry r WHERE NOT $HasText")(_.getLong(1)).map(_.head),
    query(dataSource, s"SELECT document_id FROM document_registry r WHERE NOT $HasText ORDER BY 1 LIMIT $Examples")(_.getString(1))
  ).tupled

  /** What there is to index with `chunking`, which collections can override. Reads all texts. */
  def rebuildSize(chunking: ChunkingSettings, chunksInCall: Int): IO[RebuildSize] = query(dataSource,
    s"""SELECT count(*), COALESCE(sum(size), 0), COALESCE(sum(chunks), 0), COALESCE(sum(ceil(chunks / ?::numeric)), 0)
       |FROM (SELECT length(full_text) AS size, ceil(greatest(length(full_text) - ?, 1) / ?::numeric) AS chunks
       |  FROM document_registry r WHERE $HasText) t""".stripMargin,
    chunksInCall, chunking.overlap, math.max(1, chunking.size - chunking.overlap)
  )(rs => RebuildSize(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4))).map(_.head)

  /**
   * Take a document that is due in the index `id`, for [[ClaimMinutes]]: until then no server takes it, unless it is written again.
   *
   * @param onlyDeleted only one that was deleted
   */
  def claim(id: Int, onlyDeleted: Boolean): IO[Option[String]] = query(dataSource,
    s"""UPDATE index_documents SET next_attempt_at = now() + interval '$ClaimMinutes minutes' WHERE index_id = ? AND document_id = (
       |  SELECT document_id FROM index_documents i WHERE index_id = ? AND waiting_since IS NOT NULL AND next_attempt_at <= now()
       |    ${if (onlyDeleted) "AND NOT EXISTS (SELECT 1 FROM document_registry r WHERE r.document_id = i.document_id)" else ""}
       |  ORDER BY next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED
       |) RETURNING document_id""".stripMargin, id, id
  )(_.getString(1)).map(_.headOption)

  /** Whether documents wait in the active index that no request is indexing now: they failed before, or wait for some time. */
  def activeIsBehind: IO[Boolean] = query(dataSource,
    s"""SELECT EXISTS (SELECT 1 FROM index_documents WHERE index_id = $Active AND waiting_since IS NOT NULL AND next_attempt_at <= now()
       |  AND (attempts > 0 OR waiting_since < now() - interval '30 seconds'))""".stripMargin
  )(_.getBoolean(1)).map(_.head)

  /** Give a document back that was taken with [[claim]]. */
  def release(id: Int, documentId: String): IO[Unit] =
    update(dataSource, "UPDATE index_documents SET next_attempt_at = now() WHERE index_id = ? AND document_id = ? AND waiting_since IS NOT NULL", id, documentId).void

  /** A transaction while which no server, of any version, changes the registry: it waits for statements only, not for indexing. */
  private def withoutWrites[A](work: Connection => A): IO[A] = ConnectionPool.withTransaction(dataSource) { conn =>
    execute(conn, "LOCK TABLE document_registry IN SHARE ROW EXCLUSIVE MODE")
    work(conn)
  }
}

object PgIndexRegistry {

  /** The id of the first index, which is the only one that servers from before V9 know. */
  val First: Int = 1

  /** SQL: the id of the index that is searched. */
  val Active: String = s"(SELECT id FROM search_indexes WHERE state = '${IndexRecord.Active}')"

  /** SQL: whether the text of the current version of the document `r` is stored. */
  private val HasText = "(r.text_hash IS NOT DISTINCT FROM r.content_hash)"

  /** SQL: what waits (`i`), with its document (`r`), and whether it only needs time. */
  private val Waiting = "(SELECT * FROM index_documents WHERE waiting_since IS NOT NULL) i LEFT JOIN document_registry r ON r.document_id = i.document_id"
  private val CanBeDone = s"(r.document_id IS NULL OR $HasText)"

  /** How many documents are named as examples. */
  private val Examples = 10

  /** Longer than embedding a document takes. If it takes longer, or the server stops, another one embeds it again. */
  private val ClaimMinutes = 5

  private val ExclusionViolation = "23P01"

  /** A lock was not free in time, or a deadlock. */
  private val Busy = Set("55P03", "40P01")

  private object StillUsed extends RuntimeException("the index is in use")

  /** Longer than a search on a server that began it before the switch. */
  private val StillSearchedMinutes = 1

  /** The vector table of the active index. That of the first one is `configured`, unless another one was recorded at an earlier start. */
  def vectorTable(dataSource: DataSource, configured: String): IO[String] =
    update(dataSource, s"UPDATE search_indexes SET table_name = ? WHERE id = $First AND table_name IS NULL", configured) *>
      new PgIndexRegistry(dataSource, configured).active.map(_.vectors)

  private def settings(embedding: IndexEmbedding, chunking: ChunkingSettings): Seq[Any] = Seq(
    embedding.provider, embedding.model, embedding.dimensions.map(Int.box).orNull, embedding.baseUrl.orNull, embedding.baseUrlUsable,
    chunking.strategy, chunking.size, chunking.overlap
  )

  private def query[A](dataSource: DataSource, sql: String, values: Any*)(row: ResultSet => A): IO[List[A]] =
    ConnectionPool.withConnection(dataSource)(prepared(_, sql, values)(stmt =>
      Using.resource(stmt.executeQuery())(rs => Iterator.continually(rs).takeWhile(_.next()).map(row).toList)
    ))

  private def update(dataSource: DataSource, sql: String, values: Any*): IO[Int] =
    ConnectionPool.withConnection(dataSource)(execute(_, sql, values*))

  private def execute(connection: Connection, sql: String, values: Any*): Int = prepared(connection, sql, values)(_.executeUpdate())

  private def single(connection: Connection, sql: String, values: Any*): Long = prepared(connection, sql, values) { stmt =>
    Using.resource(stmt.executeQuery()) { rs => rs.next(); rs.getLong(1) }
  }

  private def prepared[A](connection: Connection, sql: String, values: Seq[Any])(run: PreparedStatement => A): A =
    Using.resource(connection.prepareStatement(sql)) { stmt =>
      values.zipWithIndex.foreach { case (value, i) => stmt.setObject(i + 1, value) }
      run(stmt)
    }
}
