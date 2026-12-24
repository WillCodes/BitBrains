package org.willcodes.bitbrains.core.account

import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress

/**
 * True when this address is of [scheme], compared in ASCII only: `\u017Fsh` is not `ssh`, though case folding makes it
 * so.
 */
internal fun String.hasScheme(scheme: String): Boolean =
    startsWith("$scheme://", ignoreCase = true) && take(scheme.length).all { it.code < 128 }

/**
 * Recognises git remote URLs of Bitbucket Data Center repositories, in these forms, each with or without a trailing
 * `.git` or `/`, the project key in any case (`PROJ`, or `~user` for a personal project):
 *
 * - `http[s]://[user[:password]@]host[:port][/context]/scm/PROJ/repo`
 * - `ssh://[user@]host[:port]/PROJ/repo` (the server's ssh port, 7999 by default)
 * - `[user@]host:PROJ/repo` (scp-like)
 *
 * Parsing alone says nothing about which server a remote belongs to; [ServerRemoteUrls] matches the host to a
 * signed-in server. Bitbucket Cloud's own hosts never parse here, query strings, fragments and extra segments are
 * refused, and hosts are compared in ASCII lower case only.
 */
internal object DataCenterRemoteUrls {
    private const val USER = """[A-Za-z0-9._~-]+"""
    private const val PASSWORD = """[A-Za-z0-9._~!$&'()*+,;=%:-]*"""
    private const val PORT = """[0-9]{1,5}"""
    private const val HOST = """(\[[0-9A-Fa-f:.]+\]|[^/@:?#\\\[\]\s]+)"""
    private const val KEY = """(~?[A-Za-z0-9._-]+)"""
    private const val SLUG = """([A-Za-z0-9._-]+)"""
    private const val CONTEXT = """((?:/[A-Za-z0-9._~-]+)*?)"""

    private val HTTP = Regex(
        """(?:https?)://(?:([A-Za-z0-9._~!$&'()*+,;=%-]+)(?::$PASSWORD)?@)?$HOST(?::$PORT)?$CONTEXT/scm/$KEY/$SLUG/?""",
        RegexOption.IGNORE_CASE,
    )
    private val SSH = Regex("""ssh://(?:$USER@)?$HOST(?::($PORT))?/$KEY/$SLUG/?""", RegexOption.IGNORE_CASE)
    private val SCP = Regex("""(?:$USER@)?$HOST:(?!/)$KEY/$SLUG/?""")

    /**
     * A recognised remote: the [host] (normalised as server addresses are), the [repository] (project key in lower
     * case), the [contextPath] written before `/scm` in an http address (null for ssh), and for http addresses the
     * user name before the host (never the password). [port] is the one an `ssh://` address names, else null.
     * [toString] leaves the user name out, since people sometimes put a token in that place.
     */
    data class ParsedRemote(val host: String, val repository: RepoRef, val contextPath: String?, val userName: String?, val port: Int? = null) {
        val isSsh: Boolean get() = contextPath == null

        override fun toString(): String = "ParsedRemote($host, $repository)"
    }

    /** The remote [url] names, or null when it is not in a recognised form. */
    fun parseRemote(url: String): ParsedRemote? {
        val text = url.trim()
        HTTP.matchEntire(text)?.let { match ->
            val (user, host, context, key, slug) = match.destructured
            return build(host, key, slug, context.lowercase(), user.takeIf { it.isNotEmpty() })
        }
        SSH.matchEntire(text)?.let { match ->
            val (host, port, key, slug) = match.destructured
            return build(host, key, slug, contextPath = null, userName = null)?.copy(port = port.toIntOrNull())
        }
        val (host, key, slug) = SCP.matchEntire(text)?.destructured ?: return null
        return build(host, key, slug, contextPath = null, userName = null)
    }

    private fun build(host: String, key: String, slug: String, contextPath: String?, userName: String?): ParsedRemote? {
        if (!host.all { it.code < 128 }) return null
        // The server address rules normalise the host and refuse Cloud's own and anything malformed.
        val normal = ServerAddress.dataCenter("https://$host")?.host ?: return null
        val repository = RepoRef.of(key, slug.removeGitSuffix()) ?: return null
        return ParsedRemote(normal, repository, contextPath, userName)
    }

