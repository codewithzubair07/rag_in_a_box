package org.llm4s.ragbox.config

import com.typesafe.config.ConfigFactory
import org.llm4s.ragbox.ConfigLoader
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters._

class ServerRoleConfigSpec extends AnyFlatSpec with Matchers {

  /** The role from application.conf with SERVER_ROLE set to `value`. */
  private def role(value: Option[String]): ServerRole = {
    val env = ConfigFactory.parseMap(value.map("SERVER_ROLE" -> _).toMap.asJava)
    ConfigLoader.parseConfig(ConfigFactory.parseResources("application.conf").withFallback(env).resolve()).server.role
  }

  "SERVER_ROLE" should "be all unless set" in {
    role(None) shouldBe ServerRole.All
    role(Some("")) shouldBe ServerRole.All
    role(Some("all")) shouldBe ServerRole.All
    role(Some("api")) shouldBe ServerRole.Api
    role(Some(" Worker ")) shouldBe ServerRole.Worker
  }

  it should "be refused if it is not known" in {
    the[IllegalArgumentException] thrownBy role(Some("workers")) should have message
      "Unknown server role (SERVER_ROLE): workers. Use: api, worker, or all"
  }
}
