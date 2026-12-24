package org.willcodes.bitbrains.core.account

import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress
import java.net.IDN

/**
 * A host a Bitbucket Data Center server takes git over ssh on, other than the one of its web address. The user names
 * these for each account; neither a server nor an agent can add one.
 *
 * [host] is always plain ASCII in lower case, written as [ServerAddress] writes hosts: a name with other characters
 * is held, and shown, in its `xn--` form, so it can never pass for the name it looks like. Without a [port] the entry
 * stands for the host on any port.
 */
@ConsistentCopyVisibility
internal data class SshHost private constructor(val host: String, val port: Int?) {
    /** `host` or `host:port`, for display and storage; [of] reads it back. */
    val text: String get() = if (port == null) host else "$host:$port"

    /**
     * [text], a long one shortened in the middle for a button or link: its end stays, since the end of a host name says
     * whose host it is, and so does the port. The whole [text] must be shown beside it.
     */
    val shortText: String get() = if (text.length <= MAX_SHORT) text else text.take(SHORT_START) + "\u2026" + text.takeLast(MAX_SHORT - SHORT_START - 1)

    /** [text] in pieces short enough for one line of a notification each, which does not break a long word itself. */
    val lines: List<String> get() = text.chunked(MAX_LINE)

    /**
     * True when an ssh address on [remoteHost] and [remotePort] (null when it names none, so ssh's own) is on this
     * host.
     */
    fun covers(remoteHost: String, remotePort: Int?): Boolean = host == remoteHost && (port == null || port == (remotePort ?: DEFAULT_PORT))

    override fun toString(): String = text

    companion object {
        /** The port ssh uses when an address names none. */
        private const val DEFAULT_PORT = 22

        private const val MAX_LINE = 40
        private const val MAX_SHORT = 30
        private const val SHORT_START = 8

        /** The longest name, and the longest part of one between dots, that the domain name system has. */
        private const val MAX_NAME = 253
        private const val MAX_LABEL = 63

        private val ASCII_NAME = Regex("""[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9.])?""")
        private val IPV6 = Regex("""\[[0-9A-Fa-f:.]+]""")
        private val HOST_AND_PORT = Regex("""(\[[^]]*]|[^:]*)(?::([0-9]{1,5}))?""")

        /**
         * The entry for [host] and [port]; null when the host is not a usable name or address, is Bitbucket Cloud's, or
         * the port is out of range.
         */
        fun of(host: String, port: Int?): SshHost? {
            if (port != null && port !in 1..65535) return null
            val ascii = asciiOf(host) ?: return null
            return ServerAddress.dataCenter("https://$ascii")?.let { SshHost(it.host, port) }
        }

        /** Reads [text]; null for anything else. */
        fun of(text: String): SshHost? {
            val (host, port) = HOST_AND_PORT.matchEntire(text)?.destructured ?: return null
            return of(host, port.toIntOrNull())
        }

        /**
         * [host] in ASCII; null when it holds anything but letters, digits, `-` and `.`, or is not a
         * valid name, one that is too long included.
         */
        fun asciiOf(host: String): String? {
            if (IPV6.matches(host)) return host
            val ascii = if (host.all { it.code < 128 }) host else {
                // Characters the conversion would drop or turn into a dot are refused, not converted.
                if (!host.codePoints().allMatch { it == '-'.code || it == '.'.code || Character.isLetterOrDigit(it) || Character.getType(it) == Character.NON_SPACING_MARK.toInt() }) return null
                try {
                    IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES)
                } catch (_: IllegalArgumentException) {
                    return null
                }
            }
            val name = ascii.removeSuffix(".")
            return ascii.takeIf { ASCII_NAME.matches(it) && name.length <= MAX_NAME && name.split('.').all { label -> label.length <= MAX_LABEL } }
        }
    }
}

/**
 * The `ssh://` clone addresses a server offers on hosts other than its own. git is sent to one only when its host is
 * among the account's [SshHost]s.
 */
internal object OfferedSshUrls {
    private val SSH = Regex("""(?i)ssh://(?:([A-Za-z0-9._~][A-Za-z0-9._~-]*)@)?(\[[^]]*]|[^/@:?#\\\[\]\s]+)(?::([0-9]{1,5}))?(/[^/@:?#\\\s]+/[^/@:?#\\\s]+)""")

    /**
     * [href] as an address of [repository], its host written as [SshHost] writes it, so the host shown is exactly the
     * one git would be sent to; null when it is not an `ssh://` address of that repository.
     */
    fun normalised(href: String, repository: RepoRef): String? {
        val (user, host, port, path) = SSH.matchEntire(href)?.destructured ?: return null
        val onHost = SshHost.of(host, port.toIntOrNull()) ?: return null
        val url = "ssh://" + (if (user.isEmpty()) "" else "$user@") + onHost.text + path
        return url.takeIf { DataCenterRemoteUrls.parseRemote(it)?.repository == repository }
    }

