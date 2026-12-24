package org.willcodes.bitbrains.core.account

import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.ServerAddress

/** The outcome of checking a token and signing in with it. */
internal sealed interface SignInResult {
    /**
     * The token was accepted and stored. [added] is false when an existing account was re-authenticated, which
     * happens for the account named in the request and for any account of the same Bitbucket user.
     * [missingOptionalScopes] are the optional scopes the token lacks; the features needing them stay off.
     */
    data class Success(val account: BitbucketAccount, val added: Boolean, val missingOptionalScopes: List<OptionalScope>) : SignInResult

    /** Bitbucket refused the token: it is mistyped, expired or revoked. Nothing was stored. */
    data object InvalidToken : SignInResult

    /** The token lacks [scopes], each of them required. Nothing was stored. */
    data class MissingRequiredScopes(val scopes: List<String>) : SignInResult

    /** Bitbucket could not be reached; [description] names the failure without request details. Nothing was stored. */
    data class NetworkFailure(val description: String?) : SignInResult

    /** Re-authenticating an account with a token of a different Bitbucket user. Nothing was stored. */
    data object DifferentUser : SignInResult

    /** The account to re-authenticate was removed meanwhile. Nothing was stored. */
    data object AccountRemoved : SignInResult

    /** The server is reached over plain http and the user has not allowed the token to go there unencrypted. Nothing was sent. */
    data object PlainHttpNotAllowed : SignInResult

    /** The IDE's credential store refused to save the token. The account was not added or changed. */
    data object StorageFailure : SignInResult

    /** The server is older than the plugin supports; [message] names the version found. Nothing was stored. */
    data class ServerTooOld(val message: String) : SignInResult

    /**
     * The server did not say who the token belongs to: sign in again with the user name. Nothing was stored.
     * [message] says so, for display.
     */
    data class UserNameNeeded(val message: String) : SignInResult

    /** The server has no user with the user name given. Nothing was stored. */
    data object UnknownUser : SignInResult

    /** A server that reports no token scopes refused the token reading its own user: it lacks a permission. Nothing was stored. */
    data object CannotReadUser : SignInResult

    /** Bitbucket answered with another error; [error] carries it for display. Nothing was stored. */
    data class Failed(val error: BitbucketError) : SignInResult
}

/**
 * Adds, re-authenticates and removes accounts. An application service; changes show in [AccountRegistry.accounts].
 * The functions check and store off the calling thread and may be called from the UI thread's coroutines.
 */
internal interface AccountManagement {
    /**
     * Checks [token] with [server] and, when it belongs to a user and has every required scope, stores it in the
     * IDE's credential store and adds the account, or re-authenticates [reauthenticate] (or the existing account of
     * the same user on the same server) and makes it usable again. Every failure is a [SignInResult]; nothing is
     * stored on failure. The token is not kept anywhere else and is sent to the account's server only.
     *
     * Re-authenticating uses the server of [reauthenticate], whatever [server] says, so an account never moves to
     * another server. [userName] is passed to the check for servers that do not say who a token belongs to; such a
     * server without it answers [SignInResult.UserNameNeeded], and with a name it does not know [SignInResult.UnknownUser].
     *
     * A server reached over plain http gets the token unencrypted, which only the user can allow: [allowPlainHttp] says
     * they did, for this sign-in. Without it the answer is [SignInResult.PlainHttpNotAllowed] and nothing is sent.
     */
    suspend fun signIn(server: ServerAddress, token: String, reauthenticate: AccountId? = null, userName: String? = null, allowPlainHttp: Boolean = false): SignInResult

    /**
     * Signs [account] out: deletes its token from the credential store and removes it from the registry. Does
     * nothing when there is no such account. Throws only when the credential store fails, leaving the account in place.
     */
    suspend fun remove(account: AccountId)

    /**
     * Removes the stored entry of [account] after deleting its token from the credential store. Throws only when the
     * credential store fails, leaving the entry in place.
     */
    suspend fun removeUnreadable(account: UnreadableAccount)

    /**
     * Adds [host] after the ssh hosts of the Data Center account [account]: from then on git may be sent there with the
     * account's repositories. Only for a host the user chose. Does nothing when it is already there, when there is no
     * such account, or when the account is on Bitbucket Cloud.
     */
    suspend fun addSshHost(account: AccountId, host: SshHost)

    /** Removes [host] from the ssh hosts of [account]; does nothing when it is not there. */
    suspend fun removeSshHost(account: AccountId, host: SshHost)
}

/**
 * The account a project prefers when several are signed in. A project service, stored in the project's workspace
 * file (account ids are local to this IDE). An id that no longer names a signed-in account is ignored by resolution.
 */
internal interface DefaultAccountSetting {
    val defaultAccount: StateFlow<AccountId?>

    /** Makes [account] the project's default, or clears the default when null. */
    fun setDefaultAccount(account: AccountId?)
}
