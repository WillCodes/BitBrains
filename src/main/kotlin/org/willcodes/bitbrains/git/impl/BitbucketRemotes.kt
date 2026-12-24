package org.willcodes.bitbrains.git.impl

import org.willcodes.bitbrains.core.account.ServerRemoteUrls
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress

/** A git remote of one git root, as read from the project. URLs may embed credentials, so [toString] leaves them out. */
internal class RootRemote(val root: String, val name: String, val urls: List<String>) {
    /**
     * The repository on [server] that the first of this remote's URLs belonging to that server points at, or null.
     * A Cloud remote belongs to Cloud only; a Data Center remote to a server on its host, or over ssh to the server
     * that takes ssh on one of [sshHosts].
     */
    fun repositoryOn(server: ServerAddress, sshHosts: Collection<SshHost> = emptyList()): RepoRef? =
        urls.firstNotNullOfOrNull { ServerRemoteUrls.repositoryOn(it, server, sshHosts) }

    override fun toString(): String = "RootRemote($root, $name)"
}

/** Finds where in the project's git roots a Bitbucket repository lives. */
internal object BitbucketRemotes {
    /**
     * The git root and remote for [repository] on [server], which takes ssh on [sshHosts] too: a remote named
     * [preferredName] (the one the project resolved to) when it points at the repository, otherwise the first remote
     * that does, roots in path order. A remote of another server with the same project and name never counts. Null
     * when no remote points at it.
     */
    fun locate(remotes: List<RootRemote>, repository: RepoRef, server: ServerAddress, preferredName: String?, sshHosts: Collection<SshHost> = emptyList()): RootRemote? {
        val matching = remotes.filter { it.repositoryOn(server, sshHosts) == repository }.sortedBy { it.root }
        return matching.firstOrNull { it.name == preferredName } ?: matching.firstOrNull()
    }

    /**
     * The name the current branch has on [remote]: the branch it tracks there, or its own name when it tracks
     * nothing on that remote. [upstream] is the tracked branch as `remote/branch`, or null.
     */
    fun branchOnRemote(local: String, upstream: String?, remote: String): String {
        val prefix = "$remote/"
        return if (upstream != null && upstream.startsWith(prefix) && upstream.length > prefix.length) upstream.removePrefix(prefix) else local
    }
}
