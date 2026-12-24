package org.willcodes.bitbrains.core.account.impl

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.RepositoryState
import org.willcodes.bitbrains.core.account.RepositoryTarget
import org.willcodes.bitbrains.core.account.ServerRemoteUrls
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketRemote
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress
import java.util.Locale

/**
 * A git remote as read from the project: the path of its git root, its name and URLs in git's order.
 * URLs may embed credentials, so [toString] leaves them out.
 */
internal class GitRemoteUrls(val root: String, val name: String, val urls: List<String>) {
    override fun equals(other: Any?): Boolean = other is GitRemoteUrls && root == other.root && name == other.name && urls == other.urls

    override fun hashCode(): Int = (root.hashCode() * 31 + name.hashCode()) * 31 + urls.hashCode()

    override fun toString(): String = "GitRemoteUrls($root, $name)"
}

/**
 * A Bitbucket remote, the [servers] it may belong to (most likely first) and the user name its https URL names, if
 * any; used only to pick an account. [toString] leaves the user name out, since people sometimes put a token there.
 */
internal data class Candidate(val remote: BitbucketRemote, val userName: String?, val servers: List<ServerAddress>) {
    override fun toString(): String = "Candidate(remote=$remote, servers=$servers)"
}

/**
 * Whether [account] can read [repository]: true or false when its server answered, null when that could not be
 * learned (no client for the server yet, no network, a token that needs signing in again).
 */
internal typealias RepositoryCheck = suspend (account: AccountId, repository: RepoRef) -> Boolean?

/** Maps a project's git remotes and the signed-in accounts to the repository and account the project uses. */
internal object RepositoryResolution {
    private const val ORIGIN = "origin"
    private const val PERSONAL_PREFIX = "~"

    /**
     * The project's Bitbucket remotes, in the order they are tried: git roots ordered by path; within a root the
     * remote named `origin` first, then the rest in git's order. A remote counts when any of its URLs is a
     * Bitbucket Cloud URL, a Data Center URL on the host of the server of one of [accounts], or an ssh URL on a host
     * named for one of them; the first such URL decides its repository and servers. Duplicates (the same name,
     * repository and servers in several git roots) appear once.
     */
    fun candidates(remotes: List<GitRemoteUrls>, accounts: Collection<BitbucketAccount>): List<Candidate> =
        remotes.withIndex()
            .sortedWith(compareBy({ it.value.root }, { if (it.value.name == ORIGIN) 0 else 1 }, { it.index }))
            .mapNotNull { (_, remote) ->
                if (remote.name.isBlank()) return@mapNotNull null
                remote.urls.firstNotNullOfOrNull { ServerRemoteUrls.matchAccounts(it, accounts) }
                    ?.let { Candidate(BitbucketRemote(remote.name, it.repository), it.userName, it.servers) }
            }
            .distinctBy { it.remote to it.servers }

    /**
     * Where resolution stands for [candidates]. The first candidate with an account of one of its servers is used;
     * accounts of other servers are never chosen for it. Among its accounts, whatever their status, the choice is,
     * in order: [defaultAccount]; an account whose nickname is the candidate's https user name; an account whose
     * nickname is its workspace (without a personal project's `~`); the first by the candidate's server order,
     * then in the order added. An account that needs to sign in again stays chosen, so a refused or unreadable
     * token never moves the project to another account.
     */
    fun resolve(candidates: List<Candidate>, accounts: List<BitbucketAccount>, defaultAccount: AccountId?): RepositoryState {
        if (candidates.isEmpty()) return RepositoryState.NoBitbucketRemote
        val remotes = candidates.map { it.remote }
        for (candidate in candidates) {
            val account = choose(candidate, eligible(candidate, accounts), defaultAccount) ?: continue
            return RepositoryState.Resolved(RepositoryTarget(account.id, candidate.remote, remotes))
        }
        return RepositoryState.NoUsableAccount(remotes)
    }

    /**
     * [resolve], and then, when the chosen remote may belong to accounts of more than one server and neither the
     * project's default account nor a name decided, asks [check] for one account of each server, in the server
     * order, and takes the first whose server has the repository. When no server says so the order decides.
     */
    suspend fun resolveChecked(candidates: List<Candidate>, accounts: List<BitbucketAccount>, defaultAccount: AccountId?, check: RepositoryCheck): RepositoryState {
        val state = resolve(candidates, accounts, defaultAccount)
        val target = (state as? RepositoryState.Resolved)?.target ?: return state
        val candidate = candidates.first { it.remote == target.remote }
        val eligible = eligible(candidate, accounts)
        if (eligible.map { it.server }.distinct().size < 2 || decidedByName(candidate, eligible, defaultAccount) != null) return state
        val perServer = candidate.servers.mapNotNull { server -> eligible.firstOrNull { it.server == server } }
        val confirmed = perServer.firstOrNull { check(it.id, candidate.remote.repository) == true } ?: return state
        return RepositoryState.Resolved(target.copy(account = confirmed.id))
    }

    /**
     * The state, updated whenever the remotes, the accounts or the default account change. Remotes are matched to
     * the servers and ssh hosts of the accounts; [check] is asked only as [resolveChecked] says.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun states(
        remotes: Flow<List<GitRemoteUrls>>,
        accounts: Flow<List<BitbucketAccount>>,
        defaultAccount: Flow<AccountId?>,
        check: RepositoryCheck = { _, _ -> null },
    ): Flow<RepositoryState> =
        combine(remotes, accounts, defaultAccount) { r, a, d -> Triple(r, a, d) }
            .distinctUntilChanged()
            .mapLatest { (r, a, d) -> resolveChecked(candidates(r, a), a, d, check) }
            .distinctUntilChanged()

    /** The accounts of [candidate]'s servers, by server order and then in the order added. */
    private fun eligible(candidate: Candidate, accounts: List<BitbucketAccount>): List<BitbucketAccount> =
        accounts.filter { it.server in candidate.servers }.sortedBy { candidate.servers.indexOf(it.server) }

    private fun choose(candidate: Candidate, eligible: List<BitbucketAccount>, defaultAccount: AccountId?): BitbucketAccount? =
        decidedByName(candidate, eligible, defaultAccount) ?: eligible.firstOrNull()

    private fun decidedByName(candidate: Candidate, eligible: List<BitbucketAccount>, defaultAccount: AccountId?): BitbucketAccount? =
        eligible.firstOrNull { it.id == defaultAccount }
            ?: candidate.userName?.let { user -> eligible.firstOrNull { sameName(it.user.nickname, user) } }
            ?: eligible.firstOrNull { sameName(it.user.nickname, candidate.remote.repository.workspace.removePrefix(PERSONAL_PREFIX)) }

    private fun sameName(nickname: String?, name: String): Boolean =
        !nickname.isNullOrBlank() && nickname.lowercase(Locale.ROOT) == name.lowercase(Locale.ROOT)
}
