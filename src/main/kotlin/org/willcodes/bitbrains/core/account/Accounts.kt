package org.willcodes.bitbrains.core.account

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketRemote
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.User
import java.time.Instant

/** Whether an account's token can be used. */
internal enum class AccountStatus {
    /** The token was accepted the last time it was used or checked. */
    ACTIVE,

    /**
     * Bitbucket refused the token (expired or revoked), or for this session the IDE's password storage did not
     * return it; the user must sign in again (or the token come back) before the account is used.
     */
    NEEDS_SIGN_IN,
}

/**
 * A Bitbucket account added in the settings, as the UI lists it.
 *
 * - [user] is who the token belongs to, as read when the account was added or last checked.
 * - [grantedScopes] is empty when Bitbucket did not report them; [tokenExpiresAt] is null when it reports no expiry.
 * - [server] is the Bitbucket the account belongs to, named by every account (an account stored before servers were
 *   recorded loads as Cloud). The same user name on two servers is two accounts.
 * - [sshHosts] are the hosts the user named, in that order, on which a Data Center server takes git over ssh besides
 *   the host of its web address; always empty on Cloud.
 * - [capabilities] says what that server offers; views decide what to show from it, never from [server].
 */
internal data class BitbucketAccount(
    val id: AccountId,
    val user: User,
    val grantedScopes: Set<String>,
    val status: AccountStatus = AccountStatus.ACTIVE,
    val tokenExpiresAt: Instant? = null,
    val server: ServerAddress,
    val sshHosts: List<SshHost> = emptyList(),
) {
    val capabilities: ServerCapabilities get() = ServerCapabilities.of(server)
}

/**
 * A stored account this version cannot read: damaged, written by a newer version, or stored for more than one server so
 * that it does not say where its token belongs. [key] tells it from the others; [id] names its token in the credential
 * store, or is null when even that cannot be read; [name] is the user's name as stored, if any (outside text).
 * [onServer] is true when any of what is stored for it names a server other than Bitbucket Cloud.
 */
internal data class UnreadableAccount(val key: String, val id: AccountId?, val name: String?, val onServer: Boolean = false)

private val NONE_UNREADABLE: StateFlow<List<UnreadableAccount>> = MutableStateFlow(emptyList())

/**
 * The accounts added in the settings. An application service.
 *
 * [accounts] changes whenever an account is added, removed, or changes status; an account missing from it is
 * signed out, so anything keyed by its id (sessions, clients, caches) should be released.
 *
 * Accounts on Bitbucket Data Center servers are listed only while the user has support for them turned on. Turned off,
 * they are missing from [accounts] and [unreadable] exactly as if signed out, but stay in [stored].
 */
internal interface AccountRegistry {
    val accounts: StateFlow<List<BitbucketAccount>>

    /** Stored accounts that could not be read. They are used for nothing; the user can look at them and remove them. */
    val unreadable: StateFlow<List<UnreadableAccount>> get() = NONE_UNREADABLE

    /**
     * The ids of the readable accounts in the settings, listed in [accounts] or not. What is kept on disk for an account
     * is deleted only when the account leaves this set, never because it is not listed for now.
     */
    val stored: StateFlow<Set<AccountId>>

    /** The account with [id], or null when it is not (or no longer) signed in. */
    fun find(id: AccountId): BitbucketAccount? = accounts.value.firstOrNull { it.id == id }
}

/**
 * Which Bitbucket repository a project works with, and through which account.
 *
 * - [remote] is the first of the project's Bitbucket remotes that an account can use: git roots ordered by path,
 *   and within a root the remote named `origin` first, then the others in git's order. A Bitbucket Cloud remote is
 *   used by Cloud accounts only; a Data Center remote only by accounts of a server on the remote's host, or of one that
 *   takes ssh there, as named for any of its accounts ([BitbucketAccount.sshHosts]).
 * - [account] is chosen among those accounts, whatever their status, in this order: the project's default
 *   account; an account whose nickname is the user name in the remote's https URL; an account whose nickname is
 *   the remote's workspace (without the `~` of a personal project); the first account in the order they were
 *   added, accounts of a server whose context path the remote's address names first. An account that needs to
 *   sign in again stays the target (its reads fail with `Unauthorized` until it signs in), so the project never
 *   moves to another account on its own. Only when accounts of several servers on the remote's host could be meant
 *   is the repository read through them to see which server has it; otherwise nothing is asked and whether the
 *   account can read the repository is learned from the first request.
 * - [candidates] are all of the project's Bitbucket remotes in that order, so views can say which one was chosen.
 */
internal data class RepositoryTarget(val account: AccountId, val remote: BitbucketRemote, val candidates: List<BitbucketRemote>) {
    init {
        require(remote in candidates) { "The chosen remote must be one of the candidates" }
    }

    val repository: RepoRef get() = remote.repository
}

/** Where resolving a project's repository stands, so views can show the right empty state. */
internal sealed interface RepositoryState {
    /** The project's git remotes have not been read yet. */
    data object Unknown : RepositoryState

    /** The project has no Bitbucket Cloud remote and no remote on a host of a signed-in Data Center server. */
    data object NoBitbucketRemote : RepositoryState

    /**
     * The project has Bitbucket remotes ([candidates], in the order they are tried) but no account of their server
     * has been added. An account that needs to sign in again still resolves (see [RepositoryTarget]).
     */
    data class NoUsableAccount(val candidates: List<BitbucketRemote>) : RepositoryState

    /** The repository and account the project uses. */
    data class Resolved(val target: RepositoryTarget) : RepositoryState
}

/**
 * Resolves a project's Bitbucket repository from its git remotes and the signed-in accounts. A project service.
 *
 * [target] is null when the project has no Bitbucket remote or no account has been added, and changes
 * when remotes, accounts or the project's default account change.
 *
 * [state] says why there is no target: it starts as [RepositoryState.Unknown] and leaves it once the remotes have
 * been read. [target] is null in every state but [RepositoryState.Resolved], whose target it equals.
 */
internal interface RepositoryResolver {
    val target: StateFlow<RepositoryTarget?>

    val state: StateFlow<RepositoryState>
}