    /**
     * The host, and the port when it names one, of the ssh address [url]; null when it is not a Data Center ssh
     * address.
     */
    fun hostOf(url: String): SshHost? = DataCenterRemoteUrls.parseRemote(url)?.takeIf { it.isSsh }?.let { SshHost.of(it.host, it.port) }
}

/** Reads the ssh host out of what the user types or pastes. */
internal object SshHostInput {
    /** Why a text was refused. */
    enum class Problem {
        /** Nothing was entered. */
        EMPTY,

        /** It holds control, direction or invisible characters. */
        CHARACTERS,

        /** A part starts with `-`, which git and ssh read as an option. */
        OPTION,

        /** A web (http) address. */
        WEB_ADDRESS,

        /** None of the forms read. */
        FORM,

        /** The host is not a valid name or address. */
        HOST,

        /** The host is Bitbucket Cloud's own. */
        CLOUD_HOST,

        /** The port is outside 1 to 65535. */
        PORT,
    }

    sealed interface Result {
        data class Read(val host: SshHost) : Result

        data class Refused(val problem: Problem) : Result
    }

    private const val HOST = """(\[[^]]*]|[^\s/@:?#\\\[\]"'`$;|&<>()]+)"""
    private const val USER = """(?:[A-Za-z0-9._~][A-Za-z0-9._~-]*@)?"""
    private const val SEGMENT = """[A-Za-z0-9._~][A-Za-z0-9._~-]*"""
    private const val NUMBER = """([0-9]+)"""

    private val BARE = Regex("""$HOST(?::$NUMBER)?""")
    private val SSH_URL = Regex("""(?i)ssh://$USER$HOST(?::$NUMBER)?(?:/$SEGMENT)*/?""")

    /** The short form always names a user here: without one, `host:x/y` could as well be a scheme or a port. */
    private val SHORT = Regex("""$SEGMENT@$HOST:(?![0-9]+/)$SEGMENT/$SEGMENT/?""")
    private val FOLDER = Regex("""[^\s"'`$;|&<>()]+""")

    /**
     * The host and port in [text]: a host with or without a port, an `ssh://` address, `user@host:project/repo.git`,
     * or `git clone` of one of the two addresses, with or without a folder. Everything else in it is ignored; a text
     * that is not entirely one of these is refused rather than guessed at.
     */
    fun read(text: String): Result {
        val trimmed = text.trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
        if (trimmed.isEmpty()) return Result.Refused(Problem.EMPTY)
        if (trimmed.codePoints().anyMatch(::isHidden)) return Result.Refused(Problem.CHARACTERS)
        val words = trimmed.split(' ').filter { it.isNotEmpty() }
        if (words.any { it.startsWith("-") || "://-" in it || "@-" in it }) return Result.Refused(Problem.OPTION)
        val isCommand = words.size in 3..4 && words[0] == "git" && words[1] == "clone"
        if (isCommand && words.size == 4 && !FOLDER.matches(words[3])) return Result.Refused(Problem.FORM)
        if (!isCommand && words.size != 1) return Result.Refused(Problem.FORM)
        val address = if (isCommand) words[2] else words[0]
        if (address.startsWith("http://", ignoreCase = true) || address.startsWith("https://", ignoreCase = true)) return Result.Refused(Problem.WEB_ADDRESS)
        val match = SSH_URL.matchEntire(address)
            ?: SHORT.matchEntire(address)
            ?: BARE.matchEntire(address).takeUnless { isCommand }
            ?: return Result.Refused(Problem.FORM)
        return hostOf(match.groupValues[1], match.groupValues.getOrElse(2) { "" })
    }

    private fun hostOf(host: String, port: String): Result {
        val number = if (port.isEmpty()) null else port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return Result.Refused(Problem.PORT)
        SshHost.of(host, number)?.let { return Result.Read(it) }
        val isCloud = SshHost.asciiOf(host)?.let { ServerAddress.problemOf("https://$it") } == ServerAddress.Problem.CLOUD_HOST
        return Result.Refused(if (isCloud) Problem.CLOUD_HOST else Problem.HOST)
    }

    /**
     * Characters that are not seen as what they are: controls, line and paragraph separators, direction and other
     * format marks.
     */
    private fun isHidden(codePoint: Int): Boolean = when (Character.getType(codePoint).toByte()) {
        Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
        Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
        -> true
        Character.SPACE_SEPARATOR -> codePoint != ' '.code
        else -> false
    }
}
