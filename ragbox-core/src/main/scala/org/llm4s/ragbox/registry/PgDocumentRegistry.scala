package org.llm4s.ragbox.registry

import cats.effect.IO
import io.circe.parser._
import io.circe.syntax._
import org.llm4s.rag.permissions.UserAuthorization
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.model.CollectionStats

import java.sql.{Connection, PreparedStatement, ResultSet, Timestamp}
import java.time.Instant
import javax.sql.DataSource
import scala.concurrent.duration.FiniteDuration
import scala.util.Using

/**
 * PostgreSQL-backed document registry.
 *
 * Persists document tracking information to PostgreSQL for durability
 * across application restarts.
 */
class PgDocumentRegistry(dataSource: DataSource) extends DocumentRegistry {
  import PgIndexRegistry.Active
  import PgDocumentRegistry.{nothingIndexed, EntryColumns, FirstDelaySeconds, FirstIndex, ReadableBy, Registered}

  override def get(documentId: String): IO[Option[DocumentEntry]] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql =
      s"""SELECT $EntryColumns
        |FROM document_registry WHERE document_id = ?""".stripMargin
    val stmt = connection.prepareStatement(sql)
    try {
      stmt.setString(1, documentId)
      val rs = stmt.executeQuery()
      if (rs.next()) Some(rowToEntry(rs)) else None
    } finally {
      stmt.close()
    }
  }

  override def put(entry: DocumentEntry): IO[Unit] = ConnectionPool.withConnection(dataSource) { connection =>
    Using.resource(connection.prepareStatement(upsert("", "", "chunk_count = EXCLUDED.chunk_count"))) { stmt =>
      setEntry(connection, stmt, entry)
      stmt.executeUpdate()
    }
  }

  /** Insert or update an entry (see [[setEntry]]), with more columns and `updates`. */
  private def upsert(columns: String, values: String, updates: String): String =
    s"""INSERT INTO document_registry (document_id, content_hash, chunk_count, metadata, collection, indexed_at, updated_at, readable_by, source_id$columns)
      |VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?$values)
      |ON CONFLICT (document_id) DO UPDATE SET
      |    content_hash = EXCLUDED.content_hash,
      |    metadata = EXCLUDED.metadata,
      |    collection = EXCLUDED.collection,
      |    updated_at = EXCLUDED.updated_at,
      |    readable_by = EXCLUDED.readable_by,
      |    source_id = EXCLUDED.source_id,
      |    $updates""".stripMargin

  private def setEntry(connection: Connection, stmt: PreparedStatement, entry: DocumentEntry): Unit = {
    stmt.setString(1, entry.documentId)
    stmt.setString(2, entry.contentHash)
    stmt.setInt(3, entry.chunkCount)
    stmt.setString(4, entry.metadata.asJson.noSpaces)
    stmt.setString(5, entry.collection.orNull)
    stmt.setTimestamp(6, Timestamp.from(entry.indexedAt))
    stmt.setTimestamp(7, Timestamp.from(entry.updatedAt))
    stmt.setArray(8, connection.createArrayOf("integer", entry.readableBy.toSeq.sorted.map(Int.box).toArray))
    stmt.setString(9, entry.sourceId.orNull)
  }

  /**
   * One statement writes both tables, as do those below. Only the first index is in it: a trigger does the same for all others, so
   * `fromRun` is set once they all have their row.
   */
  override def store(entry: DocumentEntry, text: String, indexed: Boolean, fromRun: Boolean): IO[StoredDocument] = {
    // PostgreSQL text cannot hold NUL
    val stored = text.replace("\u0000", "")
    ConnectionPool.withTransaction(dataSource) { connection =>
      val document = Using.resource(connection.prepareStatement(
        s"""WITH stored AS (${upsert(
            ", full_text, text_hash, revision", ", ?, ?, nextval('document_revision_seq')",
            "full_text = EXCLUDED.full_text, text_hash = EXCLUDED.text_hash, revision = EXCLUDED.revision"
          )} RETURNING document_id, revision
          |), waits AS (INSERT INTO index_documents AS i (index_id, document_id, indexed_revision, waiting_since, next_attempt_at)
          |SELECT s.id, document_id, ${if (indexed) "revision, NULL, NULL" else s"($Registered), now(), now()"} FROM stored, $FirstIndex
          |ON CONFLICT (index_id, document_id) DO UPDATE SET
          |    indexed_revision = ${if (indexed) "EXCLUDED.indexed_revision" else "i.indexed_revision"},
          |    waiting_since = ${if (indexed) "NULL" else "COALESCE(i.waiting_since, now())"},
          |    next_attempt_at = EXCLUDED.next_attempt_at, attempts = 0, last_error = NULL
          |) SELECT revision FROM stored""".stripMargin
      )) { stmt =>
        setEntry(connection, stmt, entry)
        stmt.setString(10, stored)
        stmt.setString(11, entry.contentHash)
        Using.resource(stmt.executeQuery()) { rs =>
          rs.next()
          StoredDocument(entry.copy(revision = Some(rs.getLong(1))), stored)
        }
      }
      Using.resource(connection.prepareStatement(
        "UPDATE index_documents SET from_run = ? WHERE index_id IN (SELECT id FROM search_indexes) AND document_id = ? AND from_run <> ?"
      )) { stmt =>
        stmt.setBoolean(1, fromRun)
        stmt.setString(2, entry.documentId)
        stmt.setBoolean(3, fromRun)
        stmt.executeUpdate()
      }
      document
    }
  }

  override def stored(documentId: String): IO[Option[StoredDocument]] = ConnectionPool.withConnection(dataSource) { connection =>
    Using.resource(connection.prepareStatement(
      s"SELECT $EntryColumns, full_text FROM document_registry WHERE document_id = ? AND text_hash = content_hash"
    )) { stmt =>
      stmt.setString(1, documentId)
      Using.resource(stmt.executeQuery())(rs => Option.when(rs.next())(StoredDocument(rowToEntry(rs), rs.getString("full_text"))))
    }
  }

  override def indexed(index: Int, documentId: String, revision: Long, chunks: Int): IO[Boolean] = update(
    s"""WITH current AS (
      |  SELECT document_id, revision FROM document_registry WHERE document_id = ? AND revision = ? FOR NO KEY UPDATE
      |), counted AS (
      |  UPDATE document_registry r SET chunk_count = ? FROM current c WHERE r.document_id = c.document_id AND $Active = ?
      |)
      |UPDATE index_documents i SET indexed_revision = c.revision, waiting_since = NULL, next_attempt_at = NULL, attempts = 0, last_error = NULL
      |FROM current c WHERE i.index_id = ? AND i.document_id = c.document_id""".stripMargin,
    documentId, revision, chunks, index, index
  ).map(_ == 1)

  override def retryLater(index: Int, documentId: String, error: Option[String], delay: FiniteDuration, nothingIndexed: Boolean): IO[Unit] = update(
    s"""WITH uncounted AS (UPDATE document_registry SET chunk_count = 0 WHERE $nothingIndexed AND $Active = ? AND document_id = ?)
       |INSERT INTO index_documents AS i (index_id, document_id, waiting_since, next_attempt_at, attempts, last_error)
       |VALUES (?, ?, now(), now() + LEAST($FirstDelaySeconds, ?) * interval '1 second', ${if (error.isDefined) 1 else 0}, ?)
       |ON CONFLICT (index_id, document_id) DO UPDATE SET
       |    indexed_revision = CASE WHEN $nothingIndexed THEN NULL ELSE i.indexed_revision END,
       |    waiting_since = COALESCE(i.waiting_since, now()),
       |    next_attempt_at = now() + ${if (error.isDefined) s"LEAST($FirstDelaySeconds * 2 ^ LEAST(i.attempts, 20), ?)" else "?"} * interval '1 second',
       |    attempts = i.attempts + EXCLUDED.attempts, last_error = COALESCE(EXCLUDED.last_error, i.last_error)""".stripMargin,
    index, documentId, index, documentId, delay.toSeconds, error.orNull, delay.toSeconds
  ).void

  override def due(index: Int, limit: Int, changesFirst: Boolean, onlyDeleted: Boolean): IO[Seq[String]] = query(
    s"""SELECT document_id FROM index_documents i WHERE index_id = ? AND waiting_since IS NOT NULL AND next_attempt_at <= now()
       |${if (onlyDeleted) "AND NOT EXISTS (SELECT 1 FROM document_registry r WHERE r.document_id = i.document_id)" else ""}
       |ORDER BY ${if (changesFirst) "from_run, " else ""}next_attempt_at LIMIT ?""".stripMargin, index, limit
  )(_.getString(1))

  override def claim(index: Int, documentId: String, held: Option[Instant]): IO[Option[Instant]] = query(
    s"""UPDATE index_documents SET next_attempt_at = now() + interval '${DocumentRegistry.ClaimedFor.toSeconds} seconds',
       |  claimed_until = now() + interval '${DocumentRegistry.ClaimedFor.toSeconds} seconds'
       |WHERE index_id = ? AND document_id = ? AND waiting_since IS NOT NULL AND next_attempt_at ${if (held.isDefined) "= ?" else "<= now()"}
       |RETURNING next_attempt_at""".stripMargin, Seq(index, documentId) ++ held.map(Timestamp.from)*
  )(_.getTimestamp(1).toInstant).map(_.headOption)

  override def release(index: Int, documentId: String, held: Instant): IO[Boolean] = update(
    "UPDATE index_documents SET next_attempt_at = now() WHERE index_id = ? AND document_id = ? AND waiting_since IS NOT NULL AND next_attempt_at = ?",
    index, documentId, Timestamp.from(held)
  ).map(_ > 0)

  override def claimed(index: Int, documentId: String): IO[Boolean] = query(
    s"SELECT 1 FROM index_documents i WHERE index_id = ? AND document_id = ? AND waiting_since IS NOT NULL AND ${PgIndexRegistry.Claimed}", index, documentId
  )(_ => ()).map(_.nonEmpty)

  override def backlog(): IO[IndexBacklog] = ConnectionPool.withConnection(dataSource) { connection =>
    Using.resource(connection.createStatement()) { stmt =>
      Using.resource(stmt.executeQuery(
        s"""SELECT count(*), min(waiting_since),
          |  (SELECT count(*) FROM document_registry WHERE text_hash IS DISTINCT FROM content_hash)
          |FROM index_documents WHERE index_id = $Active AND waiting_since IS NOT NULL""".stripMargin
      )) { rs =>
        rs.next()
        IndexBacklog(rs.getInt(1), Option(rs.getTimestamp(2)).map(_.toInstant), rs.getInt(3))
      }
    }
  }

  override def backlogBySource(): IO[Map[String, SourceBacklog]] = query(
    s"""SELECT r.source_id, count(*), count(*) FILTER (WHERE i.attempts > 0)
       |FROM index_documents i JOIN document_registry r USING (document_id)
       |WHERE i.index_id = $Active AND i.waiting_since IS NOT NULL AND r.source_id IS NOT NULL GROUP BY 1""".stripMargin
  )(rs => rs.getString(1) -> SourceBacklog(rs.getLong(2), rs.getLong(3))).map(_.toMap)

  override def remove(documentId: String): IO[Unit] = update(delete(" WHERE document_id = ?", s"SELECT s.id, ?, now(), now() FROM $FirstIndex"), documentId, documentId).void

  override def clear(): IO[Unit] = update(delete("", s"SELECT s.id, document_id, now(), now() FROM deleted, $FirstIndex")).void

  /** Delete entries, and leave the vectors and chunks of `documents` (id and two times) to be deleted. */
  private def delete(which: String, documents: String): String =
    s"""WITH deleted AS (DELETE FROM document_registry$which RETURNING document_id)
       |INSERT INTO index_documents AS i (index_id, document_id, waiting_since, next_attempt_at) $documents
       |ON CONFLICT (index_id, document_id) DO UPDATE SET
       |    indexed_revision = NULL, waiting_since = COALESCE(i.waiting_since, now()), next_attempt_at = now(), last_error = NULL""".stripMargin

  override def removed(index: Int, documentId: Option[String]): IO[Unit] = update(
    s"DELETE FROM index_documents i WHERE i.index_id = $index AND NOT EXISTS (SELECT 1 FROM document_registry r WHERE r.document_id = i.document_id)" +
      documentId.fold("")(_ => " AND document_id = ?"),
    documentId.toSeq*
  ).void

  private def query[A](sql: String, values: Any*)(row: ResultSet => A): IO[Seq[A]] = ConnectionPool.withConnection(dataSource) { connection =>
    Using.resource(connection.prepareStatement(sql)) { stmt =>
      values.zipWithIndex.foreach { case (value, i) => stmt.setObject(i + 1, value) }
      Using.resource(stmt.executeQuery())(rs => Iterator.continually(rs).takeWhile(_.next()).map(row).toVector)
    }
  }

  private def update(sql: String, values: Any*): IO[Int] = ConnectionPool.withConnection(dataSource) { connection =>
    Using.resource(connection.prepareStatement(sql)) { stmt =>
      values.zipWithIndex.foreach { case (value, i) => stmt.setObject(i + 1, value) }
      stmt.executeUpdate()
    }
  }

  override def contains(documentId: String): IO[Boolean] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "SELECT 1 FROM document_registry WHERE document_id = ?"
    val stmt = connection.prepareStatement(sql)
    try {
      stmt.setString(1, documentId)
      val rs = stmt.executeQuery()
      rs.next()
    } finally {
      stmt.close()
    }
  }

  override def listIds(): IO[Seq[String]] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "SELECT document_id FROM document_registry ORDER BY indexed_at"
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      val ids = scala.collection.mutable.ArrayBuffer.empty[String]
      while (rs.next()) {
        ids += rs.getString("document_id")
      }
      ids.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listEntries(): IO[Seq[DocumentEntry]] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql =
      s"""SELECT $EntryColumns
        |FROM document_registry ORDER BY indexed_at""".stripMargin
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      val entries = scala.collection.mutable.ArrayBuffer.empty[DocumentEntry]
      while (rs.next()) {
        entries += rowToEntry(rs)
      }
      entries.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listEntriesSince(since: Instant): IO[Seq[DocumentEntry]] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql =
      s"""SELECT $EntryColumns
        |FROM document_registry WHERE updated_at > ? ORDER BY updated_at""".stripMargin
    val stmt = connection.prepareStatement(sql)
    try {
      stmt.setTimestamp(1, Timestamp.from(since))
      val rs = stmt.executeQuery()
      val entries = scala.collection.mutable.ArrayBuffer.empty[DocumentEntry]
      while (rs.next()) {
        entries += rowToEntry(rs)
      }
      entries.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listEntriesPage(
    since: Option[Instant],
    collections: CollectionScope,
    offset: Int,
    limit: Int,
    source: Option[String]
  ): IO[DocumentEntryPage] = ConnectionPool.withConnection(dataSource) { connection =>
    page(
      connection,
      since.toList.map(s => Condition("updated_at > ?", Timestamp.from(s))) ++
        inScope(connection, collections) ++
        source.toList.map(Condition("source_id = ?", _)),
      if (since.isDefined) "updated_at, document_id" else "indexed_at, document_id",
      offset, limit
    )
  }

  override def listReadablePage(
    collections: CollectionScope,
    auth: UserAuthorization,
    collection: Option[String],
    search: Option[String],
    offset: Int,
    limit: Int
  ): IO[DocumentEntryPage] =
    // PostgreSQL text cannot hold NUL (it would refuse the parameter), so nothing matches it
    if ((collection ++ search).exists(_.contains('\u0000'))) IO.pure(DocumentEntryPage(Seq.empty, 0))
    else ConnectionPool.withConnection(dataSource) { connection =>
      page(
        connection,
        inScope(connection, collections) ++
          List(Condition(ReadableBy, auth.isAdmin, principalIds(connection, auth))) ++
          collection.toList.map(Condition("COALESCE(collection, metadata->>'collection') = ?", _)) ++
          // Both sides lower-cased by the database, so they always agree (in a database with the C locale,
          // for ASCII letters only). A missing filename shows as the id, which is searched anyway
          search.toList.map(q => Condition(
            Seq("document_id", "metadata->>'filename'", "metadata->>'title'")
              .map(field => s"strpos(lower($field), lower(?)) > 0").mkString("(", " OR ", ")"),
            q, q, q
          )),
        // "C": by code point, whatever the database's locale
        "date_trunc('milliseconds', updated_at) DESC, document_id COLLATE \"C\"",
        offset, limit
      )
    }

  /**
   * Which of the chunks `chunkIds` of the vector table `vectors`, which is that of `index`, a search by `auth` may return: those whose document is
   * registered, in the collection the chunk is in, and readable to `auth` ([[DocumentEntry.readableTo]]), and has
   * been indexed since its id was last deleted.
   * Not an `IO`, as llm4s's search, which this is part of, is a blocking call.
   */
  def searchable(index: Int, vectors: String, auth: UserAuthorization, chunkIds: Seq[String]): Set[String] =
    Using.resource(dataSource.getConnection) { connection =>
      Using.resource(connection.prepareStatement(
        s"""SELECT v.id
          |FROM $vectors v
          |JOIN llm4s_collections c ON c.id = v.collection_id
          |JOIN (SELECT document_id, COALESCE(collection, 'default') AS collection FROM document_registry
          |  WHERE $ReadableBy AND NOT ${nothingIndexed(index, "document_registry.document_id")}) r
          |  ON r.document_id = v.metadata->>'docId' AND r.collection = c.path
          |WHERE v.id = ANY(?)""".stripMargin
      )) { stmt =>
        stmt.setBoolean(1, auth.isAdmin)
        stmt.setArray(2, principalIds(connection, auth))
        stmt.setArray(3, connection.createArrayOf("text", chunkIds.toArray[AnyRef]))
        Using.resource(stmt.executeQuery())(rs => Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toSet)
      }
    }

  /** A `WHERE` condition and the values of its parameters. */
  private final case class Condition(sql: String, values: Any*)

  /** [[CollectionScope]] in SQL. Names are compared as plain text, so `%`, `_` and `\` are nothing special. */
  private def inScope(connection: Connection, scope: CollectionScope): List[Condition] = {
    def array(names: Set[String]) = connection.createArrayOf("text", names.toArray[AnyRef])
    scope match {
      case CollectionScope.All => Nil
      case CollectionScope.Under(roots) => List(Condition(
        "EXISTS (SELECT 1 FROM unnest(?::text[]) AS a(c) " +
          "WHERE COALESCE(collection, 'default') = a.c OR left(COALESCE(collection, 'default'), length(a.c) + 1) = a.c || '/')",
        array(roots)
      ))
      case CollectionScope.Exactly(names) => List(Condition("COALESCE(collection, 'default') = ANY(?::text[])", array(names)))
    }
  }

  private def principalIds(connection: Connection, auth: UserAuthorization): java.sql.Array =
    connection.createArrayOf("integer", auth.asSeq.map(Int.box).toArray)

  /** The page of entries that meet `conditions`, and how many do in all, in one query. */
  private def page(connection: Connection, conditions: List[Condition], order: String, offset: Int, limit: Int): DocumentEntryPage = {
    val matching = "FROM document_registry" + (if (conditions.isEmpty) "" else conditions.map(_.sql).mkString(" WHERE ", " AND ", ""))
    val values = conditions.flatMap(_.values)
    def query[A](sql: String, values: Seq[Any])(read: ResultSet => A): A = {
      val stmt = connection.prepareStatement(sql)
      try {
        values.zipWithIndex.foreach { case (value, i) => stmt.setObject(i + 1, value) }
        read(stmt.executeQuery())
      } finally {
        stmt.close()
      }
    }
    // The count is a subquery rather than COUNT(*) OVER (), which would carry every matching row
    // through the sort whole
    val (entries, total) = query(
      s"SELECT $EntryColumns, (SELECT COUNT(*) $matching) AS total $matching ORDER BY $order OFFSET ? LIMIT ?",
      values ++ values ++ Seq(offset, limit)
    ) { rs =>
      val entries = scala.collection.mutable.ArrayBuffer.empty[DocumentEntry]
      var total = 0
      while (rs.next()) {
        entries += rowToEntry(rs)
        total = rs.getInt("total")
      }
      (entries.toSeq, total)
    }
    if (entries.nonEmpty || offset == 0) DocumentEntryPage(entries, total)
    // Past the last page there is no row to carry the total, so count separately
    else DocumentEntryPage(Seq.empty, query(s"SELECT COUNT(*) $matching", values)(rs => if (rs.next()) rs.getInt(1) else 0))
  }

  override def ingestionTimes(): IO[(Option[Instant], Option[Instant])] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery("SELECT MIN(indexed_at), MAX(updated_at) FROM document_registry")
      if (rs.next()) (Option(rs.getTimestamp(1)).map(_.toInstant), Option(rs.getTimestamp(2)).map(_.toInstant))
      else (None, None)
    } finally {
      stmt.close()
    }
  }

  override def getMultiple(documentIds: Seq[String]): IO[Seq[DocumentEntry]] = ConnectionPool.withConnection(dataSource) { connection =>
    if (documentIds.isEmpty) {
      Seq.empty
    } else {
      // Use ANY with array for efficient batch lookup
      val sql =
        s"""SELECT $EntryColumns
          |FROM document_registry WHERE document_id = ANY(?)""".stripMargin
      val stmt = connection.prepareStatement(sql)
      try {
        val array = connection.createArrayOf("text", documentIds.toArray)
        stmt.setArray(1, array)
        val rs = stmt.executeQuery()
        val entries = scala.collection.mutable.ArrayBuffer.empty[DocumentEntry]
        while (rs.next()) {
          entries += rowToEntry(rs)
        }
        entries.toSeq
      } finally {
        stmt.close()
      }
    }
  }

  override def listIdsByCollection(collection: String): IO[Seq[String]] = ConnectionPool.withConnection(dataSource) { connection =>
    // Handle "default" as the pseudo-collection for documents without explicit collection
    val (sql, useParam) = if (collection == "default") {
      ("SELECT document_id FROM document_registry WHERE collection IS NULL ORDER BY indexed_at", false)
    } else {
      ("SELECT document_id FROM document_registry WHERE collection = ? ORDER BY indexed_at", true)
    }
    val stmt = connection.prepareStatement(sql)
    try {
      if (useParam) stmt.setString(1, collection)
      val rs = stmt.executeQuery()
      val ids = scala.collection.mutable.ArrayBuffer.empty[String]
      while (rs.next()) {
        ids += rs.getString("document_id")
      }
      ids.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listIdsBySource(sourceId: String): IO[Seq[String]] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.prepareStatement("SELECT document_id FROM document_registry WHERE source_id = ?")
    try {
      stmt.setString(1, sourceId)
      val rs = stmt.executeQuery()
      val ids = scala.collection.mutable.ArrayBuffer.empty[String]
      while (rs.next()) {
        ids += rs.getString("document_id")
      }
      ids.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listCollections(): IO[Seq[String]] = ConnectionPool.withConnection(dataSource) { connection =>
    // First get all distinct non-null collections
    val sql = "SELECT DISTINCT collection FROM document_registry WHERE collection IS NOT NULL ORDER BY collection"
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      val collections = scala.collection.mutable.ArrayBuffer.empty[String]
      while (rs.next()) {
        collections += rs.getString("collection")
      }
      // Also check if there are documents with no collection (legacy/default)
      val defaultCheckSql = "SELECT EXISTS(SELECT 1 FROM document_registry WHERE collection IS NULL)"
      val defaultCheck = connection.createStatement()
      try {
        val defaultRs = defaultCheck.executeQuery(defaultCheckSql)
        val hasDefault = defaultRs.next() && defaultRs.getBoolean(1)
        if (hasDefault) {
          // Prepend "default" for documents without explicit collection
          ("default" +: collections.toSeq)
        } else {
          collections.toSeq
        }
      } finally {
        defaultCheck.close()
      }
    } finally {
      stmt.close()
    }
  }

  override def count(): IO[Int] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "SELECT COUNT(*) FROM document_registry"
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      if (rs.next()) rs.getInt(1) else 0
    } finally {
      stmt.close()
    }
  }

  override def countByCollection(collection: String): IO[Int] = ConnectionPool.withConnection(dataSource) { connection =>
    // Handle "default" as the pseudo-collection for documents without explicit collection
    val (sql, useParam) = if (collection == "default") {
      ("SELECT COUNT(*) FROM document_registry WHERE collection IS NULL", false)
    } else {
      ("SELECT COUNT(*) FROM document_registry WHERE collection = ?", true)
    }
    val stmt = connection.prepareStatement(sql)
    try {
      if (useParam) stmt.setString(1, collection)
      val rs = stmt.executeQuery()
      if (rs.next()) rs.getInt(1) else 0
    } finally {
      stmt.close()
    }
  }

  /** Computed in SQL, so entries that are kept or out of scope are never loaded into memory. */
  override def findOrphans(
    keepIds: Set[String],
    collections: CollectionScope,
    source: Option[String]
  ): IO[Seq[DocumentEntry]] = ConnectionPool.withConnection(dataSource) { connection =>
    val conditions = Condition("NOT (document_id = ANY(?))", connection.createArrayOf("text", keepIds.toArray[AnyRef])) ::
      inScope(connection, collections) ++ source.toList.map(Condition("source_id = ?", _))
    val stmt = connection.prepareStatement(
      s"SELECT $EntryColumns FROM document_registry WHERE ${conditions.map(_.sql).mkString(" AND ")} ORDER BY indexed_at"
    )
    try {
      conditions.flatMap(_.values).zipWithIndex.foreach { case (value, i) => stmt.setObject(i + 1, value) }
      val rs = stmt.executeQuery()
      val entries = scala.collection.mutable.ArrayBuffer.empty[DocumentEntry]
      while (rs.next()) {
        entries += rowToEntry(rs)
      }
      entries.toSeq
    } finally {
      stmt.close()
    }
  }

  /** One `GROUP BY` instead of a count query per collection. */
  override def countsByCollection(): IO[Map[String, Int]] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(
        "SELECT COALESCE(collection, 'default') AS coll, COUNT(*) FROM document_registry GROUP BY 1"
      )
      val counts = Map.newBuilder[String, Int]
      while (rs.next()) {
        counts += rs.getString(1) -> rs.getInt(2)
      }
      counts.result()
    } finally {
      stmt.close()
    }
  }

  override def readableCounts(auth: UserAuthorization): IO[Seq[CollectionStats]] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.prepareStatement(
      s"""SELECT COALESCE(collection, 'default'), COUNT(*) FILTER (WHERE readable),
        |       COALESCE(SUM(chunk_count) FILTER (WHERE readable), 0)
        |FROM (SELECT collection, chunk_count, $ReadableBy AS readable FROM document_registry) d
        |GROUP BY 1""".stripMargin
    )
    try {
      stmt.setBoolean(1, auth.isAdmin)
      stmt.setArray(2, principalIds(connection, auth))
      val rs = stmt.executeQuery()
      val counts = Seq.newBuilder[CollectionStats]
      while (rs.next()) {
        counts += CollectionStats(rs.getString(1), rs.getInt(2), rs.getInt(3))
      }
      counts.result()
    } finally {
      stmt.close()
    }
  }

  override def getSyncInfo(): IO[SyncInfo] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "SELECT last_sync_time FROM sync_status WHERE id = 1"
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      if (rs.next()) {
        val ts = rs.getTimestamp("last_sync_time")
        SyncInfo(Option(ts).map(_.toInstant))
      } else {
        SyncInfo(None)
      }
    } finally {
      stmt.close()
    }
  }

  override def markSyncComplete(): IO[Unit] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "UPDATE sync_status SET last_sync_time = NOW() WHERE id = 1"
    val stmt = connection.createStatement()
    try {
      stmt.executeUpdate(sql)
    } finally {
      stmt.close()
    }
  }

  private def rowToEntry(rs: ResultSet): DocumentEntry = {
    val metadataJson = rs.getString("metadata")
    val metadata: Map[String, String] = parse(metadataJson)
      .flatMap(_.as[Map[String, String]])
      .getOrElse(Map.empty)

    DocumentEntry(
      documentId = rs.getString("document_id"),
      contentHash = rs.getString("content_hash"),
      chunkCount = rs.getInt("chunk_count"),
      metadata = metadata,
      collection = Option(rs.getString("collection")),
      indexedAt = rs.getTimestamp("indexed_at").toInstant,
      updatedAt = rs.getTimestamp("updated_at").toInstant,
      readableBy = Option(rs.getArray("readable_by"))
        .map(_.getArray.asInstanceOf[Array[java.lang.Integer]].map(_.intValue).toSet)
        .getOrElse(Set.empty),
      sourceId = Option(rs.getString("source_id")),
      textStored = rs.getBoolean("text_stored"),
      revision = Option(rs.getObject("revision")).map(_ => rs.getLong("revision")),
      waitingSince = Option(rs.getTimestamp("waiting_since")).map(_.toInstant),
      indexingError = Option(rs.getString("last_error"))
    )
  }
}

