package org.llm4s.ragbox.routes

import org.http4s.{Method, Uri}

/**
 * The template of the route a request is for (`/api/v1/documents/{id}`), which metrics are labelled
 * with: never the path itself, which has ids and has no limit.
 *
 * http4s does not say which route matched, so the templates are listed here. `OpenApiCoverageSpec`
 * reads the routes from the sources and fails when one is missing here, or listed and gone.
 */
object RouteTemplates {

  /** The route of a request no route serves. */
  val Unmatched: String = "unmatched"

  /** Every route: its methods and its template. `{collection}` and `{file}` can span segments. */
  private[ragbox] val all: Seq[(Method, String)] = """
    |GET             /health
    |GET             /health/ready
    |GET             /health/live
    |GET             /metrics
    |GET             /api/v1/auth/mode
    |POST            /api/v1/auth/login
    |GET             /api/v1/auth/me
    |PUT             /api/v1/auth/password
    |GET POST        /api/v1/users
    |DELETE          /api/v1/users/{id}
    |PUT             /api/v1/users/{id}/password
    |GET             /api/v1/oauth/login
    |GET             /api/v1/oauth/callback
    |POST            /api/v1/oauth/logout
    |GET             /api/v1/oauth/userinfo
    |GET POST        /api/v1/tokens
    |GET DELETE      /api/v1/tokens/{id}
    |GET POST DELETE /api/v1/documents
    |POST            /api/v1/documents/upload
    |GET PUT DELETE  /api/v1/documents/{id}
    |GET             /api/v1/stats
    |GET             /api/v1/sync/status
    |POST            /api/v1/sync
    |GET             /api/v1/sync/documents
    |GET             /api/v1/sync/documents/{id}
    |POST            /api/v1/sync/check
    |POST            /api/v1/query
    |POST            /api/v1/query/stream
    |POST            /api/v1/search
    |POST            /api/v1/feedback
    |GET POST        /api/v1/chat/sessions
    |GET PUT DELETE  /api/v1/chat/sessions/{id}
    |POST            /api/v1/chat/sessions/{id}/messages
    |POST            /api/v1/chat/sessions/{id}/messages/stream
    |PUT             /api/v1/chat/messages/{id}/rate
    |GET POST        /api/v1/collections
    |GET             /api/v1/collections/accessible
    |GET             /api/v1/collections/configs
    |GET DELETE      /api/v1/collections/{collection}
    |PUT             /api/v1/collections/{collection}/permissions
    |GET             /api/v1/collections/{collection}/stats
    |GET PUT DELETE  /api/v1/collections/{collection}/config
    |POST            /api/v1/collections/{collection}/config/preview
    |GET POST        /api/v1/principals/users
    |GET POST        /api/v1/principals/groups
    |GET             /api/v1/principals/lookup/{externalId}
    |DELETE          /api/v1/principals/{type}/{externalId}
    |GET             /api/v1/config
    |GET             /api/v1/config/providers
    |GET PUT         /api/v1/config/runtime
    |POST            /api/v1/config/runtime/validate
    |GET             /api/v1/config/runtime/history
    |GET             /api/v1/config/runtime/meta
    |POST            /api/v1/chunking/preview
    |POST            /api/v1/chunking/compare
    |GET             /api/v1/chunking/strategies
    |GET             /api/v1/chunking/presets
    |POST            /api/v1/ingest/directory
    |POST            /api/v1/ingest/url
    |POST            /api/v1/ingest/run
    |POST            /api/v1/ingest/run/{source}
    |POST            /api/v1/ingest/run/{source}/cancel
    |GET             /api/v1/ingest/runs
    |GET             /api/v1/ingest/status
    |GET             /api/v1/ingest/sources
    |PUT DELETE      /api/v1/ingest/sources/{source}/schedule
    |POST            /api/v1/ingest/sources/{source}/pause
    |POST            /api/v1/ingest/sources/{source}/resume
    |GET             /api/v1/index
    |GET             /api/v1/index/estimate
    |POST            /api/v1/index/rebuild
    |DELETE          /api/v1/index/{id}
    |PUT             /api/v1/index/{id}/pause
    |PUT             /api/v1/index/{id}/resume
    |PUT             /api/v1/index/{id}/activate
    |POST            /api/v1/index/{id}/retry
    |GET             /api/v1/visibility/config
    |GET             /api/v1/visibility/chunks
    |GET             /api/v1/visibility/chunks/{docId}
    |GET             /api/v1/visibility/chunks/{docId}/{index}
    |GET             /api/v1/visibility/stats
    |GET             /api/v1/visibility/collections
    |GET             /api/v1/analytics/queries
    |GET             /api/v1/analytics/queries/summary
    |GET             /api/v1/analytics/queries/{id}
    |GET             /api/v1/analytics/suggestions
    |GET             /api/v1/analytics/suggestions/summary
    |GET             /api/v1/analytics/suggestions/collection/{name}
    |GET POST        /api/v1/experiments
    |GET             /api/v1/experiments/running
    |GET PATCH DELETE /api/v1/experiments/{id}
    |PUT             /api/v1/experiments/{id}/start
    |PUT             /api/v1/experiments/{id}/stop
    |PUT             /api/v1/experiments/{id}/archive
    |GET             /api/v1/experiments/{id}/results
    |GET             /ws
    |GET             /admin
    |GET             /admin/{file}
    |""".stripMargin.linesIterator.filter(_.nonEmpty).toSeq.flatMap { line =>
      val words = line.split(" +")
      words.init.map(Method.fromString(_).fold(throw _, identity) -> words.last)
    }

  // Per method, the most specific first: a literal before a variable, a longer template before its prefix
  private val byMethod = all.groupMap(_._1)(_._2).view.mapValues(
    _.sortBy(_.replaceAll("\\{\\w+}", "\u0000")).reverse.map { template =>
      // No template has a character that is special in a regex, apart from its variables
      template.replaceAll("\\{(collection|file)}", ".*").replaceAll("\\{\\w+}", "[^/]*").r.pattern -> template
    }
  ).toMap

  /** The template of the route for `method` and `path`, or [[Unmatched]]. */
  def of(method: Method, path: Uri.Path): String = {
    val rendered = path.renderString
    byMethod.getOrElse(method, Nil).collectFirst {
      case (pattern, template) if pattern.matcher(rendered).matches => template
    }.getOrElse(Unmatched)
  }
}
