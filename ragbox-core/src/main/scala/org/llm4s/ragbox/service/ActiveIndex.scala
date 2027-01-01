package org.llm4s.ragbox.service

import cats.effect.IO
import cats.syntax.all._
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.ragbox.config.{ApiKeysConfig, AppConfig, ChunkingSettings, EmbeddingConfig, RuntimeSettings}
import org.llm4s.ragbox.model.IndexInfo
import org.llm4s.ragbox.registry.{IndexEmbedding, IndexRecord, PgIndexRegistry}

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import scala.util.Try

/**
 * The settings of the search indexes, and how they compare with the configured ones (issue #183).
 *
 * '''The embedding model is the index's''', whatever is configured, for questions and for documents: vectors of two
 * models in one index would be compared, and mean nothing to each other. The configured model is used from the
 * next start at which the index has no vectors. If its provider is another one than configured, it is called at the address
 * recorded with the index, never at a guessed one. The record is read from the database
 * for each use, as another server may have started with other settings while the index was empty, or switched to another
 * index ([[IndexRebuild]]).
 *
 * '''The chunking''' only makes an index outdated: new documents get the current one.
 */
final class ActiveIndex(config: AppConfig, providerRegistry: ProviderRegistry, settings: RuntimeSettings, val records: PgIndexRegistry) {
  import ActiveIndex.logger

  val configured: IndexEmbedding = IndexEmbedding(
    providerRegistry.canonicalEmbeddingId(config.embedding.providerId).asString, config.embedding.model,
    Llm4sPipeline.embeddingDimensions(config, providerRegistry),
    config.embedding.baseUrl.filter(ActiveIndex.isPlain), config.embedding.baseUrl.forall(ActiveIndex.isPlain)
  )

  private def isConfiguredProvider(used: IndexEmbedding): Boolean = used.provider == configured.provider

  /** The current default chunking. */
  def chunking: ChunkingSettings = {
    val now = settings.current
    ChunkingSettings(now.chunkingStrategy, now.chunkSize, now.chunkOverlap)
  }

  /**
   * At startup: an index without vectors takes the configured settings, and one from before they were recorded is taken
   * to be built with them, unless no vector is as long as the configured model's.
   *
   * @return the length of the vectors, if known
   */
  def open(documentLock: DocumentLock): IO[Option[Int]] =
    for {
      before <- records.active
      empty <- records.isEmpty(before)
      // This excludes writes of vectors; embeddings already in progress check the model before writing
      _ <- IO.whenA(empty && !(before.embedding.contains(configured) && before.chunking.contains(chunking)))(
        documentLock.withAllLocked(records.follow(before, configured, chunking))
      )
      opened <- records.active
      _ <- IO.whenA(opened.embedding.isEmpty)(adopt(opened))
      all <- records.all
      _ <- IO.whenA(all.flatMap(_.embedding).exists(e =>
        isConfiguredProvider(e) && (e.baseUrl, e.baseUrlUsable) != (configured.baseUrl, configured.baseUrlUsable)
      ))(records.moved(configured) *> IO(logger.info(s"The address of the index's embedding provider '${configured.provider}' changed; it is recorded")))
      record <- records.active
      _ <- IO(logger.info(s"Search index in '${record.vectors}': embedding model ${record.embedding.fold("unknown")(_.toString)}"))
      _ <- report
    } yield record.embedding.flatMap(_.dimensions)

  private def adopt(index: IndexRecord): IO[Unit] = records.vectorLengths(index).flatMap { lengths =>
    val length = configured.dimensions.orElse(lengths.maxByOption(_._2).map(_._1))
    val others = lengths.removedAll(length)
    IO.whenA(length.exists(lengths.contains))(
      records.adopt(index, configured.copy(dimensions = length), chunking) *>
        IO(logger.info(s"The index was built before its settings were recorded. It is now taken to be built with the configured ones: $configured")) *>
        IO.whenA(others.nonEmpty)(IO(logger.warn(
          s"${others.values.sum} chunks have vectors of another length (${others.keys.toSeq.sorted.mkString(", ")}), so of another embedding model. " +
            "Searches find them by keywords only: rebuild the index (POST /api/v1/index/rebuild)"
        )))
    )
  }

  /** The model to embed questions and documents with, or why there is none. Its `dimensions` are those of the index. */
  def embedding(record: IndexRecord): Either[String, EmbeddingConfig] = record.embedding match {
    case None => Left(s"it is not known which embedding model the index was built with, as no vector is as long as those of $configured")
    case Some(used) if used.matches(configured) =>
      Right(config.embedding.copy(dimensions = used.dimensions.orElse(configured.dimensions)))
    case Some(used) if !isConfiguredProvider(used) && !used.baseUrlUsable =>
      Left(s"the index needs $used, whose provider is not configured any more, and it is not called: its address had a login, a query or a " +
        "fragment and so was not recorded, or an administrator stopped its use")
    case Some(used) =>
      // The configured URL is the configured provider's: another one must not get its texts and key
      val embedding = EmbeddingConfig(used.provider, used.model, used.dimensions, if (isConfiguredProvider(used)) config.embedding.baseUrl else used.baseUrl)
      Llm4sPipeline.embeddingProviderConfig(config.copy(embedding = embedding), providerRegistry)(used.provider).bimap(
        error => s"the index needs $used, which cannot be used (${error.message}). If its key was removed, set ${ApiKeysConfig.envVarFor(used.provider)} again",
        _ => embedding
      )
  }

  /** The configured model, or why it cannot be used. */
  def usable: Either[String, EmbeddingConfig] = resolved(config.embedding, config.apiKeys).bimap(_.message, _ => config.embedding)