object PgDocumentRegistry {

  /** What is read into a [[DocumentEntry]] by `rowToEntry`: never the text itself, which can be large. */
  private val EntryColumns =
    "document_id, content_hash, chunk_count, metadata, collection, indexed_at, updated_at, readable_by, source_id, " +
      "COALESCE(text_hash = content_hash, FALSE) AS text_stored, revision, " +
      Seq("waiting_since", "last_error").map(column => // Not a join: these are read for the rows of a page only
        s"(SELECT $column FROM index_documents i WHERE i.index_id = ${PgIndexRegistry.Active} AND i.document_id = document_registry.document_id) AS $column").mkString(", ")

  /** SQL: the first index (`s`), if it still exists. One that is being removed is waited for. */
  private val FirstIndex = s"(SELECT id FROM search_indexes WHERE id = ${PgIndexRegistry.First} FOR KEY SHARE) s"

  /**
   * SQL: 0 as the indexed revision of the document `stored`, if it was registered before this statement: by an earlier
   * version, which recorded none.
   */
  private val Registered = "SELECT 0 FROM document_registry r WHERE r.document_id = stored.document_id"

  /** SQL: whether the vectors a document may have in `index` are not its own, but those of a deleted one with the same id. */
  private[ragbox] def nothingIndexed(index: Int, id: String): String =
    s"EXISTS (SELECT 1 FROM index_documents i WHERE i.index_id = $index AND i.document_id = $id AND i.waiting_since IS NOT NULL AND i.indexed_revision IS NULL)"

  /** After the first failure to index a document. */
  private val FirstDelaySeconds = 30

  /** [[DocumentEntry.readableTo]] in SQL; its parameters are `auth.isAdmin` and the ids of `auth`. */
  private val ReadableBy = "(? OR readable_by = '{}' OR readable_by && ?)"

  /**
   * A PostgreSQL document registry. The schema is managed by Flyway ([[org.llm4s.ragbox.db.Migrations]]); this does no I/O.
   */
  def apply(dataSource: DataSource): IO[PgDocumentRegistry] = IO.pure(new PgDocumentRegistry(dataSource))
}
