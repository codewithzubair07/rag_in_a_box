package org.llm4s.ragbox

import cats.effect.{IO, Ref, Resource}
import cats.effect.unsafe.implicits.global
import com.typesafe.config.{Config, ConfigFactory}
import org.llm4s.llmconnect.spi.{EmbeddingProviderDescriptor, Llm4sProviderModule, ProviderRegistry}
import org.llm4s.ragbox.api.{GroupLookup, GroupLookupFactory}
import org.llm4s.ragbox.config.{EmbeddingConfig, GroupLookupConfig}
import org.llm4s.ragbox.model.ExtensionInfo
import org.llm4s.ragbox.testkit.{FakeEmbeddings, TestFixtures}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URLClassLoader
import java.nio.file.{Files, Path}
import java.util.jar.{Attributes, JarEntry, JarOutputStream, Manifest}
import scala.jdk.CollectionConverters._
import scala.util.Using

/** Extensions in jars of their own. Only the registrations are in the jars, the classes are those below. */
class ExtensionsSpec extends AnyFlatSpec with Matchers {
  import ExtensionsSpec._

  private val lookups = s"META-INF/services/${classOf[GroupLookupFactory].getName}"
  private val modules = s"META-INF/services/${classOf[Llm4sProviderModule].getName}"

  /** A class loader with these jars, by file name with their entries, behind the server's classes. */
  private def withJars[A](jars: (String, Map[String, Array[Byte]])*)(test: ClassLoader => A): A = {
    val dir = Files.createTempDirectory("extensions")
    try {
      val files = jars.map { case (name, entries) => jar(dir.resolve(name), entries) }
      Using.resource(new URLClassLoader(files.map(_.toUri.toURL).toArray, getClass.getClassLoader))(test)
    } finally {
      Using.resource(Files.list(dir))(_.iterator.asScala.toList.foreach(Files.delete))
      Files.delete(dir)
    }
  }

  private def jar(file: Path, entries: Map[String, Array[Byte]]): Path = {
    val manifest = new Manifest
    manifest.getMainAttributes.put(Attributes.Name.MANIFEST_VERSION, "1.0")
    manifest.getMainAttributes.put(Attributes.Name.IMPLEMENTATION_VERSION, "1.2")
    Using.resource(new JarOutputStream(Files.newOutputStream(file), manifest)) { out =>
      entries.foreach { case (name, content) => out.putNextEntry(new JarEntry(name)); out.write(content) }
    }
    file
  }

  private def registers(cls: String): Map[String, Array[Byte]] = Map(lookups -> cls.getBytes)
  private def registers(cls: Class[?]): Map[String, Array[Byte]] = registers(cls.getName)

  private def failure(extensions: => Extensions, name: String, settings: String = "", own: Option[GroupLookup] = None): String =
    IO.defer(extensions.groupLookup(Some(GroupLookupConfig(name, ConfigFactory.parseString(settings))), own).use_)
      .attempt.unsafeRunSync().left.toOption.get.getMessage

  "The selected group lookup" should "get its settings, and be closed at the end" in withJars("good.jar" -> registers(classOf[Good])) { loader =>
    val extensions = Extensions.find(loader)
    val config = TestFixtures.testAppConfig.copy(groupLookup = Some(GroupLookupConfig("good", ConfigFactory.parseString("group = staff"))))
    Good.open.set(0).unsafeRunSync()
    extensions.groupLookup(config.groupLookup, None).use(lookup => for {
      groups <- lookup.get.groupsOf("anna")
      open <- Good.open.get
    } yield (groups, open)).unsafeRunSync() shouldBe (Set("staff"), 1)
    Good.open.get.unsafeRunSync() shouldBe 0
    val info = extensions.describe(config, ProviderRegistry.default)
    info shouldBe List(ExtensionInfo("groupLookup", Some("good"), Some("1.2"), "good.jar", inUse = true))
    info.map(Extensions.line) shouldBe List("group lookup 'good' 1.2 (good.jar), selected by GROUP_LOOKUP")
  }

  "Without GROUP_LOOKUP" should "a lookup be listed and not created, and one passed in be used" in withJars("good.jar" -> registers(classOf[Good])) { loader =>
    val extensions = Extensions.find(loader)
    val own: GroupLookup = _ => IO.pure(Set("own"))
    Good.created = 0
    extensions.groupLookup(None, None).use(IO.pure).unsafeRunSync() shouldBe None
    extensions.groupLookup(None, Some(own)).use(IO.pure).unsafeRunSync() shouldBe Some(own)
    Good.created shouldBe 0
    extensions.describe(TestFixtures.testAppConfig, ProviderRegistry.default).map(_.inUse) shouldBe List(false)
    // The default: nothing beside the server
    Extensions.find().describe(TestFixtures.testAppConfig, ProviderRegistry.default) shouldBe Nil
  }

