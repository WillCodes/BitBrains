package org.willcodes.bitbrains.core.api.dc.impl

import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * The URLs of one Bitbucket Data Center server's REST API, and the rule for which of them may carry the token.
 *
 * Every request URL is built here from path segments, each percent-encoded as one segment, under
 * `<base>/rest/<group>/latest/`. A URL may carry the token only when [isOwn] accepts it, which is the server
 * address's own rule ([ServerAddress.DataCenter.isOwnUrl]): same scheme, host and port, under the context path and
 * the REST prefix, with no dot segments or path parameters.
 */
internal class ServerHost(val server: ServerAddress.DataCenter) {
    /** True when [uri] is one of this server's REST URLs, the only kind that may carry the token. */
    fun isOwn(uri: URI): Boolean = server.isOwnUrl(uri)

    /** A URL of the core REST API: `<base>/rest/api/latest/<segments>`. */
    fun api(vararg segments: String, query: List<Pair<String, String?>> = emptyList()): URI = url("api", segments.toList(), query)

    /** A URL of one of the server's own REST groups, such as `build-status`: `<base>/rest/<group>/latest/<segments>`. */
    fun group(group: String, vararg segments: String, query: List<Pair<String, String?>> = emptyList()): URI = url(group, segments.toList(), query)

    private fun url(group: String, segments: List<String>, query: List<Pair<String, String?>>): URI {
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return refused()
        val path = segments.joinToString("/") { encode(it) }
        val parameters = query.mapNotNull { (name, value) -> value?.let { "${encode(name)}=${encode(it)}" } }
        val text = buildString {
            append(server.baseUrl).append("/rest/").append(group).append("/latest/").append(path)
            if (parameters.isNotEmpty()) append('?').append(parameters.joinToString("&"))
        }
        return try {
            URI(text)
        } catch (_: URISyntaxException) {
            refused()
        }
    }

    /** A URL [isOwn] refuses, so a request for it fails without being sent. */
    fun refused(): URI = URI(server.baseUrl + "/rest/api/latest/..")

    /** Parses [text] as an absolute URL; null when it is not one. */
    fun parse(text: String): URI? = try {
        URI(text).takeIf { it.isAbsolute }
    } catch (_: URISyntaxException) {
        null
    }

    /** The segments of a repository: `projects/<KEY>/repos/<slug>`. */
    fun repo(repo: RepoRef): Array<String> = arrayOf("projects", projectKey(repo.workspace), "repos", repo.slug)

    /** The segments of a pull request, followed by [rest]. */
    fun pr(id: PrId, vararg rest: String): Array<String> = arrayOf(*repo(id.repo), "pull-requests", id.number.toString(), *rest)

    /** A file path as segments; null when it would not stay one path under the endpoint (empty, `.` or `..` parts). */
    fun pathSegments(path: String): Array<String>? {
        val parts = path.split('/')
        return if (parts.any { it.isEmpty() || it == "." || it == ".." }) null else parts.toTypedArray()
    }

    /**
     * An absolute address for a link or avatar the server wrote relative to itself; null for anything that is not
     * an http(s) address. The result is never requested with the token unless it also passes [isOwn].
     */
    fun absolute(link: String?): String? {
        val text = link?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = try {
            URI(server.baseUrl + "/").resolve(URI(text))
        } catch (_: URISyntaxException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        return uri.toString().takeIf { (scheme == "https" || scheme == "http") && uri.host != null }
    }

    /** The web page of a pull request on this server. */
    fun pullRequestPage(projectKey: String, slug: String, number: Long): String =
        "${server.baseUrl}/${projectPagePath(projectKey)}/repos/${encode(slug)}/pull-requests/$number/overview"

    /** The web page of a repository on this server. */
    fun repositoryPage(projectKey: String, slug: String): String = "${server.baseUrl}/${projectPagePath(projectKey)}/repos/${encode(slug)}/browse"

    // A personal project's pages are under the owner's user page.
    private fun projectPagePath(projectKey: String): String =
        if (projectKey.startsWith("~")) "users/${encode(projectKey.removePrefix("~").lowercase(Locale.ROOT))}" else "projects/${encode(projectKey)}"

    companion object {
        /** Percent-encodes [value] for a path segment or a query value, with `%20` for spaces and `~` kept as it is. */
        fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("%7E", "~")

        /**
         * The project key to send for a repository's workspace. Project keys are upper case on Bitbucket Data Center;
         * a personal project's key is `~` followed by its owner's user name, sent as the repository reference gives it
         * (lower case). Whether the server's REST paths take that key in any case is not documented; this is the one
         * place to change if they do not.
         */
        fun projectKey(workspace: String): String = if (workspace.startsWith("~")) workspace else workspace.uppercase(Locale.ROOT)

        /** The fully qualified name of a branch. */
        fun branchRef(branch: String): String = if (branch.startsWith("refs/")) branch else "refs/heads/$branch"
    }
}
