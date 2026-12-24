package org.willcodes.bitbrains.core.media

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * The addresses an avatar is fetched from, in the order they are tried.
 *
 * Bitbucket gives Gravatar addresses whose `d` parameter names the picture Gravatar should send instead when the
 * account has none (Atlassian's initials image). Gravatar answers that case with a redirect to its own image proxy,
 * a host [AvatarHostPolicy] does not allow. So such an address is asked with `d=404` first, which gives the picture
 * or nothing, and then the `d` address itself, fetched directly when [AvatarHostPolicy] allows it. Every other
 * address, a Gravatar one whose `d` is not an address included, is fetched as it is.
 */
internal object AvatarSources {
    private const val GRAVATAR_HOST = "secure.gravatar.com"
    private val DEFAULT_KEYS = setOf("d", "default")

    /** The addresses to try for [url], in order: one for most addresses, two for a Gravatar address with a fallback. */
    fun candidates(url: String): List<String> {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return listOf(url)
        }
        if (uri.scheme != "https" || uri.host?.lowercase() != GRAVATAR_HOST || uri.rawFragment != null) return listOf(url)
        val parameters = uri.rawQuery?.split('&') ?: return listOf(url)
        val fallback = parameters.firstNotNullOfOrNull { parameter ->
            val key = parameter.substringBefore('=')
            if (key in DEFAULT_KEYS && '=' in parameter) decode(parameter.substringAfter('=')) else null
        } ?: return listOf(url)
        if (!fallback.startsWith("https://", ignoreCase = true) && !fallback.startsWith("http://", ignoreCase = true)) return listOf(url)
        val query = parameters.joinToString("&") { if (it.substringBefore('=') in DEFAULT_KEYS) "d=404" else it }
        val direct = "https://${uri.rawAuthority}${uri.rawPath.orEmpty()}?$query"
        return listOfNotNull(direct, fallback.takeIf { AvatarHostPolicy.allowed(it) != null })
    }

    /**
     * The bytes of the avatar at [url] through [load] (which fetches one address, null on a miss), trying
     * [candidates] in order; null when none gives an image.
     */
    suspend fun bytes(url: String?, load: suspend (String) -> ByteArray?): ByteArray? {
        if (url.isNullOrBlank()) return null
        for (candidate in candidates(url)) load(candidate)?.let { return it }
        return null
    }

    private fun decode(value: String): String? = try {
        URLDecoder.decode(value, StandardCharsets.UTF_8)
    } catch (_: IllegalArgumentException) {
        null
    }
}
