package org.llm4s.ragbox

import cats.effect.{IO, Resource}
import com.typesafe.config.{Config, ConfigFactory, ConfigList, ConfigObject, ConfigValue}
import org.llm4s.llmconnect.spi.{Llm4sProviderModule, ProviderRegistry}
import org.llm4s.ragbox.api.{GroupLookup, GroupLookupFactory}
import org.llm4s.ragbox.config.{AppConfig, GroupLookupConfig}
import org.llm4s.ragbox.ingestion.UrlPolicy
import org.llm4s.ragbox.model.ExtensionInfo

import java.net.{JarURLConnection, URL}
import java.nio.file.{Path, Paths}
import java.util.{Collections, ServiceConfigurationError, ServiceLoader}
import java.util.jar.JarFile
import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}
import scala.util.control.NonFatal

/**
 * What the jars beside the server register for `ServiceLoader`. Only the classpath the server was started with
 * is read; nothing is loaded over the network, and no setting names a class.
 */
private[ragbox] final class Extensions(
  lookups: List[Extensions.Found[GroupLookupFactory]],
  modules: List[Extensions.Found[Llm4sProviderModule]]
) {
  import Extensions._

  /**
   * What could not be loaded, and why. That does not stop the start by itself: the server does not need it, or
   * else what is selected is missing, which does.
   */
  def problems: List[String] = (lookups ++ modules).flatMap(f => f.loaded.left.toOption.map(e => s"${f.jar}: ${reason(e)}"))

  def describe(config: AppConfig, providers: ProviderRegistry): List[ExtensionInfo] = {
    val models = Set(
      providers.canonicalId(config.llm.providerId), providers.canonicalEmbeddingId(config.embedding.providerId)
    ).map(_.asString)
    def infos(kind: String, found: List[Found[?]], inUse: String => Boolean) = found.flatMap { f =>
      f.loaded.fold(_ => List(None), _._1.map(Some(_))).map(name => ExtensionInfo(kind, name, f.version, f.jar, name.exists(inUse)))
    }
    infos("groupLookup", lookups, config.groupLookup.map(_.name).contains) ++ infos("modelProvider", modules, models)
  }

  /** The group lookup to use: `own`, which the program passed in, or the one `selected`. It fails if that is not possible. */
  def groupLookup(selected: Option[GroupLookupConfig], own: Option[GroupLookup]): Resource[IO, Option[GroupLookup]] =
    selected.fold(Resource.pure[IO, Option[GroupLookup]](own)) { case GroupLookupConfig(name, settings) =>
      val known = for { f <- lookups; (names, factory) <- f.loaded.toOption.toList; n <- names } yield (n, f.jar, factory)
      known.find(_._1 == name) match {
        case _ if own.isDefined =>
          refused(s"$Setting is '$name', but this program passes in a group lookup of its own. Use only one of them")
        case None =>
          val names = if (known.isEmpty) "none" else known.map { case (n, jar, _) => s"'$n' ($jar)" }.mkString(", ")
          val broken = if (lookups.isEmpty) ", no jar beside the server brings a group lookup" else if (problems.isEmpty) "" else s". Not loaded: ${problems.mkString("; ")}"
          refused(s"$Setting is '$name', but no extension has a group lookup of that name. Known names: $names$broken")
        case Some((_, jar, factory)) =>
          def failed(e: Throwable): Resource[IO, Option[GroupLookup]] = {
            val failure = new IllegalStateException(
              s"Cannot start: $Setting is '$name', but the group lookup of $jar could not be created: ${reason(e, Some(settings))}. " +
                s"Its settings are in group-lookup.settings.$name"
            )
            // Not as the cause: its message may have a secret
            failure.setStackTrace(e.getStackTrace)
            Resource.raiseError[IO, Option[GroupLookup], Throwable](failure)
          }
          Resource.suspend(IO(
            try factory.create(settings).map(Option(_)).handleErrorWith((e: Throwable) => failed(e))
            catch {
              // cats-effect would end the program at once. It does so for one inside the extension's own IOs,
              // which cannot be caught; the line logged before this then says whose it is
              case e: LinkageError => failed(e)
              case NonFatal(e) => failed(e)
            }
          ))
      }
    }
}