  /** Before a document is written: if it is the first one, the index has the current chunking. */
  def followChunking(record: IndexRecord): IO[Unit] = records.followChunking(record, chunking)

  /** The active index. */
  def info: IO[IndexInfo] = records.all.flatMap { all =>
    all.find(_.isActive).traverse(info).map(_.get).map { active =>
      // Only of one with another model, as only that sends the texts of documents anywhere else
      val retired = all.filter(on => on.state == IndexRecord.Retired && !on.embedding.exists(isConfiguredProvider)).flatMap(on =>
        embedding(on).toOption.map(used => s"The retired index ${on.id} is kept up to date until it is removed, so new documents are STILL SENT to " +
          s"${used.provider} at ${address(used)}. To stop that, remove it (DELETE /api/v1/index/${on.id})"))
      active.copy(warnings = active.warnings ++ retired)
    }
  }

  def info(record: IndexRecord): IO[IndexInfo] = records.isEmpty(record).map { empty =>
    val otherEmbedding = Option.unless(record.embedding.exists(_.matches(configured))) {
      val used = record.embedding.fold("an unknown embedding model")(_.toString)
      s"The index was built with $used, not with the configured $configured, which is not used until the index is rebuilt. " +
        embedding(record).fold(
          reason => s"Searches use keywords only, and new documents wait: $reason. ",
          stillUsed => if (record.embedding.forall(isConfiguredProvider)) "Questions and new documents are embedded with the index's model. " else stillSent(stillUsed)
        ) + "Configure the index's model again, or rebuild the index (GET /api/v1/index/estimate, then POST /api/v1/index/rebuild)"
    }
    val otherChunking = record.chunking.filter(_ != chunking && !empty).map { used =>
      def show(c: ChunkingSettings) = s"${c.strategy}, size ${c.size}, overlap ${c.overlap}"
      s"The index was built with other default chunking (${show(used)}) than the current one (${show(chunking)}). " +
        "Documents indexed before the change keep their chunks until they are written again, or the index is rebuilt (POST /api/v1/index/rebuild)"
    }
    IndexInfo(
      id = record.id,
      embeddingProvider = record.embedding.map(_.provider),
      embeddingModel = record.embedding.map(_.model),
      embeddingDimensions = record.embedding.flatMap(_.dimensions),
      embeddingBaseUrl = record.embedding.flatMap(_.baseUrl),
      embeddingBaseUrlUsable = record.embedding.forall(_.baseUrlUsable),
      chunkingStrategy = record.chunking.map(_.strategy),
      chunkSize = record.chunking.map(_.size),
      chunkOverlap = record.chunking.map(_.overlap),
      createdAt = record.createdAt,
      embeddingMatches = otherEmbedding.isEmpty,
      chunkingMatches = otherChunking.isEmpty,
      warnings = (otherEmbedding ++ otherChunking).toSeq
    )
  }

  /** Where the texts to embed are sent: only the host, if the rest can be secret. */
  def address(used: EmbeddingConfig): String = resolved(used, config.apiKeys).toOption.map(_.baseUrl.asUrl).flatMap { url =>
    if (ActiveIndex.isPlain(url)) Some(url)
    else Try(new URI(url)).toOption.filter(_.getHost != null).map(u => s"${u.getScheme}://${u.getHost}${if (u.getPort < 0) "" else s":${u.getPort}"}")
  }.getOrElse("an unknown address")

  /** Names the whole URL that texts are sent to, secrets included, without revealing it: an HMAC with the database's key. */
  def destination(used: EmbeddingConfig): IO[String] = records.destinationKey.flatMap(key => IO.fromEither(
    resolved(used, config.apiKeys).bimap(error => new IllegalStateException(error.message), provider => {
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(new SecretKeySpec(key.getBytes(UTF_8), "HmacSHA256"))
      HexFormat.of.formatHex(mac.doFinal(provider.baseUrl.asUrl.getBytes(UTF_8)))
    })
  ))

  private def resolved(used: EmbeddingConfig, apiKeys: ApiKeysConfig) =
    Llm4sPipeline.embeddingProviderConfig(config.copy(embedding = used, apiKeys = apiKeys), providerRegistry)(used.provider)

  /** Said about a provider that is not configured any more but still gets texts: where they go, and how to stop that. */
  private def stillSent(used: EmbeddingConfig): String = {
    val removeKey = if (resolved(used, ApiKeysConfig()).isLeft) s"remove ${ApiKeysConfig.envVarFor(used.provider)} and restart, or " else ""
    s"Questions and new documents are STILL SENT to ${used.provider} at ${address(used)}. To stop that at once, ${removeKey}run in the database: " +
      s"${ActiveIndex.StopOldProvider}. Searches then use keywords only, and new documents wait. "
  }

  private val reported = new AtomicReference[Seq[String]](Nil)

  /** Log what does not match, once. */
  def report: IO[Unit] = info.flatMap { now =>
    IO(reported.getAndSet(now.warnings)).flatMap(before => IO(now.warnings.filterNot(before.contains).foreach(logger.warn(_))))
  }
}

object ActiveIndex {

  /** Nothing can be embedded for the index; the message says why, and has no text of a document. */
  final class EmbeddingUnavailable(message: String) extends RuntimeException(message)

  /** SQL: do not call the index's embedding provider while another one is configured. Every server follows it at its next use. */
  val StopOldProvider: String = "UPDATE search_indexes SET embedding_base_url_usable = false"

  /** Whether `url` is only a scheme, host, port and path. A login, query or fragment can be a secret, so such a URL is not recorded. */
  private def isPlain(url: String): Boolean = !url.exists("@?#".contains(_))

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[ActiveIndex])
}
