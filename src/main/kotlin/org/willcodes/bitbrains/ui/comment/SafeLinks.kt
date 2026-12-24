package org.willcodes.bitbrains.ui.comment

import java.net.URI
import java.net.URISyntaxException

/**
 * The only addresses comment content may open or load. Everything taken from a comment body passes through here
 * before it becomes a link target or an image source, and again before a link is opened.
 */
internal object SafeLinks {
    private val HTTP_SCHEMES = setOf("http", "https")
    private val SCHEME_PREFIX = Regex("""^(?i)https?://""")

    /**
     * [address] as a normalised `http` or `https` URL, or null when it is anything else: another scheme
     * (`javascript:`, `file:`, `data:`, `jetbrains:` ...), a relative address, an address without a host, with a user
     * name or password before the host (which can make one host look like another), with whitespace or control
     * characters, or one that does not parse.
     */
    fun httpUrl(address: String?): String? {
        val text = address?.trim().orEmpty()
        if (text.isEmpty() || text.length > MAX_URL_LENGTH) return null
        if (text.any { it.code <= 0x20 || it.code == 0x7F || it == '\\' }) return null
        if (!SCHEME_PREFIX.containsMatchIn(text)) return null
        val uri = try {
            URI(text)
        } catch (_: URISyntaxException) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme !in HTTP_SCHEMES || uri.isOpaque) return null
        val host = uri.host
        if (host.isNullOrEmpty() || uri.rawUserInfo != null) return null
        // Non-ASCII characters are percent-encoded, and the scheme is written in lower case.
        val ascii = uri.toASCIIString()
        return scheme + ascii.substring(uri.scheme.length)
    }

    /** [address] as a normalised `https` URL, or null when it is not one; see [httpUrl]. Images load only from these. */
    fun httpsUrl(address: String?): String? = httpUrl(address)?.takeIf { it.startsWith("https://") }

    /** The host of an address [httpUrl] accepted, lower-cased; null for anything else. */
    fun hostOf(address: String?): String? = httpUrl(address)?.let { URI(it).host?.lowercase() }

    /**
     * Whether [host] (as [hostOf] gives it) may point into the user's own machine or network: `localhost` and names
     * under `.localhost` or `.local`, names without a dot, and every address written as an IP number (which covers
     * loopback, private-network and link-local addresses in any spelling the parser accepts). Links to these always
     * show their host.
     */
    fun isLocalHost(host: String): Boolean {
        val name = host.lowercase().removeSuffix(".")
        return name == "localhost" || name.endsWith(".localhost") || name.endsWith(".local") ||
            '.' !in name || name.startsWith("[") || name.all { it.isDigit() || it == '.' }
    }

    /** Longest address accepted; longer ones are treated as not a link. */
    const val MAX_URL_LENGTH: Int = 4096
}
