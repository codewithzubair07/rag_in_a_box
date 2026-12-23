package org.llm4s.ragbox.registry

import cats.effect.IO
import org.llm4s.ragbox.config.ChunkingSettings
import org.llm4s.ragbox.db.ConnectionPool

import java.sql.ResultSet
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
 * What an index was built with.
 *
 * @param embedding none if it is not known
 * @param chunking  the defaults: collections can have their own
 */
final case class IndexRecord(embedding: Option[IndexEmbedding], chunking: Option[ChunkingSettings], createdAt: Instant)

/**
 * The record of the search index (`search_indexes`), whose vectors are in the table `vectors`. Its embedding model changes
 * only while it has no vectors and no document is being written.
 */
final class PgIndexRegistry(dataSource: DataSource, val vectors: String) {
  import PgIndexRegistry.{query, update, TheIndex}

  private val NoVectors = s"NOT EXISTS (SELECT 1 FROM $vectors)"

  def current: IO[IndexRecord] = query(
    dataSource,
    s"""SELECT embedding_provider, embedding_model, embedding_dimensions, chunking_strategy, chunk_size, chunk_overlap, created_at,
       |  embedding_base_url, embedding_base_url_usable FROM search_indexes WHERE id = $TheIndex""".stripMargin
  ) { rs =>
    IndexRecord(
      Option(rs.getString(2)).map(IndexEmbedding(
        rs.getString(1), _, Option(rs.getObject(3)).map(_ => rs.getInt(3)), Option(rs.getString(8)), rs.getBoolean(9)
      )),
      Option(rs.getString(4)).map(ChunkingSettings(_, rs.getInt(5), rs.getInt(6))),
      rs.getTimestamp(7).toInstant
    )
  }.map(_.head)

  def isEmpty: IO[Boolean] = query(dataSource, s"SELECT $NoVectors")(_.getBoolean(1)).map(_.head)

  /** How many vectors there are of each length. Reads the whole table. */
  def vectorLengths: IO[Map[Int, Long]] =
    query(dataSource, s"SELECT embedding_dim, count(*) FROM $vectors GROUP BY 1")(rs => rs.getInt(1) -> rs.getLong(2)).map(_.toMap)

  /** Give an index without vectors other settings. Nothing may be written meanwhile (`DocumentLock.withAllLocked`). */
  def follow(embedding: IndexEmbedding, chunking: ChunkingSettings): IO[Unit] = set(embedding, chunking, NoVectors)

  /** Record the settings of an index that was built before they were recorded. */
  def adopt(embedding: IndexEmbedding, chunking: ChunkingSettings): IO[Unit] = set(embedding, chunking, "embedding_model IS NULL")

  private def set(embedding: IndexEmbedding, chunking: ChunkingSettings, condition: String): IO[Unit] = update(
    dataSource,
    s"""UPDATE search_indexes SET embedding_provider = ?, embedding_model = ?, embedding_dimensions = ?::integer,
       |  embedding_base_url = ?, embedding_base_url_usable = ?, chunking_strategy = ?, chunk_size = ?, chunk_overlap = ? WHERE id = $TheIndex AND $condition""".stripMargin,
    embedding.provider, embedding.model, embedding.dimensions.map(Int.box).orNull,
    embedding.baseUrl.orNull, embedding.baseUrlUsable, chunking.strategy, chunking.size, chunking.overlap
  )

  /** Record another address of the same provider. */
  def moved(embedding: IndexEmbedding): IO[Unit] = update(
    dataSource,
    s"UPDATE search_indexes SET embedding_base_url = ?, embedding_base_url_usable = ? WHERE id = $TheIndex AND embedding_provider = ?",
    embedding.baseUrl.orNull, embedding.baseUrlUsable, embedding.provider
  )

  /** Record that the first vectors will be of documents with this chunking. Does nothing if there are vectors. */
  def followChunking(chunking: ChunkingSettings): IO[Unit] = update(
    dataSource,
    s"""UPDATE search_indexes SET chunking_strategy = ?, chunk_size = ?, chunk_overlap = ?
       |WHERE id = $TheIndex AND (chunking_strategy, chunk_size, chunk_overlap) IS DISTINCT FROM (?, ?, ?) AND $NoVectors""".stripMargin,
    chunking.strategy, chunking.size, chunking.overlap, chunking.strategy, chunking.size, chunking.overlap
  )
}

object PgIndexRegistry {

  /** The id of the only index there is. A server keeps to it: another index has another table and model. */
  val TheIndex: Int = 1

  /** The vector table of the index: `configured`, unless another one was recorded at an earlier start. */
  def vectorTable(dataSource: DataSource, configured: String): IO[String] = query(
    dataSource, s"UPDATE search_indexes SET table_name = COALESCE(table_name, ?) WHERE id = $TheIndex RETURNING table_name", configured
  )(_.getString(1)).map(_.head)

  private def query[A](dataSource: DataSource, sql: String, values: Any*)(row: ResultSet => A): IO[List[A]] =
    ConnectionPool.withConnection(dataSource) { connection =>
      Using.resource(connection.prepareStatement(sql)) { stmt =>
        values.zipWithIndex.foreach { case (value, i) => stmt.setObject(i + 1, value) }
        Using.resource(stmt.executeQuery())(rs => Iterator.continually(rs).takeWhile(_.next()).map(row).toList)
      }
    }

  private def update(dataSource: DataSource, sql: String, values: Any*): IO[Unit] = ConnectionPool.withConnection(dataSource) { connection =>
    Using.resource(connection.prepareStatement(sql)) { stmt =>
      values.zipWithIndex.foreach { case (value, i) => stmt.setObject(i + 1, value) }
      stmt.executeUpdate()
      ()
    }
  }
}
