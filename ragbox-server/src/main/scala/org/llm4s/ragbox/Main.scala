package org.llm4s.ragbox

import cats.effect.{ExitCode, IO, IOApp}

/** The standard program: a [[RagboxServer]] with nothing replaced. */
object Main extends IOApp {
  override def run(args: List[String]): IO[ExitCode] = RagboxServer().run(args)
}
