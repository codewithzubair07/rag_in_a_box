import cats.effect.{ExitCode, IO, IOApp}
import org.llm4s.ragbox.RagboxServer
import org.llm4s.ragbox.api.GroupLookup

/** Stands in for your directory: the groups that the sign-in does not know. */
object Directory extends GroupLookup {
  private val groups = Map("anna" -> Set("engineering"), "bob" -> Set("sales"))

  def groupsOf(userId: String): IO[Set[String]] = IO.pure(groups.getOrElse(userId, Set.empty))
}

/** RAG in a Box with groups from [[Directory]]. Everything else is as in the standard image, its settings too. */
object CustomServer extends IOApp {
  def run(args: List[String]): IO[ExitCode] = RagboxServer(groupLookup = Some(Directory)).run(args)
}
