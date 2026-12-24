package com.example

import cats.effect.{IO, Resource}
import com.typesafe.config.Config
import org.llm4s.ragbox.api.{GroupLookup, GroupLookupFactory}

/** Stands in for your directory, with groups from the settings. `GROUP_LOOKUP=example-directory` switches it on. */
class ExampleDirectory extends GroupLookupFactory {
  val name = "example-directory"

  // With a client: Resource.make(connect(settings))(_.close).map(client => userId => client.groupsOf(userId))
  def create(settings: Config): Resource[IO, GroupLookup] = Resource.eval(IO {
    val engineers = settings.getString("engineers").split(",").map(_.trim).toSet
    userId => IO.pure(if (engineers(userId)) Set("engineering") else Set.empty)
  })
}
