package org.willcodes.bitbrains.core.api.impl

import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * The one host the token may be sent to, and the URL rules around it.
 *
 * A URL qualifies as an API URL only when it is `https`, its host is exactly [HOST] (no user info, default port)
 * and its path is under [BASE_PATH]. Everything taken from response data (a `next` link, a redirect `Location`)
 * is checked with [isApiUrl] before it is requested with the token.
 */
internal object ApiHost {
    const val HOST: String = "api.bitbucket.org"
    const val BASE_PATH: String = "/2.0"
    private const val BASE: String = "https://$HOST$BASE_PATH"

    /** True when [uri] is on the API host over https, with the default port, no user info and a path under the API base. */
    fun isApiUrl(uri: URI): Boolean =
        isApiHost(uri) && (uri.rawPath ?: "").let { (it == BASE_PATH || it.startsWith("$BASE_PATH/")) && !hasDotSegment(it) }

    /** True when a segment of [rawPath] is `.` or `..`, written plainly or percent-encoded. */
    private fun hasDotSegment(rawPath: String): Boolean =
        rawPath.split('/').any { segment -> segment.replace("%2e", ".", ignoreCase = true).let { it == "." || it == ".." } }

    /**
     * A URL that [isApiUrl] refuses, returned by [url] for a path that would not mean what it says; a request for
     * it fails as `Unexpected` without being sent.
     */
    val REFUSED: URI = URI("https://$HOST$BASE_PATH/..")

    /** True when [uri] is https on exactly the API host with the default port and no user info; the only place the token goes. */
    fun isApiHost(uri: URI): Boolean =
        uri.isAbsolute &&
            uri.scheme.equals("https", ignoreCase = true) &&
            uri.rawUserInfo == null &&
            uri.host?.equals(HOST, ignoreCase = true) == true &&
            (uri.port == -1 || uri.port == 443)

    /** Parses [text] as an absolute URI; null when it is not one. */
    fun parse(text: String): URI? = try {
        URI(text).takeIf { it.isAbsolute }
    } catch (_: URISyntaxException) {
        null
    }

    /**
     * Builds an API URL from path [segments], each percent-encoded as one segment (so `/` and braces in a value
     * cannot change the path), and [query] parameters in order. Null query values are left out. An empty, `.` or
     * `..` segment would let the server resolve the path elsewhere, so it yields [REFUSED] instead.
     */
    fun url(vararg segments: String, query: List<Pair<String, String?>> = emptyList()): URI {
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return REFUSED
        val path = segments.joinToString("/") { encode(it) }
        val parameters = query.mapNotNull { (name, value) -> value?.let { "${encode(name)}=${encode(it)}" } }
        val text = buildString {
            append(BASE).append('/').append(path)
            if (parameters.isNotEmpty()) append('?').append(parameters.joinToString("&"))
        }
        return URI(text)
    }

    /** Percent-encodes [value] for a path segment or a query value, with `%20` for spaces. */
    fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    /** The path of [uri] relative to the API base, for cache invalidation; null when it is not an API URL. */
    fun relativePath(uri: URI): String? = if (isApiUrl(uri)) (uri.rawPath ?: "").removePrefix(BASE_PATH) else null
}