  "The start" should "be refused for an unknown name, with the known ones" in withJars("good.jar" -> registers(classOf[Good])) { loader =>
    failure(Extensions.find(loader), "god") shouldBe
      "Cannot start: GROUP_LOOKUP (group-lookup.name) is 'god', but no extension has a group lookup of that name. Known names: 'good' (good.jar)"
    failure(Extensions.find(), "god") should endWith("Known names: none, no jar beside the server brings a group lookup")
  }

  it should "be refused when the program passes in a lookup as well" in withJars("good.jar" -> registers(classOf[Good])) { loader =>
    failure(Extensions.find(loader), "good", own = Some(_ => IO.pure(Set.empty))) should include("passes in a group lookup of its own")
  }

  it should "be refused when two extensions have the same name, whether it is selected or not" in
    withJars("a.jar" -> registers(classOf[Good]), "b.jar" -> registers(classOf[AlsoGood])) { loader =>
      the[IllegalStateException] thrownBy Extensions.find(loader) should have message
        "Cannot start: 2 extensions have a group lookup with the name 'good', which GROUP_LOOKUP (group-lookup.name) selects by: a.jar, b.jar. Remove all but one"
    }

  it should "be refused when the factory fails, without the values of its settings" in withJars("bad.jar" -> registers(classOf[Fails])) { loader =>
    val message = failure(Extensions.find(loader), "fails", """password = s3cr3t, servers = ["ldap.internal"]""")
    message shouldBe "Cannot start: GROUP_LOOKUP (group-lookup.name) is 'fails', but the group lookup of bad.jar could not be created: " +
      "java.lang.RuntimeException: login at **** with **** failed, caused by java.lang.IllegalArgumentException: https://****@host. " +
      "Its settings are in group-lookup.settings.fails"
    failure(Extensions.find(loader), "fails") should include("No configuration setting found for key 'password'")
  }

  it should "be refused when the factory does not fit the server" in withJars("old.jar" -> registers(classOf[Unlinked])) { loader =>
    val message = failure(Extensions.find(loader), "unlinked")
    message should include("the group lookup of old.jar could not be created: java.lang.NoSuchMethodError: 'void gone()'. It does not fit this server")
    message should include(s"Java ${Runtime.version.feature}")
  }

  "A jar that cannot be loaded" should "stop the start only if what is selected is missing" in {
    val name = classOf[Good].getName.replace('.', '/') + ".class"
    val good = Using.resource(getClass.getClassLoader.getResourceAsStream(name))(_.readAllBytes)
    val newer = good.clone
    newer(7) = 99 // the major version of the class file
    withJars(
      "good.jar" -> registers(classOf[Good]),
      "newer.jar" -> (registers("x.Newer") + ("x/Newer.class" -> newer)),
      "wrong.jar" -> (registers("x.Wrong") + ("x/Wrong.class" -> good)),
      "missing.jar" -> registers("x.Missing"),
      "throws.jar" -> registers(classOf[Throws])
    ) { loader =>
      val extensions = Extensions.find(loader)
      extensions.groupLookup(Some(GroupLookupConfig("good", ConfigFactory.parseString("group = g"))), None).use_.unsafeRunSync()
      val Seq(newerProblem, wrong, missing, throws) = extensions.problems: @unchecked
      newerProblem should startWith("newer.jar: java.lang.UnsupportedClassVersionError: x/Newer has been compiled by a more recent version")
      wrong should startWith("wrong.jar: java.lang.NoClassDefFoundError")
      missing shouldBe s"missing.jar: java.util.ServiceConfigurationError: ${classOf[GroupLookupFactory].getName}: Provider x.Missing not found"
      throws should include("caused by java.lang.IllegalStateException: no")
      val refused = failure(extensions, "newer")
      extensions.problems.foreach(refused should include(_))
      extensions.describe(TestFixtures.testAppConfig, ProviderRegistry.default).filter(_.name.isEmpty).map(_.jar) shouldBe
        List("newer.jar", "wrong.jar", "missing.jar", "throws.jar")
    }
  }

  "Model providers" should "be found by llm4s in an extension, and listed without the server's own" in {
    withJars("server.jar" -> Map(modules -> classOf[Module].getName.getBytes), "model.jar" -> Map(modules -> classOf[Module].getName.getBytes)) { loader =>
      val server = loader.asInstanceOf[URLClassLoader].getURLs.head
      val registry = ProviderRegistry.discover(loader)
      registry.embeddingIds should contain("keyed")
      val config = TestFixtures.testAppConfig.copy(embedding = EmbeddingConfig("keyed", "m", None))
      Extensions.find(loader, Some(Path.of(server.toURI))).describe(config, registry).filter(_.jar.endsWith("model.jar")) shouldBe
        List(ExtensionInfo("modelProvider", Some("keyed"), Some("1.2"), "model.jar", inUse = true))
    }
  }