private[ragbox] object Extensions {

  private val Setting = "GROUP_LOOKUP (group-lookup.name)"

  /**
   * One line of a registration file.
   *
   * @param loaded the names it can be selected by, and the instance; or why there is none
   */
  final case class Found[A](jar: String, version: Option[String], loaded: Either[Throwable, (List[String], A)])

  /** @throws IllegalStateException if two group lookups have the same name */
  def find(loader: ClassLoader = getClass.getClassLoader, server: Option[Path] = fatJar): Extensions = {
    val lookups = load(classOf[GroupLookupFactory], loader, _ => true)(f => List(f.name))
    val twice = lookups.flatMap(f => f.loaded.toOption.toList.flatMap(_._1).map(_ -> f.jar)).groupMap(_._1)(_._2).filter(_._2.sizeIs > 1)
    twice.toList.sortBy(_._1).headOption.foreach { case (name, jars) =>
      throw new IllegalStateException(
        s"Cannot start: ${jars.size} extensions have a group lookup with the name '$name', which $Setting selects by: ${jars.mkString(", ")}. Remove all but one"
      )
    }
    // The server registers providers as well. Outside the fat jar those are ordinary dependencies
    val modules = server.toList.flatMap(own => load(classOf[Llm4sProviderModule], loader, _ != own)(m =>
      (m.providers.map(_.id.asString) ++ m.embeddingProviders.map(_.id.asString)).distinct.toList
    ))
    new Extensions(lookups, modules)
  }

  /** What the jars register for `service`: each registration file by itself, so that a failure can be blamed on its jar. */
  private def load[A](service: Class[A], loader: ClassLoader, include: Path => Boolean)(names: A => List[String]): List[Found[A]] =
    for {
      url <- loader.getResources(s"META-INF/services/${service.getName}").asScala.toList
      jar = jarOf(url)
      if jar.forall(include)
      services = ServiceLoader.load(service, new ClassLoader(loader) {
        override def getResources(name: String) = Collections.enumeration(Collections.singletonList(url))
      }).iterator
      // The iterator goes on after a failure
      loaded <- Iterator.continually(
        try Option.when(services.hasNext)(Right { val s = services.next(); (names(s), s) })
        catch {
          case e: (ServiceConfigurationError | LinkageError) => Some(Left(e))
          case NonFatal(e) => Some(Left(e))
        }
      ).takeWhile(_.isDefined).flatten
    } yield Found(jar.fold("(not in a jar)")(_.getFileName.toString), jar.flatMap(version), loaded)

  private def jarOf(url: URL): Option[Path] = url.openConnection match {
    case jar: JarURLConnection => Some(Paths.get(jar.getJarFileURL.toURI))
    case _ => None
  }

  private def version(jar: Path): Option[String] =
    Using(new JarFile(jar.toFile))(file => Option(file.getManifest).flatMap(m => Option(m.getMainAttributes.getValue("Implementation-Version"))))
      .toOption.flatten

  /** The fat jar, if the server runs from it: then every other jar is an extension's. */
  private def fatJar: Option[Path] = {
    def source(cls: Class[?]) = Try(Paths.get(cls.getProtectionDomain.getCodeSource.getLocation.toURI)).toOption
    source(classOf[RagboxServer]).filter(source(classOf[ProviderRegistry]).contains)
  }

  /**
   * Files of the server that a jar beside it would change: the first two are merged from all jars (what the
   * server leaves unset, such as the API key, would come from the other jar), `logback-test.xml` goes before
   * `logback.xml`, and Flyway runs the migrations of every jar.
   */
  private val ServerFiles = List("application.conf", "application.json", "application.properties", "logback.xml", "logback-test.xml", "db/migration")

  /**
   * @throws IllegalStateException if a jar beside the fat jar has one of [[ServerFiles]], or its `reference.conf`
   *                               sets something in a section of the server's application.conf
   */
  def refuseServerFiles(loader: ClassLoader = getClass.getClassLoader, server: Option[Path] = fatJar): Unit =
    server.foreach { own =>
      def others(file: String) = loader.getResources(file).asScala.toList.flatMap(url => jarOf(url).filter(_ != own).map(url -> _))
      for { file <- ServerFiles; (_, jar) <- others(file) } throw new IllegalStateException(
        s"Cannot start: the extension ${jar.getFileName} contains $file, which would change the server's own. " +
          "Remove it from the jar. Defaults for an extension's own settings belong in reference.conf"
      )
      lazy val sections = ConfigFactory.parseURL(loader.getResource("application.conf")).root.keySet.asScala
      for { (url, jar) <- others("reference.conf") } {
        val config = ConfigFactory.parseURL(url)
        val paths = config.root.keySet.asScala.filterNot(_ == "group-lookup") ++
          (if (config.hasPath("group-lookup")) config.getObject("group-lookup").keySet.asScala.filterNot(_ == "settings").map("group-lookup." + _) else Nil)
        paths.filter(path => sections(path) || path.startsWith("group-lookup.")).toList.sorted match {
          case Nil =>
          case taken => throw new IllegalStateException(
            s"Cannot start: the reference.conf of the extension ${jar.getFileName} sets ${taken.mkString(", ")}, which would change the server's own settings. " +
              "Remove it. A group lookup has its settings in group-lookup.settings.<name>"
          )
        }
      }
    }

  def line(e: ExtensionInfo): String = {
    val (kind, used) = if (e.kind == "groupLookup") ("group lookup", "selected by GROUP_LOOKUP") else ("model provider", "in use")
    s"$kind ${e.name.fold("not loaded")(n => s"'$n'")}${e.version.fold("")(v => s" $v")} (${e.jar})${if (e.inUse) s", $used" else ""}"
  }

  private def refused(message: String): Resource[IO, Nothing] =
    Resource.eval(IO.raiseError(new IllegalStateException(s"Cannot start: $message")))

  /** What went wrong, without the values of `settings`. */
  private def reason(e: Throwable, settings: Option[Config] = None): String = {
    val causes = Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(5).toList
    val values = settings.toList.flatMap(s => leaves(s.root)).filter(_.nonEmpty).sortBy(-_.length)
    val text = causes.map { cause =>
      val message = values.foldLeft(Option(cause.getMessage).getOrElse(""))(_.replace(_, "****"))
      s"${cause.getClass.getName}: ${UrlPolicy.maskError(cause.getClass.getName, message)}"
    }.mkString(", caused by ")
    if (causes.exists(_.isInstanceOf[LinkageError]))
      s"$text. It does not fit this server: build it for RAG in a Box ${BuildInfo.version}, Scala ${util.Properties.versionNumberString} and " +
        s"Java ${Runtime.version.feature}, and leave out of the jar what the server brings"
    else text
  }

  private def leaves(value: ConfigValue): List[String] = value match {
    case o: ConfigObject => o.values.asScala.toList.flatMap(leaves)
    case l: ConfigList => l.asScala.toList.flatMap(leaves)
    case other => Option(other.unwrapped).map(_.toString).toList
  }
}
