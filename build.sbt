import sbt._

val llm4sVersion = "1.1.0"
val logbackVersion = "1.6.10"

def isLicenseOrNotice(name: String): Boolean = {
  val lower = name.toLowerCase
  lower.contains("license") || lower.contains("notice") || lower.startsWith("dependencies") ||
  lower.endsWith(".txt") || lower.endsWith(".md")
}

// Code coverage settings (ThisBuild scope for scoverage)
ThisBuild / coverageEnabled := false
// Just below the measured total (see codecov.yml), so coverage cannot silently regress; raise it
// as coverage grows
ThisBuild / coverageMinimumStmtTotal := 83  // measured: 84.39% (#48)
ThisBuild / coverageFailOnMinimum := true   // Fail build if below minimum
ThisBuild / coverageHighlighting := true
// Regexes on fully qualified class names. Only startup code that no test can run is excluded:
// Main (process entry point, signal handling) and the generated BuildInfo. RagboxServer's and
// RagboxApp's wiring is measured - the full-stack specs build the real app with it.
ThisBuild / coverageExcludedPackages := "<empty>;org\\.llm4s\\.ragbox\\.Main.*;org\\.llm4s\\.ragbox\\.BuildInfo.*"

ThisBuild / organization := "org.llm4s"
ThisBuild / scalaVersion := "3.9.0"
// The version is derived from git tags by sbt-dynver (tag v0.2.0 -> 0.2.0). A build without git
// metadata (the Docker image build: .git is not in the context) gets it from RAGBOX_VERSION, which
// the release workflow passes as a build argument
ThisBuild / version ~= (dynver => sys.env.get("RAGBOX_VERSION").map(_.trim).filter(_.nonEmpty).getOrElse(dynver))

// For the POMs of the published modules
ThisBuild / homepage := Some(url("https://github.com/llm4s/rag_in_a_box"))
ThisBuild / licenses := Seq("MIT" -> url("https://github.com/llm4s/rag_in_a_box/blob/main/LICENSE"))
ThisBuild / scmInfo := Some(ScmInfo(url("https://github.com/llm4s/rag_in_a_box"), "scm:git:https://github.com/llm4s/rag_in_a_box.git"))
ThisBuild / organizationName := "LLM4S"
ThisBuild / organizationHomepage := Some(url("https://github.com/llm4s"))
// Maven Central asks for one; the organisation, so that no person is named
ThisBuild / developers := List(Developer("llm4s", "LLM4S", "", url("https://github.com/llm4s")))

val commonSettings = Seq(
  // Compiler options for Scala 3
  scalacOptions ++= Seq(
    "-deprecation",
    "-encoding", "UTF-8",
    "-feature",
    "-unchecked"
  )
)

// Security fixes for libraries that others bring in (#120). They are dependencies and not
// dependencyOverrides, which are not in a POM: a program that uses the published modules would get the
// old versions. Drop an entry once the library named here asks for at least that version itself.
val coreSecurityFixes = Seq(
  // llm4s-rag
  "org.postgresql" % "postgresql" % "42.7.15",
  "org.jsoup" % "jsoup" % "1.24.1",
  // llm4s-rag, through Apache POI
  "org.apache.logging.log4j" % "log4j-api" % "2.26.1",
  // llm4s-rag, through the AWS SDK (apache5-client)
  "org.apache.httpcomponents.client5" % "httpclient5" % "5.7",
  "org.apache.httpcomponents.core5" % "httpcore5" % "5.5.1",
  "org.apache.httpcomponents.core5" % "httpcore5-h2" % "5.5.1"
) ++ Seq( // llm4s-rag, through the AWS SDK (netty-nio-client)
  "buffer", "codec", "codec-http", "codec-http2", "common", "handler", "resolver", "transport",
  "transport-classes-epoll", "transport-native-unix-common"
).map(module => "io.netty" % s"netty-$module" % "4.1.138.Final")
val serverSecurityFixes = Seq(
  // logstash-logback-encoder
  "tools.jackson.core" % "jackson-core" % "3.3.1",
  "tools.jackson.core" % "jackson-databind" % "3.3.1"
)

