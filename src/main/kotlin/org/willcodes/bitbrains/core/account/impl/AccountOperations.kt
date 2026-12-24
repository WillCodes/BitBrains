package org.willcodes.bitbrains.core.account.impl

import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.BitbucketCredentials
import org.willcodes.bitbrains.core.account.BitbucketScopes
import org.willcodes.bitbrains.core.account.CoreAccountBundle
import org.willcodes.bitbrains.core.account.DataCenterSignIn
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.account.SignInResult
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.account.missingOptionalScopes
import org.willcodes.bitbrains.core.data.AccountVerifier
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.AuthenticatedUser
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ServerAddress
import java.util.UUID

internal val LOG: Logger = Logger.getInstance("bitbrains.account")

/**
 * Signing in, signing out and token refusal over an [AccountStore], a [TokenStore] and an [AccountVerifier].
 * Holds no state of its own; the services create one per call. Log messages name account ids only.
 *
 * [now] gives monotonic milliseconds, for spacing out reads of a token that was missing; [onTokenMissing] is called
 * when a token is first found missing, so something can keep checking for it. An account on a server that [supports]
 * does not name is left as stored and not used: it has no credentials and no token, and nobody can sign in there.
 */
internal class AccountOperations(
    private val store: AccountStore,
    private val tokens: TokenStore,
    private val now: () -> Long = ::monotonicMillis,
    private val onTokenMissing: () -> Unit = {},
    private val supports: (ServerAddress) -> Boolean = { true },
    private val verifier: () -> AccountVerifier,
) {
    /**
     * Signs in with [pasted] on [server], or re-authenticates [reauthenticate] on that account's own server. The
     * token is checked against, and later sent to, that server only; an existing account is the same one only when
     * both its server and its user match. A plain http server is refused before anything is sent unless [allowPlainHttp].
     */
    suspend fun signIn(server: ServerAddress, pasted: String, reauthenticate: AccountId?, userName: String? = null, allowPlainHttp: Boolean = false): SignInResult {
        // Pasted tokens often carry surrounding whitespace or a line break.
        val token = pasted.trim()
        if (token.isEmpty()) return SignInResult.InvalidToken
        val target = if (reauthenticate != null) {
            (store.find(reauthenticate) ?: return SignInResult.AccountRemoved).server
        } else {
            server
        }
        if (!supports(target)) return SignInResult.Failed(BitbucketError.Rejected(fieldErrors = mapOf("server" to CoreAccountBundle.message("server.not.supported"))))
        if (target is ServerAddress.DataCenter && !target.isHttps && !allowPlainHttp) return SignInResult.PlainHttpNotAllowed

        val name = userName?.trim()?.takeIf { it.isNotEmpty() }
        val verified = when (val result = verifier().verifyToken(target, token, name)) {
            is BitbucketResult.Success -> result.value
            is BitbucketResult.Failure -> return failureOf(result.error, target, name)
        }
        val missingRequired = BitbucketScopes.REQUIRED.filterNot { it in verified.grantedScopes }
        if (verified.grantedScopes.isNotEmpty() && missingRequired.isNotEmpty()) {
            return SignInResult.MissingRequiredScopes(missingRequired)
        }

        return store.lock.withLock {
            val existing = if (reauthenticate != null) {
                store.find(reauthenticate) ?: return@withLock SignInResult.AccountRemoved
            } else {
                // User ids are only unique within one server.
                store.accounts.value.firstOrNull { it.server == target && it.user.uuid == verified.user.uuid }
            }
            if (existing != null && (existing.user.uuid != verified.user.uuid || existing.server != target)) return@withLock SignInResult.DifferentUser

            val account = accountOf(existing?.id ?: newAccountId(), verified, target).copy(sshHosts = existing?.sshHosts.orEmpty())
            // Once the token is being written, the write and the account entry complete together even if the
            // caller is cancelled, so a token is never left in the store without the account that refers to it.
            withContext(NonCancellable) { storeTokenAndAccount(account, token, added = existing == null) }
        }
    }

    private suspend fun storeTokenAndAccount(account: BitbucketAccount, token: String, added: Boolean): SignInResult {
        try {
            tokens.set(account.id, token)
        } catch (e: Exception) {
            LOG.warn("Could not store the token of account ${account.id} (${e.javaClass.simpleName})")
            // The write may have happened in part; a new account must not leave a token behind.
            if (added) runCatching { tokens.set(account.id, null) }
            return SignInResult.StorageFailure
        }
        store.put(account)
        LOG.info(if (added) "Added account ${account.id}" else "Re-authenticated account ${account.id}")
        return SignInResult.Success(account, added = added, missingOptionalScopes = account.missingOptionalScopes())
    }

    /**
     * Deletes the token of [id] and then its account entry. Runs to completion once started, even if the caller
     * is cancelled. When the credential store fails the account stays and the exception is thrown.
     */
    suspend fun remove(id: AccountId) = withContext(NonCancellable) {
        store.lock.withLock {
            if (store.find(id) == null) return@withLock
            tokens.set(id, null)
            store.remove(id)
            LOG.info("Removed account $id")
        }
    }

    /**
     * Deletes the token of the unreadable entry [key] and then the entry; nothing else ever deletes such a token. A
     * token that a readable account of the same id uses stays. Fails as [remove] does.
     */
    suspend fun removeUnreadable(key: String) = withContext(NonCancellable) {
        store.lock.withLock {
            val entry = store.unreadable.value.firstOrNull { it.key == key } ?: return@withLock
            if (entry.id != null && store.find(entry.id) == null) tokens.set(entry.id, null)
            store.removeUnreadable(key)
            LOG.info("Removed a stored account that could not be read")
        }
    }

    /** Adds [host] last to the ssh hosts of the Data Center account [id], unless it is there already. */
    suspend fun addSshHost(id: AccountId, host: SshHost) = changeSshHosts(id) { if (host in it) it else it + host }

    /** Removes [host] from the ssh hosts of [id]. */
    suspend fun removeSshHost(id: AccountId, host: SshHost) = changeSshHosts(id) { it - host }

    private suspend fun changeSshHosts(id: AccountId, change: (List<SshHost>) -> List<SshHost>) = withContext(NonCancellable) {
        store.lock.withLock {
            val server = store.find(id)?.server
            if (server is ServerAddress.DataCenter && supports(server)) store.changeSshHosts(id, change)
        }
    }

    /**
     * The current token of [id]; null when the account is gone, needs to sign in again, or its token is missing
     * from the credential store. A missing token (storage set to forget passwords, a reset keychain, or a store
     * that cannot be read right now) makes the account show as needing sign-in for this session only; the store
     * is read again on later calls, at most once per [MISSING_TOKEN_RECHECK_MILLIS], and the account is usable
     * again as soon as the token is back.
     *
     * A token read from the credential store is kept in memory by the [store] until the account signs in again,
     * is refused, is removed or its token goes missing, so repeated requests do not read the store each time.
     *
     * Null, without reading the credential store, while the account's server is not supported; that its token was
     * missing before is forgotten then, so it is looked for again once the account is used again.
     */
    suspend fun token(id: AccountId): String? {
        val account = store.find(id) ?: return null
        if (!supports(account.server)) {
            store.forgetToken(id)
            store.tokenFound(id)
            return null
        }
        // Support can be turned off while the credential store is read.
        return usableToken(id)?.takeIf { supports(account.server) }
    }

    private suspend fun usableToken(id: AccountId): String? {
        val account = store.find(id) ?: return null
        if (account.status != AccountStatus.ACTIVE) return null
        val checkedAt = store.missingCheckedAt(id)
        if (checkedAt == null) store.cachedToken(id)?.let { return it }
        if (checkedAt != null && now() - checkedAt < MISSING_TOKEN_RECHECK_MILLIS) return null

        val generation = store.tokenGeneration()
        tokens.get(id)?.let { token ->
            store.cacheToken(id, token, generation)
            return found(id, token, wasMissing = checkedAt != null)
        }
        // Checked again under the lock, so a sign-in that has just stored a token is not reported as missing.
        var first = false
        val token = withContext(NonCancellable) {
            store.lock.withLock {
                val current = store.find(id)
                if (current == null || current.status != AccountStatus.ACTIVE) return@withLock null
                tokens.get(id)?.let { return@withLock found(id, it, wasMissing = store.missingCheckedAt(id) != null) }
                first = store.missingCheckedAt(id) == null
                store.tokenMissing(id, now())
                null
            }
        }
        if (first) {
            LOG.info("The credential store returned no token for account $id; it shows as needing sign-in until the token is back")
            onTokenMissing()
        }
        return token
    }

    private fun found(id: AccountId, token: String, wasMissing: Boolean): String {
        if (wasMissing) {
            store.tokenFound(id)
            LOG.info("The credential store has the token of account $id again")
        }
        return token
    }

    /**
     * Marks [id] as needing sign-in when [token] is still its current token and it was usable until now. Does nothing, and
     * reads no token, while the account's server is not supported: the token is tried again once it is.
     */
    suspend fun tokenRefused(id: AccountId, token: String) = withContext(NonCancellable) {
        store.lock.withLock {
            val account = store.find(id) ?: return@withLock
            if (account.status != AccountStatus.ACTIVE || !supports(account.server)) return@withLock
            val current = tokens.get(id) ?: return@withLock
            if (!sameToken(current, token) || !supports(account.server)) return@withLock
            store.put(account.copy(status = AccountStatus.NEEDS_SIGN_IN))
            LOG.info("Bitbucket refused the token of account $id; it needs to sign in again")
        }
    }

    /** Credentials of [id] that read the token at each use, or null when no such account exists or its server is not supported. */
    fun credentials(id: AccountId): BitbucketCredentials? {
        val account = store.find(id)?.takeIf { supports(it.server) } ?: return null
        return StoredCredentials(id, account.server, this)
    }

    private fun accountOf(id: AccountId, verified: AuthenticatedUser, server: ServerAddress) = BitbucketAccount(
        id = id,
        user = verified.user,
        grantedScopes = verified.grantedScopes,
        status = AccountStatus.ACTIVE,
        tokenExpiresAt = verified.tokenExpiresAt,
        server = server,
    )

    private fun failureOf(error: BitbucketError, server: ServerAddress, userName: String?): SignInResult {
        DataCenterSignIn.tooOldMessage(error)?.let { return SignInResult.ServerTooOld(it) }
        DataCenterSignIn.userNameNeededMessage(error)?.let { return SignInResult.UserNameNeeded(it) }
        val reportsScopes = ServerCapabilities.of(server).tokenScopes
        return when {
            error is BitbucketError.Unauthorized -> SignInResult.InvalidToken
            // Reading the token's own user needs only this scope, so a refusal there means it is missing.
            error is BitbucketError.Forbidden && reportsScopes -> SignInResult.MissingRequiredScopes(
                error.requiredScopes.filter { it in BitbucketScopes.REQUIRED }.ifEmpty { listOf(BitbucketScopes.READ_USER) },
            )
            error is BitbucketError.Forbidden -> SignInResult.CannotReadUser
            // A server that reads the user by name has none of that name: the name, not the token, is wrong.
            error is BitbucketError.NotFound && userName != null && server != ServerAddress.Cloud -> SignInResult.UnknownUser
            error is BitbucketError.Network -> SignInResult.NetworkFailure(error.description)
            else -> SignInResult.Failed(error)
        }
    }

    private fun newAccountId(): AccountId = AccountId(UUID.randomUUID().toString())
}

/** How long a token found missing is taken as missing before the credential store is read again. */
internal const val MISSING_TOKEN_RECHECK_MILLIS: Long = 60_000

internal fun monotonicMillis(): Long = System.nanoTime() / 1_000_000

/** Credentials that look the token up on every call through [operations], so a re-authenticated token is used at once. */
private class StoredCredentials(
    override val account: AccountId,
    override val server: ServerAddress,
    private val operations: AccountOperations,
) : BitbucketCredentials {
    override suspend fun token(): String? = operations.token(account)

    override suspend fun tokenRefused(token: String) = operations.tokenRefused(account, token)

    override fun toString(): String = "BitbucketCredentials($account)"
}
