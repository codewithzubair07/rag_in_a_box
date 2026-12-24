package org.llm4s.ragbox.config

import com.typesafe.config.{ConfigFactory, ConfigResolveOptions}
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.model.ModelRegistryService
import org.llm4s.ragbox.ConfigLoader
import org.llm4s.ragbox.service.Llm4sPipeline
import org.llm4s.ragbox.testkit.TestFixtures
import org.llm4s.security.Secret
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters._

/** The answer LLM's workload identity settings, `LLM_AUTH_*`. */
class LlmAuthConfigSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = ModelRegistryService.default().fold(e => fail(e.message), identity)
  private val registry = ProviderRegistry.default

  /** application.conf with only `env` as the environment. */
  private def load(env: (String, String)*): AppConfig =
    ConfigLoader.parseConfig(
      ConfigFactory.parseResources("application.conf")
        .withFallback(ConfigFactory.parseMap(env.toMap.asJava))
        .resolve(ConfigResolveOptions.noSystem())
    ).copy(apiKeys = ApiKeysConfig.of("openai" -> Some(Secret("embedding-key"))))

  private val databricks = Map(
    "LLM_MODEL" -> "openai-compatible/llama",
    "LLM_BASE_URL" -> "https://ws.example/serving-endpoints",
    "LLM_AUTH_IDENTITY_TOKEN_FILE" -> "/no/such/token",
    "LLM_AUTH_TOKEN_URL" -> "https://ws.example/oidc/v1/token"
  )

  private def errors(env: Map[String, String], change: AppConfig => AppConfig = identity): List[String] =
    Llm4sPipeline.llmAuthErrors(change(load(env.toSeq*)), registry)

  "LLM_AUTH_*" should "bind every auth key of every registered provider" in {
    val keys = LLMConfig.TokenFileKey +: registry.ids.flatMap(id => registry.resolve(registry.canonicalId(id)).toOption)
      .flatMap(_.configSpec.authExtras.map(_.name)).distinct
    keys should contain allOf ("tokenUrl", "identityProviderId", "federationRuleId")
    load(keys.map(key => LLMConfig.authEnvVar(key) -> s"v-$key")*).llm.auth shouldBe keys.map(key => key -> s"v-$key").toMap
  }

  it should "be optional" in {
    load("LLM_AUTH_TOKEN_URL" -> " ").llm.auth shouldBe empty
    errors(Map.empty) shouldBe Nil
  }

  it should "need no API key, and accept a token file that is not there yet" in {
    errors(databricks) shouldBe Nil
    errors(databricks ++ Map("LLM_AUTH_CLIENT_ID" -> "id", "LLM_AUTH_SCOPE" -> "all-apis", "LLM_AUTH_AUDIENCE" -> "aud")) shouldBe Nil
    val file = "LLM_AUTH_IDENTITY_TOKEN_FILE" -> "/no/such/token"
    errors(Map("LLM_MODEL" -> "anthropic/claude-sonnet-4-5", file,
      "LLM_AUTH_FEDERATION_RULE_ID" -> "fdrl_1", "LLM_AUTH_ORGANIZATION_ID" -> "org")) shouldBe Nil
    // OPENAI_API_KEY is the embeddings' here, so it does not conflict
    errors(Map("LLM_MODEL" -> "openai/gpt-4o", file,
      "LLM_AUTH_IDENTITY_PROVIDER_ID" -> "idp", "LLM_AUTH_SERVICE_ACCOUNT_ID" -> "sa")) shouldBe Nil
  }

  it should "be refused with the name of the setting that is missing or wrong" in {
    def only(env: Map[String, String], change: AppConfig => AppConfig = identity): String = {
      val found = errors(env, change)
      withClue(found)(found should have size 1)
      found.head should not include "llm4s.providers"
      found.head
    }
    databricks.keySet.excl("LLM_MODEL").foreach(name => only(databricks - name) should include(name))
    only(databricks + ("LLM_AUTH_TOKEN_URL" -> "http://ws.example/token")) should (include("LLM_AUTH_TOKEN_URL") and include("https"))
    only(databricks + ("LLM_BASE_URL" -> "http://ws.example")) should (include("LLM_BASE_URL") and include("https"))
    only(databricks + ("LLM_AUTH_WORKSPACE_ID" -> "w")) should include("LLM_AUTH_WORKSPACE_ID")
    only(databricks + ("LLM_MODEL" -> "ollama/llama3.1")) should (include("LLM_AUTH_") and include("ollama"))
    only(databricks, c => c.copy(apiKeys = c.apiKeys.withKey("openai-compatible", Secret("static-key")))) should
      (include("OPENAI_COMPATIBLE_API_KEY") and include("LLM_AUTH_IDENTITY_TOKEN_FILE") and not include "static-key")
    // Loopback needs no https
    errors(databricks ++ Map("LLM_BASE_URL" -> "http://localhost:1/v1", "LLM_AUTH_TOKEN_URL" -> "http://127.0.0.1:1/token")) shouldBe Nil
  }
}
