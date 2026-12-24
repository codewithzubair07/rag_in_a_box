// A server of your own on RAG in a Box: docs/EXTENDING.md, "Build your own server"
name := "custom-server"
scalaVersion := "3.9.0"

// Until the modules are on Maven Central: the version you gave `sbt publishLocal` in the RAG in a Box repository
val ragboxVersion = sys.env.getOrElse("RAGBOX_VERSION", "0.0.0-local")

libraryDependencies += "org.llm4s" %% "ragbox-server" % ragboxVersion

// A program of its own, and Ctrl+C stops it rather than sbt
run / fork := true
