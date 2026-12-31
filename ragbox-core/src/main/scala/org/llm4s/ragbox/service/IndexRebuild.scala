package org.llm4s.ragbox.service

import cats.effect.IO
import cats.syntax.all._
import org.llm4s.rag.embed.EmbeddingBatching
import org.llm4s.ragbox.db.VectorIndex
import org.llm4s.ragbox.model.{IndexFailure, IndexStatus, RebuildEstimate}
import org.llm4s.ragbox.registry.{IndexRecord, PgIndexRegistry}
import org.llm4s.ragbox.service.RagPipelines.blockingResult

import javax.sql.DataSource

/**
 * Building an index with the configured settings next to the one that is searched, and switching to it (issue #183).
 *
 * This only creates, switches and removes indexes, when an administrator says so. [[DocumentIngestion.indexWaiting]] fills
 * them from the stored texts, and calls [[finish]]. What was active stays, retired and up to date, so that one can go back.
 */
final class IndexRebuild(indexes: ActiveIndex, pipelines: RagPipelines, dataSource: DataSource) {
  import IndexRebuild.logger
  import indexes.records

  /** All indexes, and how far each is. */
  def list: IO[Seq[IndexStatus]] = records.all.flatMap(_.traverse(status))

  private def status(on: IndexRecord): IO[IndexStatus] = (records.progress(on.id), indexes.info(on)).mapN { (now, info) =>
    IndexStatus(
      on.id, on.state, on.paused, on.stateSince, now.done, now.waiting, now.failed, now.withoutText, now.oldestWaitingSince,
      now.failures.map(IndexFailure.apply), info
    )
  }

  /** What [[start]] would do and send, and where. */
  def estimate: IO[RebuildEstimate] =
    for {
      model <- configured
      chunking = indexes.chunking
      size <- records.rebuildSize(chunking, EmbeddingBatching.default.maxInputs)
      (missing, examples) <- records.withoutText
      destination <- indexes.destination(model)
    } yield RebuildEstimate(
      indexes.configured.provider, indexes.address(model), destination, model.model, indexes.configured.dimensions,
      chunking.strategy, chunking.size, chunking.overlap,
      size.documents, size.characters, size.chunks, size.calls, missing, examples
    )

  private def configured = IO.fromEither(indexes.usable.left.map(reason => InvalidRequestError(s"The configured embedding model cannot be used: $reason")))

  /**
   * Create an index with the configured settings, which is then filled.
   *
   * The provider, address, destination and model are those of the [[estimate]] that was confirmed, if given: it can come from a server with another
   * configuration.
   *
   * @param acceptMissing whether it may be without the documents whose text is not stored
   */
  def start(
    acceptMissing: Boolean, embeddingProvider: Option[String] = None, address: Option[String] = None, embeddingModel: Option[String] = None,
    destination: Option[String] = None
  ): IO[IndexStatus] =
    for {
      model <- configured
      here = (indexes.configured.provider, indexes.address(model), model.model)
      _ <- IO.raiseWhen(embeddingProvider.exists(_ != here._1) || address.exists(_ != here._2) || embeddingModel.exists(_ != here._3))(ConflictError(
        s"This differs from the estimate: this server would send the documents to ${here._1} at ${here._2}, for the model ${here._3}. " +
          "Nothing was started. Check that all servers have the same configuration, and estimate again"
      ))
      current <- indexes.destination(model)
      _ <- IO.raiseWhen(destination.exists(_ != current))(ConflictError(
        s"This differs from the estimate: this server would send the documents to another URL at ${here._2}. " +
          "Nothing was started. Check that all servers have the same configuration, and estimate again"
      ))
      _ <- records.all.flatMap(all => IO.raiseWhen(all.exists(_.state == IndexRecord.Building))(IndexRebuild.AlreadyBuilding))
      (missing, examples) <- records.withoutText
      _ <- IO.raiseWhen(missing > 0 && !acceptMissing)(ConflictError(
        s"$missing documents have no stored text, so the new index would be without them: ${examples.mkString(", ")}${if (missing > examples.size) ", ..." else ""}. " +
          "Send them again first, or start with \"acceptMissingDocuments\": true"
      ))
      id <- records.nextId
      base <- pipelines.active.map(_.vectors)
      // Short enough for the names of the table's indexes
      vectors = s"${base.replaceAll("_[0-9]+$", "").take(30)}_$id"
      _ <- records.tableExists(vectors).flatMap(IO.raiseWhen(_)(ConflictError(s"There is a table '$vectors' already, which is not an index of this server. Try again")))
      create = blockingResult(pipelines.searchIndex(id, vectors).initializeSchema()) *>
        VectorIndex.ensure(dataSource, vectors, indexes.configured.dimensions) *>
        records.start(id, vectors, indexes.configured, indexes.chunking).flatMap(IO.raiseUnless(_)(IndexRebuild.AlreadyBuilding))
      _ <- create.onError { case _ => records.dropTable(vectors).handleError(e => logger.warn(s"Table '$vectors' is left over: ${e.getMessage}")) }
      _ <- IO(logger.info(s"Rebuilding the index with ${indexes.configured}, in '$vectors'"))
      started <- require(id).flatMap(status)
    } yield started