// The LLM / embedding providers ragbox can be configured with
val providers = Seq("openai", "openai-compatible", "anthropic", "voyage", "ollama")
  .map(provider => "org.llm4s" %% s"llm4s-$provider" % llm4sVersion)

lazy val root = (project in file("."))
  .aggregate(api, core, server)
  .disablePlugins(AssemblyPlugin, RevolverPlugin)
  .settings(
    name := "rag-in-a-box",
    publish / skip := true,
    // `sbt run` starts the server
    Compile / run := (server / Compile / run).evaluated
  )

// The extension points: what others implement. Nothing of ragbox's internals
lazy val api = (project in file("ragbox-api"))
  .disablePlugins(AssemblyPlugin, RevolverPlugin)
  .settings(commonSettings)
  .settings(
    name := "ragbox-api",
    description := "Extension points of RAG in a Box",
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect" % "3.7.1",
      // An extension's settings
      "com.typesafe" % "config" % "1.4.10"
    )
  )

// Documents, indexing, search, ingestion, users and permissions. No HTTP: CoreClasspathSpec checks that
// http4s stays off its classpath
lazy val core = (project in file("ragbox-core"))
  .dependsOn(api)
  .enablePlugins(BuildInfoPlugin)
  .disablePlugins(AssemblyPlugin, RevolverPlugin)
  .settings(commonSettings)
  .settings(
    name := "ragbox-core",
    description := "Documents, indexing, search, ingestion, users and permissions of RAG in a Box, without HTTP",

    // org.llm4s.ragbox.BuildInfo.version: the version reported by /health and /metrics
    buildInfoKeys := Seq[BuildInfoKey]("name" -> "rag-in-a-box", version),
    buildInfoPackage := "org.llm4s.ragbox",

    libraryDependencies ++= Seq(
      // LLM4s - RAG framework
      "org.llm4s" %% "llm4s-rag" % llm4sVersion,
      // Prometheus metrics of the model calls, and the Prometheus client for ragbox's own
      "org.llm4s" %% "llm4s-observability-prometheus" % llm4sVersion,

      // Streamed answers, and the addresses of trusted proxies in the configuration. The versions http4s asks for
      "co.fs2" %% "fs2-core" % "3.15.0",
      "com.comcast" %% "ip4s-core" % "3.8.0",

      // JSON
      "io.circe" %% "circe-core" % "0.14.17",
      "io.circe" %% "circe-generic" % "0.14.17",
      "io.circe" %% "circe-parser" % "0.14.17",

      // Logging: the API only, the server brings the backend
      "org.typelevel" %% "log4cats-slf4j" % "2.8.0",

      // Database connection pooling
      "com.zaxxer" % "HikariCP" % "7.1.0",

      // Schema migrations (src/main/resources/db/migration), applied at startup
      "org.flywaydb" % "flyway-core" % "13.15.0",
      "org.flywaydb" % "flyway-database-postgresql" % "13.15.0",

      // Cron expressions for the ingestion schedule (UNIX cron semantics, Sunday = 0)
      "com.cronutils" % "cron-utils" % "9.2.1",

      // Testing (the server's tests get these too)
      "ch.qos.logback" % "logback-classic" % logbackVersion % Test,
      "org.scalatest" %% "scalatest" % "3.2.20" % Test,
      "org.typelevel" %% "cats-effect-testing-scalatest" % "1.8.0" % Test,
      // TestControl: a virtual clock for the ingestion scheduler tests
      "org.typelevel" %% "cats-effect-testkit" % "3.7.1" % Test,
      // Testcontainers for Docker-based integration tests
      "com.dimafeng" %% "testcontainers-scala-scalatest" % "0.44.1" % Test,
      "org.testcontainers" % "testcontainers" % "2.0.5" % Test
    ) ++ coreSecurityFixes ++ providers.map(_ % Test)
  )

