// An extension of the standard image: docs/EXTENDING.md, "Extend the standard image"
name := "example-extension"
version := "1.0.0"
// The Scala version of the server, or an older 3.x
scalaVersion := "3.9.0"

// Until the modules are on Maven Central: the version you gave `sbt api/publishLocal` in the RAG in a Box repository
val ragboxVersion = sys.env.getOrElse("RAGBOX_VERSION", "0.0.0-local")

// Provided: the server brings it, with cats-effect, Typesafe Config and the Scala library
libraryDependencies += "org.llm4s" %% "ragbox-api" % ragboxVersion % Provided
