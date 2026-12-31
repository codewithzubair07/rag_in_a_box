package org.llm4s.ragbox.config

import org.llm4s.ragbox.testkit.TestFixtures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class DatabasePoolConfigSpec extends AnyFlatSpec with Matchers {

  private def errors(poolSize: Int, migrateOnStart: Boolean): List[String] = {
    val database = TestFixtures.testAppConfig.database.copy(poolSize = poolSize, migrateOnStart = migrateOnStart)
    TestFixtures.testAppConfig.copy(database = database).validate().filter(_.contains("DB_POOL_SIZE"))
  }

  "DB_POOL_SIZE" should "be rejected at 1 when migrations run at startup" in {
    val found = errors(1, migrateOnStart = true)
    found should have size 1
    found.head should (include("at least 2") and include("--migrate-only") and include("DB_MIGRATE_ON_START=false"))
  }

  it should "be accepted at 1 when migrations run separately" in {
    errors(1, migrateOnStart = false) shouldBe empty
  }

  it should "be accepted at 2 when migrations run at startup" in {
    errors(2, migrateOnStart = true) shouldBe empty
  }

  it should "be rejected below 1, with or without migrations at startup" in {
    for {
      size <- List(0, -1)
      migrate <- List(true, false)
    } errors(size, migrate) shouldBe List(s"DB_POOL_SIZE must be at least 1 (got $size)")
  }

  it should "be accepted by default" in {
    errors(DatabaseConfig.DefaultPoolSize, migrateOnStart = true) shouldBe empty
  }
}
