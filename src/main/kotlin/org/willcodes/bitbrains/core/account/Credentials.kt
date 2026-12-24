package org.willcodes.bitbrains.core.account

import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ServerAddress

/**
 * The credentials one REST client uses. Implemented by this package, which reads the token from the IDE's
 * credential store on each call; the client keeps no account state of its own.
 *
 * [account] partitions the response cache between accounts and is safe to log; the token is not.
 *
 * The token belongs to [server] and is only ever sent to that server's own origin: for Bitbucket Cloud its API
 * host, for a Data Center server the scheme, host and port of its address, under its context path. A client never
 * sends it anywhere else, not to a redirect target, a link read from a response or another account's server.
 */
internal interface BitbucketCredentials {
    val account: AccountId

    /** The server the account and its token belong to. Every implementation names it; there is no default. */
    val server: ServerAddress

    /**
     * Returns the current API token, or null when the account has none or needs to sign in again (the client then
     * fails with `Unauthorized` without sending a request).
     */
    suspend fun token(): String?

    /**
     * Reports that Bitbucket refused [token]. The REST client must call this whenever Bitbucket's API host answers
     * a request with HTTP 401, passing the exact token it sent with that request; without the call an expired or
     * revoked token is never noticed and the user is never asked to sign in again.
     *
     * The account then needs to sign in again: it changes status once, the user is prompted once, and the
     * token function returns null so no further requests are sent with the refused token. A report about a token
     * that is no longer the account's current one (the user has signed in again since) is ignored. [token] is
     * only compared with the stored one, never kept or logged. The default does nothing, for test doubles.
     */
    suspend fun tokenRefused(token: String) {}
}

/**
 * Looks up the credentials of a signed-in account. An application service implemented by this package and used
 * by the data and polling layers to build REST clients.
 */
internal interface CredentialsProvider {
    /** The credentials of [account], or null when no such account is signed in. */
    fun credentials(account: AccountId): BitbucketCredentials?
}