    private fun String.removeGitSuffix(): String = if (endsWith(".git", ignoreCase = true)) dropLast(4) else this
}

/**
 * Which Bitbucket a remote URL belongs to: Bitbucket Cloud (always recognised, by [BitbucketRemoteUrls]), or the
 * signed-in Data Center servers on the remote's host, where an ssh remote may also be on an [SshHost] the user named
 * for an account. A remote on any other host matches nothing, so no server is ever guessed from it.
 */
internal object ServerRemoteUrls {
    /**
     * A remote of [repository] that may belong to each of [servers], most likely first; [userName] is the user
     * name of an https address. [toString] leaves the user name out.
     */
    data class Match(val repository: RepoRef, val userName: String?, val servers: List<ServerAddress>) {
        init {
            require(servers.isNotEmpty()) { "A match names at least one server" }
        }

        override fun toString(): String = "Match($repository, $servers)"
    }

    /**
     * Matches [url] against Bitbucket Cloud and [servers]. A Data Center remote matches the servers in [servers] on
     * its host (the ssh port and the context path may differ from the server's web address); a server whose
     * context path the remote's http address names comes first, then the others in the order given. Null when the
     * URL is neither Cloud's nor on the host of one of [servers].
     */
    fun match(url: String, servers: Collection<ServerAddress>): Match? {
        BitbucketRemoteUrls.parseRemote(url)?.let { return Match(it.repository, it.userName, listOf(ServerAddress.Cloud)) }
        val parsed = DataCenterRemoteUrls.parseRemote(url) ?: return null
        val onHost = servers.filterIsInstance<ServerAddress.DataCenter>().distinct().filter { it.host == parsed.host }
        if (onHost.isEmpty()) return null
        val ordered = onHost.sortedBy { if (parsed.contextPath != null && it.contextPath.lowercase() == parsed.contextPath) 0 else 1 }
        return Match(parsed.repository, parsed.userName, ordered)
    }

    /**
     * [match] against the servers of [accounts], and for an ssh remote also against the ssh hosts named for each
     * account: a host named for one says where its server is, so the remote may belong to any account of that server.
     * Servers on the remote's host come first.
     */
    fun matchAccounts(url: String, accounts: Collection<BitbucketAccount>): Match? {
        val byServer = match(url, accounts.map { it.server })
        val byHost = accounts.filter { isOnSshHost(url, it.server, it.sshHosts) }
        if (byHost.isEmpty()) return byServer
        val repository = byServer?.repository ?: DataCenterRemoteUrls.parseRemote(url)?.repository ?: return null
        return Match(repository, userName = null, servers = (byServer?.servers.orEmpty() + byHost.map { it.server }).distinct())
    }

    /**
     * The repository [url] points at on [server], which takes ssh on [sshHosts] too ([sshHostsOf]); null when it is not
     * a remote of that server.
     */
    fun repositoryOn(url: String, server: ServerAddress, sshHosts: Collection<SshHost> = emptyList()): RepoRef? =
        match(url, listOf(server))?.takeIf { server in it.servers }?.repository
            ?: DataCenterRemoteUrls.parseRemote(url)?.repository?.takeIf { isOnSshHost(url, server, sshHosts) }

    /**
     * The ssh hosts named for any of [accounts] on [server]: where its remotes may be found. Where git is sent for an
     * account is decided by the hosts of that account alone.
     */
    fun sshHostsOf(server: ServerAddress, accounts: Collection<BitbucketAccount>): List<SshHost> =
        accounts.filter { it.server == server }.flatMap { it.sshHosts }.distinct()

    /** True when [url] is an ssh address on one of [sshHosts] of a Data Center [server]. */
    private fun isOnSshHost(url: String, server: ServerAddress, sshHosts: Collection<SshHost>): Boolean {
        if (server !is ServerAddress.DataCenter || sshHosts.isEmpty()) return false
        val remote = DataCenterRemoteUrls.parseRemote(url)?.takeIf { it.isSsh } ?: return false
        return sshHosts.any { it.covers(remote.host, remote.port) }
    }
}
