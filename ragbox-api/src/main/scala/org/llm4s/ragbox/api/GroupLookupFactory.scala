package org.llm4s.ragbox.api

import cats.effect.{IO, Resource}
import com.typesafe.config.Config

/**
 * Makes a [[GroupLookup]] that the standard image can be extended with. The setting `GROUP_LOOKUP`
 * (`group-lookup.name`) selects it by its name.
 *
 * '''How it is found.''' With `java.util.ServiceLoader`: a class (not an object) with a constructor without
 * parameters, whose full name is a line of `META-INF/services/org.llm4s.ragbox.api.GroupLookupFactory` in the
 * jar. The server makes an instance at startup to learn the name, also when it is not selected: so do nothing
 * in the constructor, and everything in [[create]].
 */
trait GroupLookupFactory {

  /** What `GROUP_LOOKUP` selects it by, such as `acme-directory`. No two extensions can have the same. */
  def name: String

  /**
   * The lookup, called once at startup and only if it is selected. Get what must be closed, such as a client,
   * with the `Resource`: it is released when the server stops, after the last request.
   *
   * If this fails, the server does not start. Raise an error that says which setting is wrong. The server logs
   * its message and removes the values of `settings` from it, but cannot recognise a part of one: do not put
   * secrets into it.
   *
   * @param settings the section `group-lookup.settings.<name>`, empty if there is none. Give defaults, and names
   *                 for environment variables, in a `reference.conf` in the jar:
   *                 `group-lookup.settings.acme-directory.password = ${?ACME_DIRECTORY_PASSWORD}`
   */
  def create(settings: Config): Resource[IO, GroupLookup]
}