// HTTP, the admin UI, configuration loading, logging and the default program. The fat jar and the
// image are built from it
lazy val server = (project in file("ragbox-server"))
  .dependsOn(core % "compile->compile;test->test")
  .settings(commonSettings)
  .settings(
    name := "ragbox-server",
    description := "The RAG in a Box server, to run as it is or from your own main",

    libraryDependencies ++= providers ++ serverSecurityFixes ++ Seq(
      // HTTP server
      "org.http4s" %% "http4s-ember-server" % "0.23.39",
      "org.http4s" %% "http4s-ember-client" % "0.23.39",
      "org.http4s" %% "http4s-circe" % "0.23.39",
      "org.http4s" %% "http4s-dsl" % "0.23.39",

      // Logging
      "ch.qos.logback" % "logback-classic" % logbackVersion,
      // JSON structured logging (LOG_FORMAT=json)
      "net.logstash.logback" % "logstash-logback-encoder" % "9.0",

      // OAuth2/OIDC - JWT validation and JWKS
      "com.auth0" % "java-jwt" % "4.6.2",
      "com.auth0" % "jwks-rsa" % "0.24.3",

      // Testing
      // A fake token endpoint for the LLM's workload identity
      "org.llm4s" %% "llm4s-provider-testkit" % llm4sVersion % Test
    ),

    // `sbt reStart` runs in the root, as `sbt run` does
    reStart / baseDirectory := (ThisBuild / baseDirectory).value,

    // Assembly settings for fat JAR
    // At the root, not in the module: the Dockerfile, the release workflow and the docs name this path
    assembly / assemblyOutputPath :=
      (ThisBuild / baseDirectory).value / "target" / s"scala-${scalaVersion.value}" / "ragbox-assembly.jar",
    assembly / assemblyMergeStrategy := {
      case PathList("META-INF", "MANIFEST.MF") => MergeStrategy.discard
      // Discard signature files from signed JARs (BouncyCastle, etc.)
      case PathList("META-INF", xs @ _*) if xs.lastOption.exists(n => n.endsWith(".SF") || n.endsWith(".DSA") || n.endsWith(".RSA")) =>
        MergeStrategy.discard
      // ServiceLoader registrations: each llm4s provider module ships its own
      // META-INF/services/org.llm4s.llmconnect.spi.Llm4sProviderModule, so these must be merged
      case PathList("META-INF", "services", _ @ _*) => MergeStrategy.filterDistinctLines
      // Module descriptors are irrelevant on the fat JAR's classpath
      case PathList("module-info.class") => MergeStrategy.discard
      case PathList("META-INF", "versions", _, "module-info.class") => MergeStrategy.discard
      // Per-library build metadata and license/notice files are not needed at runtime
      case PathList("META-INF", "maven", _ @ _*) => MergeStrategy.discard
      case PathList("META-INF", "INDEX.LIST") => MergeStrategy.discard
      case PathList("META-INF", xs @ _*) if xs.lastOption.exists(_.endsWith(".kotlin_module")) => MergeStrategy.discard
      case PathList("META-INF", xs @ _*) if xs.lastOption.exists(isLicenseOrNotice) => MergeStrategy.discard
      case PathList(name) if isLicenseOrNotice(name) && !name.endsWith(".txt") => MergeStrategy.discard
      case "reference.conf" => MergeStrategy.concat
      case x if x.endsWith("io.netty.versions.properties") => MergeStrategy.first
      case x if x.endsWith(".proto") => MergeStrategy.first
      // Anything else that conflicts with different content must be handled explicitly above
      case _ => MergeStrategy.deduplicate
    },

    // Copy admin-ui dist to resources during build
    Compile / resourceGenerators += Def.task {
      val adminUiDist = (ThisBuild / baseDirectory).value / "admin-ui" / "dist"
      val targetDir = (Compile / resourceManaged).value / "public" / "admin"
      if (adminUiDist.exists()) {
        IO.copyDirectory(adminUiDist, targetDir)
        println(s"[info] Copied admin-ui from $adminUiDist to $targetDir")
        // Return all copied files for proper sbt caching
        (targetDir ** "*").get.filter(_.isFile).toSeq
      } else {
        println(s"[warn] Admin UI dist not found at $adminUiDist - skipping copy")
        Seq.empty[File]
      }
    }.taskValue
  )
