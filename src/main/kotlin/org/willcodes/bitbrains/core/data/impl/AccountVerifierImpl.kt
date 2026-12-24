package org.willcodes.bitbrains.core.data.impl

import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.data.AccountVerifier
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.AuthenticatedUser
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ServerAddress

/**
 * Checks tokens against Bitbucket. A bare token is checked through a client that caches nothing; the token is
 * held only for the duration of the call. An account that needs to sign in again has no token to send, so it is
 * `Unauthorized` without a request; a re-entered token is checked with [verifyToken].
 */
internal class AccountVerifierCore(private val env: DataEnvironment) : AccountVerifier {
    private val access = ApiAccess(env)

    override suspend fun verifyToken(server: ServerAddress, token: String, userName: String?): BitbucketResult<AuthenticatedUser> {
        if (token.isBlank()) return unauthorized()
        return withContext(env.ioDispatcher) {
            env.apiFactory().createUncached(server, token).users.currentUser(ReadOptions.FRESH, userName)
        }
    }

    override suspend fun verify(account: AccountId): BitbucketResult<AuthenticatedUser> =
        access.call(account) { it.users.currentUser(ReadOptions.FRESH) }
}

/** The application service. */
internal class AccountVerifierImpl : AccountVerifier by AccountVerifierCore(PlatformDataEnvironment)