  "A jar with a file of the server" should "be refused, but not the server's own" in {
    val content = Array.emptyByteArray
    withJars("server.jar" -> Map("application.conf" -> content, "db/migration/" -> content), "good.jar" -> registers(classOf[Good])) { loader =>
      noException should be thrownBy Extensions.refuseServerFiles(loader, own(loader))
    }
    List("application.conf", "application.properties", "logback-test.xml", "db/migration/").foreach { file =>
      withJars("server.jar" -> Map(file -> content), "x.jar" -> Map(file -> content)) { loader =>
        the[IllegalStateException] thrownBy Extensions.refuseServerFiles(loader, own(loader)) should have message
          s"Cannot start: the extension x.jar contains ${file.stripSuffix("/")}, which would change the server's own. " +
            "Remove it from the jar. Defaults for an extension's own settings belong in reference.conf"
      }
    }
  }

  it should "be refused too if its reference.conf sets one of the server's settings, not for its own or llm4s's" in {
    def check(reference: String): Unit =
      withJars("server.jar" -> Map("reference.conf" -> "server.port = 1".getBytes), "x.jar" -> Map("reference.conf" -> reference.getBytes)) { loader =>
        Extensions.refuseServerFiles(loader, own(loader))
      }
    noException should be thrownBy check("group-lookup.settings.x.url = ${?X_URL}, llm4s.credentials.x.apiKey = ${?X_KEY}, other-library.a = 1")
    the[IllegalStateException] thrownBy check("security.api-key = known, database.url = other, group-lookup.name = x") should have message
      "Cannot start: the reference.conf of the extension x.jar sets database, group-lookup.name, security, which would change the server's own settings. " +
        "Remove it. A group lookup has its settings in group-lookup.settings.<name>"
  }

  private def own(loader: ClassLoader): Option[Path] = Some(Path.of(loader.asInstanceOf[URLClassLoader].getURLs.head.toURI))

  "GROUP_LOOKUP" should "select a name with its own section, and be off unless set" in {
    def parse(env: (String, String)*) = ConfigLoader.parseConfig(
      ConfigFactory.parseResources("application.conf")
        // As in the reference.conf of an extension
        .withFallback(ConfigFactory.parseString("group-lookup.settings.\"my.directory\" { url = u, password = ${?MY_PASSWORD} }"))
        .withFallback(ConfigFactory.parseMap(env.toMap.asJava)).resolve()
    ).groupLookup
    parse() shouldBe None
    parse("GROUP_LOOKUP" -> " ") shouldBe None
    parse("GROUP_LOOKUP" -> "other") shouldBe Some(GroupLookupConfig("other", ConfigFactory.empty()))
    val selected = parse("GROUP_LOOKUP" -> "my.directory", "MY_PASSWORD" -> "s3cr3t").get
    selected.settings.getString("password") shouldBe "s3cr3t"
    selected.toString should not include "s3cr3t"
  }
}

object ExtensionsSpec {
  class Good extends GroupLookupFactory {
    def name = "good"
    def create(settings: Config): Resource[IO, GroupLookup] = {
      Good.created += 1
      Resource.make(Good.open.update(_ + 1))(_ => Good.open.update(_ - 1)).map(_ => _ => IO(Set(settings.getString("group"))))
    }
  }
  object Good {
    @volatile var created = 0
    val open: Ref[IO, Int] = Ref.unsafe(0)
  }

  class AlsoGood extends Good

  class Fails extends GroupLookupFactory {
    def name = "fails"
    def create(settings: Config): Resource[IO, GroupLookup] = Resource.eval(IO {
      val message = s"login at ${settings.getString("password")} with ${settings.getStringList("servers").get(0)} failed"
      throw new RuntimeException(message, new IllegalArgumentException("https://admin:other-secret@host"))
    })
  }

  class Unlinked extends GroupLookupFactory {
    def name = "unlinked"
    def create(settings: Config): Resource[IO, GroupLookup] = throw new NoSuchMethodError("'void gone()'")
  }

  class Throws extends GroupLookupFactory {
    throw new IllegalStateException("no")
    def name = "throws"
    def create(settings: Config): Resource[IO, GroupLookup] = ???
  }

  class Module extends Llm4sProviderModule {
    override def embeddingProviders: Seq[EmbeddingProviderDescriptor] = FakeEmbeddings().registry.embeddingDescriptors.filter(_.id.asString == "keyed")
  }
}