  private def require(id: Int): IO[IndexRecord] = records.get(id).flatMap(IO.fromOption(_)(NotFoundError(s"There is no index $id")))

  /** Pause filling the index that is being built, or go on. */
  def pause(id: Int, paused: Boolean): IO[IndexStatus] =
    require(id) *> records.pause(id, paused).flatMap(IO.raiseUnless(_)(ConflictError(s"Index $id is not being built"))) *> require(id).flatMap(status)

  /** Search this index from now on, one that is being built or was active before. */
  def activate(id: Int, evenIfIncomplete: Boolean): IO[IndexStatus] =
    for {
      on <- require(id)
      _ <- IO.raiseWhen(on.isActive)(ConflictError(s"Index $id is active already"))
      waiting <- records.activate(id, evenIfIncomplete)
      _ <- waiting.traverse_(count => records.progress(id).flatMap(now => IO.raiseError(ConflictError(
        s"$count documents are not up to date in index $id" +
          (if (now.failures.isEmpty) "" else now.failures.map { case (document, error) => s"$document ($error)" }.mkString(". These failed: ", ", ", "")) +
          ". Wait for them, or switch anyway with \"evenIfIncomplete\": true"
      ))))
      now <- require(id).flatMap(status)
      _ <- IO(logger.info(s"Index $id is active now, by an administrator"))
    } yield now

  /**
   * Make the index `on`, which has nothing due, the active one, unless a document still waits, such as one that the provider refuses.
   *
   * @return whether it is active now
   */
  def finish(on: IndexRecord): IO[Boolean] = records.progress(on.id).flatMap { now =>
    if (now.waiting > 0) IO.pure(false)
    else records.activate(on.id, evenIfBehind = false, automatic = true) *> records.get(on.id).map(_.exists(_.isActive))
      .flatTap(IO.whenA(_)(IO(logger.info(s"The index is rebuilt: index ${on.id} is active now. The one before is kept up to date until it is removed"))))
  }

  /** Try documents that failed in this index again now: `documentId`, or all. */
  def retry(id: Int, documentId: Option[String]): IO[IndexStatus] =
    for {
      on <- require(id)
      count <- records.retry(id, documentId)
      _ <- IO.raiseWhen(documentId.isDefined && count == 0)(ConflictError(s"The document is not one that failed in index $id, or is being indexed now"))
      now <- status(on)
    } yield now

  /** Remove an index: stop building it, or give up the way back. */
  def remove(id: Int): IO[Unit] =
    for {
      on <- require(id)
      removed <- records.remove(on)
      _ <- IO.raiseUnless(removed)(ConflictError(s"Index $id is active, or was until a minute ago, or is busy at this moment. Try again in a minute"))
      _ <- IO(logger.info(s"Removed index $id, which was ${on.state}, and its table '${on.vectors}'"))
    } yield ()
}

object IndexRebuild {
  private val AlreadyBuilding = ConflictError("An index is being built already. Cancel it first (DELETE /api/v1/index/{id})")

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[IndexRebuild])
}
