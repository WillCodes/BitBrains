package org.willcodes.bitbrains.git.impl

import org.willcodes.bitbrains.core.account.BitbucketRemoteUrls
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.OfferedSshUrls
import org.willcodes.bitbrains.core.account.ServerRemoteUrls
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.account.hasScheme
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.ServerAddress

/** How a repository is cloned and its remote reached. */
internal enum class CloneProtocol { HTTPS, SSH }

/**
 * Where git may be sent for a repository: [url], or null when the only way is an ssh host the user has not named for
 * the account. [offered] are such hosts, as the server gives them, while it gives no address git may be sent to.
 * [named] is the host of [url] when it is one the user named rather than the server's own, for showing it.
 */
internal data class CloneAddress(val url: String?, val offered: List<SshHost> = emptyList(), val named: SshHost? = null)

/**
 * The git URLs of repositories on Bitbucket Cloud and on Bitbucket Data Center servers. They never hold a user name, a
 * password or a token: over HTTPS the IDE's git integration asks for the credentials when Bitbucket wants them, and
 * keeps them in the IDE's password storage, so nothing secret reaches the URL, the remote's configuration or a command
 * line.
 */
internal object CloneUrls {
    /** The port a Data Center server takes git over ssh on, unless its administrator chose another. */
    private const val DATA_CENTER_SSH_PORT = 7999

    /** At most this many hosts a server offers are put to the user. */
    private const val MAX_OFFERED = 3

    /**
     * Where [repository] is cloned from over [protocol] on [server], whose account takes ssh on [sshHosts] too: the
     * server's own address when it gave one, which knows the port its administrator chose, otherwise the usual one.
     *
     * Over ssh to a Data Center server a host the user named goes first, with the address the server gave on it or, when
     * it gave none there, the usual one: the user names a host because the server's own address does not say it. Then
     * comes an address on the server's own host. A server that gives only addresses on other hosts gets none guessed.
     * An address built on a named host without a port leaves the port to ssh, except on the server's own host, where it
     * is Data Center's usual one.
     */
    fun addressOf(repository: Repository, protocol: CloneProtocol, server: ServerAddress, sshHosts: List<SshHost>): CloneAddress {
        val own = repository.cloneUrls.firstOrNull { protocolOf(it) == protocol }
        if (protocol == CloneProtocol.HTTPS || server !is ServerAddress.DataCenter) return CloneAddress(own ?: of(repository.ref, protocol, server))
        val given = (repository.cloneUrls + repository.otherSshUrls).mapNotNull { url -> OfferedSshUrls.hostOf(url)?.let { url to it } }
        given.firstOrNull { (_, at) -> isNamed(at, sshHosts) }?.let { (url, at) ->
            return CloneAddress(url, named = at.takeUnless { it.host == server.host })
        }
        val offered = if (own != null) emptyList() else given.map { it.second }.distinct().take(MAX_OFFERED)
        val first = sshHosts.firstOrNull()
        if (first == null) return CloneAddress(own ?: if (offered.isEmpty()) of(repository.ref, protocol, server) else null, offered)
        if (first.port == null && first.host == server.host) return CloneAddress(own ?: of(repository.ref, protocol, server), offered)
        return CloneAddress("ssh://git@${first.text}/${repository.ref.workspace}/${repository.ref.slug}.git", offered, named = first)
    }

    private fun isNamed(host: SshHost, sshHosts: Collection<SshHost>): Boolean = sshHosts.any { it.covers(host.host, host.port) }

    /**
     * True when [url] may be handed to git as an address: http(s) or ssh, or Bitbucket Cloud's own short ssh form. One
     * git could read as an option, or that names a local path or a helper program, is never passed on.
     */
    fun isSafeForGit(url: String): Boolean = NETWORK_URL.matches(url) ||
        (CLOUD_SHORT_SSH.any(url::startsWith) && BitbucketRemoteUrls.parseRemote(url) != null)

    /** The flag inside the pattern ignores case in ASCII only; the option would let other letters pass for these. */
    private val NETWORK_URL = Regex("""(?i)(?:https?|ssh)://(?!-)(?:[^/@\s]*@(?!-))?[^/@\s][^@\s]*""")
    private val CLOUD_SHORT_SSH = listOf("git@${BitbucketRemoteUrls.SSH_HOST}:", "git@${BitbucketRemoteUrls.HOST}:")

    /** The usual URL [repository], on [server], is cloned from over [protocol]. */
    fun of(repository: RepoRef, protocol: CloneProtocol, server: ServerAddress = ServerAddress.Cloud): String = when (server) {
        ServerAddress.Cloud -> when (protocol) {
            CloneProtocol.HTTPS -> "https://${BitbucketRemoteUrls.HOST}/${repository.workspace}/${repository.slug}.git"
            CloneProtocol.SSH -> "git@${BitbucketRemoteUrls.SSH_HOST}:${repository.workspace}/${repository.slug}.git"
        }
        is ServerAddress.DataCenter -> when (protocol) {
            CloneProtocol.HTTPS -> "${server.baseUrl}/scm/${repository.workspace}/${repository.slug}.git"
            CloneProtocol.SSH -> "ssh://git@${server.host}:$DATA_CENTER_SSH_PORT/${repository.workspace}/${repository.slug}.git"
        }
    }

    private fun protocolOf(url: String): CloneProtocol =
        if (url.hasScheme("https") || url.hasScheme("http")) CloneProtocol.HTTPS else CloneProtocol.SSH

    /**
     * The protocol to offer first: the one the user chose last time ([remembered]) when there is one, otherwise the
     * one the remotes among [remoteUrls] on Bitbucket Cloud or belonging to one of [accounts] use (SSH when any of
     * them does), otherwise HTTPS.
     */
    fun suggested(remoteUrls: Collection<String>, remembered: CloneProtocol?, accounts: Collection<BitbucketAccount> = emptyList()): CloneProtocol {
        if (remembered != null) return remembered
        val bitbucket = remoteUrls.map { it.trim() }.filter { ServerRemoteUrls.matchAccounts(it, accounts) != null }
        return if (bitbucket.any { protocolOf(it) == CloneProtocol.SSH }) CloneProtocol.SSH else CloneProtocol.HTTPS
    }

    /** The folder name a clone of [repository] gets by default: its slug, as git itself would name it. */
    fun directoryName(repository: RepoRef): String = repository.slug
}
