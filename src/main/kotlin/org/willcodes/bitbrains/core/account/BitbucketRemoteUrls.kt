package org.willcodes.bitbrains.core.account

import org.willcodes.bitbrains.core.model.RepoRef
import java.util.Locale

/**
 * Recognises git remote URLs of Bitbucket Cloud repositories. Only Cloud's own hosts match, compared in ASCII only:
 * [HOST] over https, and [SSH_HOST] or [HOST] over ssh. The forms, each with or without a trailing `.git` or `/`:
 *
 * - `https://[user[:password]@]bitbucket.org[:port]/workspace/repo`
 * - `ssh://[user@]ssh.bitbucket.org[:port]/workspace/repo`
 * - `[user@]ssh.bitbucket.org:workspace/repo` (scp-like)
 *
 * Anything else, including look-alike hosts (`bitbucket.org.example`, `example/bitbucket.org`, hosts with any
 * non-ASCII character such as a dotless i or a Kelvin sign), query strings, fragments, extra path segments and
 * characters URL parsers disagree about, is rejected rather than guessed.
 */
internal object BitbucketRemoteUrls {
    const val HOST: String = "bitbucket.org"

    /** The host new ssh addresses are written with; one with [HOST] is Bitbucket Cloud's too. */
    const val SSH_HOST: String = "ssh.bitbucket.org"

    private val HTTPS_HOSTS = setOf(HOST)
    private val SSH_HOSTS = setOf(SSH_HOST, HOST)

    private const val USER = """[A-Za-z0-9._~-]+"""
    private const val PASSWORD = """[A-Za-z0-9._~!$&'()*+,;=%:-]*"""
    private const val PORT = """[0-9]{1,5}"""
    private const val SEGMENT = """[A-Za-z0-9._-]+"""
    private const val TAIL = """($SEGMENT)/($SEGMENT)/?"""

    private val HTTPS = Regex("""https://(?:([A-Za-z0-9._~!$&'()*+,;=%-]+)(?::$PASSWORD)?@)?([^/@:?#\\\s]+)(?::$PORT)?/$TAIL""", RegexOption.IGNORE_CASE)
    private val SSH = Regex("""ssh://(?:($USER)@)?([^/@:?#\\\s]+)(?::$PORT)?/$TAIL""", RegexOption.IGNORE_CASE)
    private val SCP = Regex("""(?:($USER)@)?([^/@:?#\\\s]+):(?!/)$TAIL""")

    /**
     * A recognised remote: its repository and, for https remotes, the user name written before the host (never
     * the password, which is dropped). Over ssh the user is the transport user (`git`), so it is not kept.
     * [toString] leaves the user name out, since people sometimes put a token in that place.
     */
    data class ParsedRemote(val repository: RepoRef, val userName: String?) {
        override fun toString(): String = "ParsedRemote(repository=$repository)"
    }

    /** The repository [url] points at, or null when it is not a Bitbucket Cloud remote in a recognised form. */
    fun parse(url: String): RepoRef? = parseRemote(url)?.repository

    /** Like [parse], also keeping the https user name for matching the remote to an account. */
    fun parseRemote(url: String): ParsedRemote? {
        val text = url.trim()
        HTTPS.matchEntire(text)?.let { return build(it, HTTPS_HOSTS, keepUser = true) }
        val match = SSH.matchEntire(text) ?: SCP.matchEntire(text) ?: return null
        return build(match, SSH_HOSTS, keepUser = false)
    }

    private fun build(match: MatchResult, hosts: Set<String>, keepUser: Boolean): ParsedRemote? {
        val (user, host, workspace, slug) = match.destructured
        if (!isOneOf(hosts, host)) return null
        val repository = RepoRef.of(workspace, slug.removeGitSuffix()) ?: return null
        return ParsedRemote(repository, user.takeIf { keepUser && it.isNotEmpty() })
    }

    /** ASCII-only comparison: case folding of other scripts must not turn a look-alike into a real host. */
    private fun isOneOf(hosts: Set<String>, host: String): Boolean = host.all { it.code < 128 } && host.lowercase(Locale.ROOT) in hosts

    private fun String.removeGitSuffix(): String = if (endsWith(".git", ignoreCase = true)) dropLast(4) else this
}
