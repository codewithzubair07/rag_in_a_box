package org.llm4s.ragbox.testkit

import cats.effect.IO
import cats.syntax.all._
import org.llm4s.rag.permissions.UserAuthorization
import org.llm4s.ragbox.registry.{CollectionScope, DocumentEntry, DocumentEntryPage, DocumentRegistry, IndexBacklog, SourceBacklog, StoredDocument, SyncInfo}
import java.time.Instant
import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration

/**
 * In-memory implementation of DocumentRegistry for fast testing.
 *
 * Thread-safe for sequential IO operations.
 */
class InMemoryDocumentRegistry extends DocumentRegistry {

  private val documents: mutable.Map[String, DocumentEntry] = mutable.Map.empty
  private var lastSyncTime: Option[Instant] = None

  override def get(documentId: String): IO[Option[DocumentEntry]] =
    IO.pure(documents.get(documentId))

  private val texts: mutable.Map[String, String] = mutable.Map.empty
  private var lastRevision = 0L

  override def put(entry: DocumentEntry): IO[Unit] = IO(documents.update(entry.documentId, entry))

  override def store(entry: DocumentEntry, text: String, indexed: Boolean, fromRun: Boolean): IO[StoredDocument] = IO {
    lastRevision += 1
    val stored = entry.copy(textStored = true, revision = Some(lastRevision), waitingSince = Option.unless(indexed)(Instant.now()))
    documents.update(entry.documentId, stored)
    texts.update(entry.documentId, text)
    StoredDocument(stored, text)
  }

  override def stored(documentId: String): IO[Option[StoredDocument]] =
    IO((documents.get(documentId), texts.get(documentId)).mapN(StoredDocument(_, _)))

  override def indexed(index: Int, documentId: String, revision: Long, chunks: Int): IO[Boolean] = IO {
    val current = documents.get(documentId).filter(_.revision.contains(revision))
    current.foreach(e => documents.update(documentId, e.copy(chunkCount = chunks, waitingSince = None, indexingError = None)))
    current.isDefined
  }

  override def retryLater(index: Int, documentId: String, error: Option[String], delay: FiniteDuration, nothingIndexed: Boolean): IO[Unit] =
    IO(documents.updateWith(documentId)(_.map(e => e.copy(indexingError = error.orElse(e.indexingError))))).void

  override def due(index: Int, limit: Int, changesFirst: Boolean, onlyDeleted: Boolean): IO[Seq[String]] =
    IO(documents.values.filter(_.waitingSince.isDefined).map(_.documentId).take(limit).toSeq)

  override def claim(index: Int, documentId: String, held: Option[Instant]): IO[Option[Instant]] =
    IO(documents.get(documentId).flatMap(_.waitingSince))

  override def release(index: Int, documentId: String, held: Instant): IO[Boolean] = claim(index, documentId, None).map(_.contains(held))

  override def claimed(index: Int, documentId: String): IO[Boolean] = IO.pure(false)

  override def backlogBySource(): IO[Map[String, SourceBacklog]] = IO(documents.values.filter(_.waitingSince.isDefined).toSeq
    .flatMap(e => e.sourceId.map(_ -> e)).groupMap(_._1)(_._2).view
    .mapValues(waiting => SourceBacklog(waiting.size.toLong, waiting.count(_.indexingError.isDefined).toLong)).toMap)

  override def backlog(): IO[IndexBacklog] = IO {
    val waiting = documents.values.flatMap(_.waitingSince).toSeq
    IndexBacklog(waiting.size, waiting.minOption, documents.values.count(!_.textStored))
  }

  override def removed(index: Int, documentId: Option[String]): IO[Unit] = IO.unit

  override def remove(documentId: String): IO[Unit] =
    IO(documents.remove(documentId)).void

  override def contains(documentId: String): IO[Boolean] =
    IO.pure(documents.contains(documentId))

  override def listIds(): IO[Seq[String]] =
    IO.pure(documents.keys.toSeq)

  override def listEntries(): IO[Seq[DocumentEntry]] =
    IO.pure(documents.values.toSeq)

  override def listEntriesSince(since: Instant): IO[Seq[DocumentEntry]] =
    IO.pure(documents.values.filter(_.updatedAt.isAfter(since)).toSeq)

  override def listReadablePage(
    collections: CollectionScope,
    auth: UserAuthorization,
    collection: Option[String],
    search: Option[String],
    offset: Int,
    limit: Int
  ): IO[DocumentEntryPage] = IO {
    val all = DocumentListing.list(
      documents.values.toSeq, e => collections(e.collection.getOrElse("default")) && e.readableTo(auth), collection, search
    )
    DocumentEntryPage(all.slice(offset, offset + limit), all.size)
  }

  override def getMultiple(documentIds: Seq[String]): IO[Seq[DocumentEntry]] =
    IO.pure(documentIds.flatMap(documents.get))

  override def listIdsByCollection(collection: String): IO[Seq[String]] =
    IO.pure(documents.values.filter(_.collection.contains(collection)).map(_.documentId).toSeq)

  override def listIdsBySource(sourceId: String): IO[Seq[String]] =
    IO.pure(documents.values.filter(_.sourceId.contains(sourceId)).map(_.documentId).toSeq)

  override def listCollections(): IO[Seq[String]] =
    IO.pure(documents.values.flatMap(_.collection).toSeq.distinct)

  override def count(): IO[Int] =
    IO.pure(documents.size)

  override def countByCollection(collection: String): IO[Int] =
    IO.pure(documents.values.count(_.collection.contains(collection)))

  override def clear(): IO[Unit] =
    IO(documents.clear())

  override def findOrphans(keepIds: Set[String], collections: CollectionScope, source: Option[String]): IO[Seq[DocumentEntry]] =
    IO.pure(documents.values.toSeq.filter(e =>
      !keepIds(e.documentId) && collections(e.collection.getOrElse("default")) && source.forall(s => e.sourceId.contains(s))))

  override def getSyncInfo(): IO[SyncInfo] =
    IO.pure(SyncInfo(lastSyncTime))

  override def markSyncComplete(): IO[Unit] =
    IO { lastSyncTime = Some(Instant.now()) }

  // ============================================================
  // Test Helper Methods
  // ============================================================

  /**
   * Clear all documents for test isolation.
   */
  def reset(): Unit = {
    documents.clear()
    lastSyncTime = None
  }

  /**
   * Get the internal document count for assertions.
   */
  def documentCount: Int = documents.size

  /**
   * Check if a specific document exists.
   */
  def hasDocument(documentId: String): Boolean = documents.contains(documentId)

  /**
   * Seed the registry with test documents.
   */
  def seed(entries: Seq[DocumentEntry]): Unit = {
    entries.foreach(e => documents.update(e.documentId, e))
  }
}

object InMemoryDocumentRegistry {
  /**
   * Create a new in-memory document registry.
   */
  def apply(): InMemoryDocumentRegistry = new InMemoryDocumentRegistry()

  /**
   * Create a registry pre-seeded with test documents.
   */
  def withDocuments(entries: Seq[DocumentEntry]): InMemoryDocumentRegistry = {
    val registry = new InMemoryDocumentRegistry()
    registry.seed(entries)
    registry
  }
}
