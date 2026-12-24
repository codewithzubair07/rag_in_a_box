package org.llm4s.ragbox.store

import cats.effect.IO
import org.llm4s.ragbox.model.{ChunkInfo, ChunkListResponse, ChunkSizeDistribution}

/** A collection's chunk count and average chunk size (characters). */
final case class CollectionChunkStats(chunkCount: Int, avgChunkSize: Double)

/**
 * Trait for storing and retrieving chunk information.
 *
 * This provides visibility into how documents have been chunked,
 * allowing users to understand and tune their RAG configuration. What is read is always of the active index.
 */
trait ChunkStore {

  /**
   * Store chunks for a document in `index`.
   * Replaces any existing chunks for the document there.
   */
  def store(index: Int, documentId: String, chunks: Seq[ChunkInfo]): IO[Unit]

  /**
   * Get all chunks for a document.
   */
  def getChunks(documentId: String): IO[Seq[ChunkInfo]]

  /**
   * Get a specific chunk by document ID and index.
   */
  def getChunk(documentId: String, index: Int): IO[Option[ChunkInfo]]

  /**
   * List all chunks with pagination.
   */
  def listChunks(page: Int, pageSize: Int): IO[ChunkListResponse]

  /**
   * Get chunk size distribution statistics.
   */
  def getChunkSizeDistribution(): IO[ChunkSizeDistribution]

  /**
   * Get total chunk count.
   */
  def count(): IO[Int]
  /**
   * Chunk count and average chunk size per collection, keyed like the document registry's
   * collections ("default" for chunks with no collection).
   */
  def statsByCollection(): IO[Map[String, CollectionChunkStats]]

  /**
   * Delete all chunks for a document from `index`.
   */
  def deleteByDocument(index: Int, documentId: String): IO[Unit]
  /**
   * Clear all chunks of `index`.
   */
  def clear(index: Int): IO[Unit]
}
