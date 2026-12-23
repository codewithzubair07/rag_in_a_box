package org.llm4s.ragbox.testkit

import org.llm4s.error.LLMError
import org.llm4s.rag.permissions._
import org.llm4s.vectorstore.{MetadataFilter, ScoredRecord}

/**
 * A search index with principals and collections in memory (the default collection exists, as after
 * a start). Searching or ingesting through it is not expected, and fails.
 */
class StubSearchIndex extends SearchIndex {
  val principals: MockPrincipalStore = new MockPrincipalStore
  val collections: MockCollectionStore = new MockCollectionStore
  collections.create(CollectionConfig.publicLeaf(CollectionPath.unsafe("default")))

  private def unexpected(operation: String) = throw new AssertionError(s"$operation reached the stub search index")

  def query(auth: UserAuthorization, pattern: CollectionPattern, embedding: Array[Float], topK: Int, filter: Option[MetadataFilter]): Either[LLMError, Seq[ScoredRecord]] =
    unexpected("query")
  def ingest(path: CollectionPath, documentId: String, chunks: Seq[ChunkWithEmbedding], metadata: Map[String, String], readableBy: Set[PrincipalId]): Either[LLMError, Seq[String]] =
    unexpected("ingest")
  def deleteDocument(path: CollectionPath, documentId: String): Either[LLMError, Long] = unexpected("deleteDocument")
  def clearCollection(path: CollectionPath): Either[LLMError, Long] = unexpected("clearCollection")
  def initializeSchema(): Either[LLMError, Unit] = Right(())
  def dropSchema(): Either[LLMError, Unit] = Right(())
  def close(): Unit = ()
}
