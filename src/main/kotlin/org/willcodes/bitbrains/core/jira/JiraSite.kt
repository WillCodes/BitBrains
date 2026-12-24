package org.willcodes.bitbrains.core.jira

import java.net.URI
import java.net.URISyntaxException

/**
 * A Jira Cloud site the user configured: always `https`, on the default port, with a host name of ASCII letters,
 * digits, hyphens and dots, and nothing else in its address (no user name or password, path, query or fragment).
 * The Jira token is only ever sent to [host].
 */
internal class JiraSite private constructor(
    /** The site's host name, lower case, such as `sample-site.atlassian.example`. */
    val host: String,
) {
    /** The site's address, `https://host`, without a trailing slash. */
    val address: String get() = "https://$host"

    /** The address of [key]'s page on the site, for the browser. */
    fun issueAddress(key: IssueKey): String = "$address/browse/${key.value}"

    /**
     * The issue key whose page [address] is on this site ([issueAddress]), or null for any other address. Matches the
     * address exactly, apart from the letter case of the scheme and the host.
     */
    fun issueKeyOf(address: String): IssueKey? {
        val prefix = "${this.address}/browse/"
        if (!address.regionMatches(0, prefix, 0, prefix.length, ignoreCase = true)) return null
        return IssueKey.parse(address.substring(prefix.length))
    }

    /** Whether [uri] is on this site: `https`, this host, the default port, and no user name or password. */
    fun owns(uri: URI): Boolean =
        uri.scheme.equals("https", ignoreCase = true) && uri.host?.lowercase() == host && (uri.port == -1 || uri.port == HTTPS_PORT) &&
            uri.rawUserInfo == null

    override fun equals(other: Any?): Boolean = other is JiraSite && other.host == host

    override fun hashCode(): Int = host.hashCode()

    override fun toString(): String = address

    /** Why a site address was refused. */
    enum class Problem { EMPTY, NOT_HTTPS, CREDENTIALS, NOT_A_SITE, INVALID }

    /** The result of reading a site address: the site, or why it is not one. */
    sealed interface Parsed {
        data class Valid(val site: JiraSite) : Parsed

        data class Invalid(val problem: Problem) : Parsed
    }

    companion object {
        private const val HTTPS_PORT = 443
        private const val MAX_HOST_LENGTH = 253
        private val LABEL = Regex("""[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?""")

        /** The site at [text], or null when it is not a valid site address; see [parse]. */
        fun of(text: String?): JiraSite? = (parse(text) as? Parsed.Valid)?.site

        /**
         * Reads a site address as the user typed it, such as `https://sample-site.atlassian.example` (a trailing slash
         * is accepted). Refuses anything that is not `https` ([Problem.NOT_HTTPS]), that names a user or password
         * ([Problem.CREDENTIALS]), that has a port other than 443, a path, query or fragment ([Problem.NOT_A_SITE]),
         * or whose host is not a plain ASCII name with at least one dot ([Problem.INVALID]).
         */
        fun parse(text: String?): Parsed {
            val trimmed = text?.trim().orEmpty()
            if (trimmed.isEmpty()) return Parsed.Invalid(Problem.EMPTY)
            if (trimmed.any { it.code <= 0x20 || it.code == 0x7F || it == '\\' }) return Parsed.Invalid(Problem.INVALID)
            val uri = try {
                URI(trimmed)
            } catch (_: URISyntaxException) {
                return Parsed.Invalid(if (trimmed.contains('@')) Problem.CREDENTIALS else Problem.INVALID)
            }
            val scheme = uri.scheme?.lowercase() ?: return Parsed.Invalid(Problem.NOT_HTTPS)
            if (scheme != "https") return Parsed.Invalid(Problem.NOT_HTTPS)
            if (uri.isOpaque) return Parsed.Invalid(Problem.INVALID)
            if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return Parsed.Invalid(Problem.CREDENTIALS)
            val host = uri.host?.lowercase() ?: return Parsed.Invalid(Problem.INVALID)
            if (uri.port != -1 && uri.port != HTTPS_PORT) return Parsed.Invalid(Problem.NOT_A_SITE)
            val path = uri.rawPath.orEmpty()
            if ((path.isNotEmpty() && path != "/") || uri.rawQuery != null || uri.rawFragment != null) return Parsed.Invalid(Problem.NOT_A_SITE)
            if (!isHostName(host)) return Parsed.Invalid(Problem.INVALID)
            return Parsed.Valid(JiraSite(host.removeSuffix(".")))
        }

        private fun isHostName(host: String): Boolean {
            val name = host.removeSuffix(".")
            if (name.length > MAX_HOST_LENGTH || !name.contains('.')) return false
            val labels = name.split('.')
            // A host written as an IP number is not a Jira Cloud site.
            if (labels.last().all { it.isDigit() }) return false
            return labels.all { LABEL.matches(it) }
        }
    }
}
