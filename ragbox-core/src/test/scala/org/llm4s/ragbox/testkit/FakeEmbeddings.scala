package org.llm4s.ragbox.testkit

import org.llm4s.error.{ConfigurationError, EmbeddingError, LLMError}
import org.llm4s.llmconnect.config.EmbeddingProviderConfig
import org.llm4s.llmconnect.model.{EmbeddingRequest, EmbeddingResponse, EmbeddingUsage}
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.llmconnect.spi.{EmbeddingBuildContext, EmbeddingConfigContext, EmbeddingConfigSpec, EmbeddingProviderDescriptor, EmbeddingProviderSection, ProviderRegistry}
import org.llm4s.types.ProviderModelTypes.{BaseUrl, ModelName, ProviderId}
import org.llm4s.types.Result

import java.util.concurrent.atomic.AtomicInteger

/**
 * A deterministic, in-process embedding provider for tests: no network, no API key.
 *
 * Text is embedded with the hashing trick - each lower-cased word adds 1 to component
 * `hash(word) mod dimensions`, and the vector is L2-normalised - so cosine similarity tracks how
 * many words two texts share. A query that repeats a document's distinctive words ranks that
 * document first, which lets retrieval tests assert *which* document came back.
 *
 * Use [[registry]] as the `ProviderRegistry` of a `RAGService`. It registers the provider as
 * `openai`, the id ragbox's configuration accepts, so no other code changes. Each instance
 * counts the texts it embedded, so a test can check that nothing was re-embedded.
 *
 * Besides [[FakeEmbeddings.Model]] it has [[FakeEmbeddings.OtherModel]], whose vectors are as long but mean something else, and
 * [[FakeEmbeddings.LongModel]]. The same models are also there as provider `keyed`, which needs an API key.
 *
 * @param failFirstBuilds how many times building the provider fails before it succeeds, to
 *                        simulate an embedding provider that is unavailable at startup
 */
final class FakeEmbeddings(failFirstBuilds: Int = 0) {
  import FakeEmbeddings._

  private val embedded = new AtomicInteger(0)
  private val remainingBuildFailures = new AtomicInteger(failFirstBuilds)

  /** While true every embedding call fails, as when the provider is down or rate limiting. */
  @volatile var failing: Boolean = false

  /** While set, an embedding call with a text it matches fails, and others succeed. */
  @volatile var failingOn: String => Boolean = _ => false

  /** While true for a model, every embedding call for it fails. */
  @volatile var failingModel: String => Boolean = _ => false

  /** The HTTP status failing calls report; None as when the provider is not reached. */
  @volatile var failingStatus: Option[String] = None

  /** What failing calls answer instead of the [[failingStatus]], such as a rate limit with the delay the provider asks for. */
  @volatile var failingWith: Option[LLMError] = None

  /** Where texts were sent, as provider id and base URL. */
  val sentTo: scala.collection.concurrent.TrieMap[(String, String), Unit] = scala.collection.concurrent.TrieMap.empty

  /** Number of texts this instance has embedded. */
  def embeddedCount: Int = embedded.get()

  private final class Provider(config: EmbeddingProviderConfig) extends EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = if (failing || failingModel(request.model.name.asString) || request.input.exists(failingOn)) {
      Left(failingWith.getOrElse(EmbeddingError(failingStatus, "fake embedding provider down", Descriptor.id)))
    } else {
      embedded.addAndGet(request.input.size)
      sentTo.update((config.providerId.asString, config.baseUrl.asUrl), ())
      // Reports token usage as a real provider does, so llm4s traces the call (with its duration)
      val tokens = request.input.map(_.split("\\s+").count(_.nonEmpty)).sum
      Right(EmbeddingResponse(
        embeddings = request.input.map(vectorFor(_, request.model.name.asString)),
        dim = Some(dimensionsOf(request.model.name.asString)),
        usage = Some(EmbeddingUsage(promptTokens = tokens, totalTokens = tokens))
      ))
    }
  }

  private object Descriptor extends Descriptor("openai", needsKey = false)

  private class Descriptor(name: String, needsKey: Boolean) extends EmbeddingProviderDescriptor {
    override val id: ProviderId = ProviderId(name)
    override val configSpec: EmbeddingConfigSpec = EmbeddingConfigSpec(requiresApiKey = needsKey)
    override val modelDimensions: Map[ModelName, Int] = Seq(Model, OtherModel, LongModel, OtherModel2, LongModel2)
      .map(model => ModelName(model) -> FakeEmbeddings.dimensionsOf(model)).toMap

    override def buildConfig(
      section: EmbeddingProviderSection,
      context: EmbeddingConfigContext
    ): Result[EmbeddingProviderConfig] =
      if (needsKey && section.apiKey.isEmpty) Left(ConfigurationError(s"$name needs an API key"))
      else Right(EmbeddingProviderConfig(id, section.baseUrl.getOrElse(BaseUrl(DefaultUrl)), context.modelOverride.getOrElse(ModelName(Model))))

    override def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
      if (remainingBuildFailures.getAndDecrement() > 0) Left(ConfigurationError("fake embedding provider unavailable"))
      else Right(new Provider(config))
  }

  /** A provider registry whose only embedding providers are these, registered as `openai` and `keyed`. */
  val registry: ProviderRegistry = ProviderRegistry.ofEmbeddings(Descriptor, new Descriptor("keyed", needsKey = true))
}

object FakeEmbeddings {

  val DefaultUrl: String = "http://fake-embeddings.invalid"

  val Model: String = "fake-embedding"
  val Dimensions: Int = 64

  val OtherModel: String = "other-embedding"
  val LongModel: String = "long-embedding"
  val LongDimensions: Int = 128

  /** The same for another suite that runs at the same time, so that a test which counts log messages does not count that one's. */
  val OtherModel2: String = "second-other-model"
  val LongModel2: String = "second-long-model"

  private def dimensionsOf(model: String): Int = if (model == LongModel || model == LongModel2) LongDimensions else Dimensions

  def apply(failFirstBuilds: Int = 0): FakeEmbeddings = new FakeEmbeddings(failFirstBuilds)

  def vectorFor(text: String, model: String = Model): Seq[Double] = {
    val counts = Array.fill(dimensionsOf(model))(0.0)
    val salt = if (model == OtherModel || model == OtherModel2) model else ""
    text.toLowerCase.split("[^a-z0-9]+").filter(_.nonEmpty).foreach { word =>
      counts(Math.floorMod((salt + word).hashCode, counts.length)) += 1.0
    }
    val norm = math.sqrt(counts.map(c => c * c).sum)
    // An empty text still needs a non-zero vector for cosine distance
    if (norm == 0.0) counts.indices.map(i => if (i == 0) 1.0 else 0.0)
    else counts.toSeq.map(_ / norm)
  }
}
