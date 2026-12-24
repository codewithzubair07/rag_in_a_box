// Assembly plugin for fat JAR creation
addSbtPlugin("com.eed3si9n" % "sbt-assembly" % "2.5.0")

// Derive the project version from git tags (v1.2.3 -> 1.2.3)
addSbtPlugin("com.github.sbt" % "sbt-dynver" % "5.2.0")

// Generate org.llm4s.ragbox.BuildInfo (the dynver version) for /health and /metrics
addSbtPlugin("com.eed3si9n" % "sbt-buildinfo" % "0.14.0")

// Code coverage with scoverage
addSbtPlugin("org.scoverage" % "sbt-scoverage" % "2.4.5")
