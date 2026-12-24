package org.llm4s.ragbox.registry

import cats.effect.IO
import cats.syntax.all._
import org.llm4s.rag.permissions.UserAuthorization
import org.llm4s.ragbox.model.CollectionStats

import java.time.Instant
import scala.concurrent.duration._

/**
 * What the registry says about a document, whether or not that version is indexed yet.
 *
 * @param documentId Unique document identifier
 * @param contentHash Hash of the document content (the client's, or a SHA-256) for change detection;
 *                    `DocumentIngestion.IncompleteHash` if a write of an earlier version did not finish
 * @param chunkCount Number of chunks that are indexed, which can be of an older version (see `waitingSince`)
 * @param metadata Document metadata
 * @param collection Optional collection name for grouping documents;
 *                   `DocumentIngestion.MovingCollection` if a move by an earlier version did not finish
 * @param indexedAt When the document was first stored
 * @param updatedAt When the document was last updated
 * @param readableBy Principal ids (llm4s `PrincipalId.value`) who may read the document; empty means "inherit from
 *                   the collection", and only 0 (no principal's id) nobody but administrators.
 *                   Decides who may see and change the document (see
 *                   [[readableTo]]), and part of the upsert change check, so an
 *                   access-list-only change is re-applied.
 * @param sourceId The configured ingestion source that owns the document, if any. A source's
 *                 sync removes only documents it owns, so sources never delete each other's
 *                 documents (or ones uploaded through the API).
 * @param textStored Whether the text of the version `contentHash` names is stored. This and the following are
 *                   read only: [[DocumentRegistry.put]] ignores them
 * @param revision A number that changes with every [[DocumentRegistry.store]]; none for a document without a text
 * @param waitingSince Since when the document waits to be indexed in the active index; none if it is
 * @param indexingError Why it could not be indexed the last time, in a few words without its text
 */
final case class DocumentEntry(
  documentId: String,
  contentHash: String,
  chunkCount: Int,
  metadata: Map[String, String],
  collection: Option[String],
  indexedAt: Instant,
  updatedAt: Instant,
  readableBy: Set[Int] = Set.empty,
  sourceId: Option[String] = None,
  textStored: Boolean = false,
  revision: Option[Long] = None,
  waitingSince: Option[Instant] = None,
  indexingError: Option[String] = None
) {

  /**
   * Whether the document's own access list admits `auth`; its collection must admit it too. This is
   * llm4s's search rule (`PgSearchIndex.permissionFilter`), in SQL
   * `readable_by = '{}' OR readable_by && ?` with `auth.asSeq`, and no condition for an administrator.
   */
  def readableTo(auth: UserAuthorization): Boolean =
    auth.isAdmin || readableBy.isEmpty || auth.asSeq.exists(readableBy.contains)
}

/** A document with its text, as it is stored: what it is indexed from. */
final case class StoredDocument(entry: DocumentEntry, text: String)

/**
 * What is not indexed.
 *
 * @param waiting documents that wait to be indexed, or whose vectors wait to be deleted
 * @param since   since when the oldest of them waits
 * @param withoutText documents that cannot be indexed from their text, as it is not stored
 */
final case class IndexBacklog(waiting: Int, since: Option[Instant], withoutText: Int)

/** How many documents of a source wait to be indexed, and how many of these failed at least once. */
final case class SourceBacklog(waiting: Long, failed: Long)

/**
 * A page of document entries and how many match in all.
 */
final case class DocumentEntryPage(entries: Seq[DocumentEntry], total: Int)

/**
 * Sync status information.
 *
 * @param lastSyncTime When the last sync was completed
 */
final case class SyncInfo(
  lastSyncTime: Option[Instant]
)

/**
 * Which collections a caller may see. A predicate on collection names ("default" for documents
 * with none) that is also data, so [[PgDocumentRegistry]] can apply the same rule in SQL.
 */
enum CollectionScope extends (String => Boolean) {
  case All
  /** `roots` and the collections below them (`a/b` is below `a`): an access token's restriction. */
  case Under(roots: Set[String])
  /** Just `names`: the collections a user may query, where a sub-collection has its own readers. */
  case Exactly(names: Set[String])

  def apply(collection: String): Boolean = this match {
    case All => true
    case Under(roots) => roots.exists(root => collection == root || collection.startsWith(root + "/"))
    case Exactly(names) => names.contains(collection)
  }
}

/**
 * Trait for document registry operations.
 *
 * The document registry tracks which documents have been ingested,
 * their content hashes for change detection, and sync status.
 */
trait DocumentRegistry {

  /**
   * Get a document entry by ID.
   */
  def get(documentId: String): IO[Option[DocumentEntry]]

  /**
   * Put or update a document entry, leaving its text, its revision and what is indexed as they are.
   */
  def put(entry: DocumentEntry): IO[Unit]

  /**
   * Store a document with its text, under a new revision, in one transaction. From then on it waits to be indexed,
   * unless its vectors are `indexed` already. The entry's `chunkCount` counts only for a new document.
   *
   * @param fromRun whether a source's run stores it: then it lets changes through the API pass (see [[due]])
   */
  def store(entry: DocumentEntry, text: String, indexed: Boolean = false, fromRun: Boolean = false): IO[StoredDocument]

  /** A document with its text, if that is the text of its current version. The only read of the text. */
  def stored(documentId: String): IO[Option[StoredDocument]]

  /**
   * Record that `revision` is indexed in `index`, in `chunks` chunks.
   *
   * @return false, with nothing changed, if it is no longer the document's revision
   */
  def indexed(index: Int, documentId: String, revision: Long, chunks: Int): IO[Boolean]

  /**
   * Record that indexing a document in `index`, or deleting its vectors there, did not happen.
   *
   * @param error          why it failed: it is due again after a time that doubles with every failure, up to `delay`. None if it did
   *                       not fail, but has to wait: it is due after `delay`
   * @param nothingIndexed whether its vectors and chunks are gone
   */
  def retryLater(index: Int, documentId: String, error: Option[String], delay: FiniteDuration, nothingIndexed: Boolean): IO[Unit]

  /**
   * Ids of documents that wait to be indexed in `index`, or for their vectors to be deleted there, and are due, the longest first.
   *
   * @param changesFirst whether those that a source's run stored come after all others
   * @param onlyDeleted  only those that were deleted
   */
  def due(index: Int, limit: Int, changesFirst: Boolean = false, onlyDeleted: Boolean = false): IO[Seq[String]]

  /**
   * Take a document that is due in `index` for a few minutes ([[DocumentRegistry.ClaimedFor]]): until then no server takes it,
   * unless it is written again.
   *
   * @param held the claim to extend, instead of taking a document that is due
   * @return the claim; None if somebody else has it, or the document was written or deleted
   */
  def claim(index: Int, documentId: String, held: Option[Instant] = None): IO[Option[Instant]]

  /** Give a document back that was taken with [[claim]]: it is due now. @return whether `held` was still the claim */
  def release(index: Int, documentId: String, held: Instant): IO[Boolean]

  /** Whether a server has taken this document of `index`, and works on it. */
  def claimed(index: Int, documentId: String): IO[Boolean]

  /** What is not indexed in the active index. */
  def backlog(): IO[IndexBacklog]

  /** How many documents of each source wait in the active index, and how many of these failed. Sources without any are left out. */
  def backlogBySource(): IO[Map[String, SourceBacklog]]

  /**
   * Delete a document entry with its text. Its vectors and chunks wait to be deleted, until [[removed]] from each index.
   */
  def remove(documentId: String): IO[Unit]

  /** Record that the vectors and chunks of a deleted document, or with `None` of all deleted ones, are gone from `index`. */
  def removed(index: Int, documentId: Option[String]): IO[Unit]

  /**
   * Check if a document exists in the registry.
   */
  def contains(documentId: String): IO[Boolean]

  /**
   * List all document IDs.
   */
  def listIds(): IO[Seq[String]]

  /**
   * List all document entries (full details).
   */
  def listEntries(): IO[Seq[DocumentEntry]]

  /**
   * List document entries modified since a given time.
   */
  def listEntriesSince(since: Instant): IO[Seq[DocumentEntry]]

  /**
   * A page of entries for the sync API: those updated after `since` (ordered by update time)
   * or all (ordered by indexing time), restricted to `collections` ("default" is the documents
   * with no collection), and to the documents sync source `source` owns when given.
   *
   * The default filters [[listEntries]] in memory; database registries override it with a
   * paged query.
   */
  def listEntriesPage(
    since: Option[Instant],
    collections: CollectionScope,
    offset: Int,
    limit: Int,
    source: Option[String] = None
  ): IO[DocumentEntryPage] =
    since.fold(listEntries())(listEntriesSince).map { entries =>
      val visible = entries.filter(e =>
        collections(e.collection.getOrElse("default")) && source.forall(s => e.sourceId.contains(s)))
      DocumentEntryPage(visible.slice(offset, offset + limit), visible.size)
    }

  /**
   * A page of the documents in `collections` that `auth` may read ([[DocumentEntry.readableTo]]),
   * most recently updated first (to the millisecond, then by id).
   *
   * @param collection only documents shown under this collection: their own or, when they have
   *                   none, the one their metadata names
   * @param search only documents whose id, filename or title contains this text, ignoring case
   */
  def listReadablePage(
    collections: CollectionScope,
    auth: UserAuthorization,
    collection: Option[String],
    search: Option[String],
    offset: Int,
    limit: Int
  ): IO[DocumentEntryPage]

  /**
   * When the earliest current document was indexed and the latest one updated (None when there
   * are none). The default reads [[listEntries]]; database registries override it.
   */
  def ingestionTimes(): IO[(Option[Instant], Option[Instant])] =
    listEntries().map { entries =>
      (entries.map(_.indexedAt).minOption, entries.map(_.updatedAt).maxOption)
    }

  /**
   * Get multiple document entries by ID (batch lookup).
   */
  def getMultiple(documentIds: Seq[String]): IO[Seq[DocumentEntry]]

  /**
   * List document IDs in a specific collection.
   */
  def listIdsByCollection(collection: String): IO[Seq[String]]

  /**
   * List the IDs of documents owned by an ingestion source.
   */
  def listIdsBySource(sourceId: String): IO[Seq[String]]

  /**
   * List all unique collection names.
   */
  def listCollections(): IO[Seq[String]]

  /**
   * Get total document count.
   */
  def count(): IO[Int]

  /**
   * Get document count in a specific collection.
   */
  def countByCollection(collection: String): IO[Int]

  /**
   * Document count per collection, keyed like [[listCollections]] ("default" for documents with
   * no collection). Implementations backed by a database should override this with a single
   * query; the default issues one count per collection.
   */
  def countsByCollection(): IO[Map[String, Int]] =
    listCollections().flatMap { collections =>
      collections.toList.traverse(c => countByCollection(c).map(c -> _)).map(_.toMap)
    }

  /**
   * For every collection with documents ("default" for documents with none), how many of them
   * `auth` may read ([[DocumentEntry.readableTo]]) and those documents' chunks. Zeros when it may
   * read none. The default reads [[listEntries]]; database registries override it with a query.
   */
  def readableCounts(auth: UserAuthorization): IO[Seq[CollectionStats]] =
    listEntries().map(_.groupBy(_.collection.getOrElse("default")).toSeq.map { case (name, entries) =>
      val readable = entries.filter(_.readableTo(auth))
      CollectionStats(name, readable.size, readable.map(_.chunkCount).sum)
    })

  /**
   * [[remove]] every document.
   */
  def clear(): IO[Unit]

  /**
   * The entries of the documents not in `keepIds`, restricted like [[listEntriesPage]] to
   * `collections` and, when given, to those sync source `source` owns.
   */
  def findOrphans(keepIds: Set[String], collections: CollectionScope, source: Option[String]): IO[Seq[DocumentEntry]]

  /**
   * Get sync status.
   */
  def getSyncInfo(): IO[SyncInfo]

  /**
   * Mark sync as completed.
   */
  def markSyncComplete(): IO[Unit]
}

object DocumentRegistry {

  /** Until another server takes over from one that was killed. A server that works on a document extends its claim. */
  val ClaimedFor: FiniteDuration = 2.minutes
}
