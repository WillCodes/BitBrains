package org.willcodes.bitbrains.core.data.impl

import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceOrNull
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.data.isUsable
import org.willcodes.bitbrains.core.account.CredentialsProvider
import org.willcodes.bitbrains.core.api.BitbucketApi
import org.willcodes.bitbrains.core.api.BitbucketApiFactory
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import kotlin.time.Duration

/** Log category of the data layer. Never given tokens or comment bodies. */
internal val DATA_LOG: Logger = Logger.getInstance("bitbrains.data")

/**
 * What the data layer needs from the rest of the plugin. Every function looks the service up when called, so
 * nothing is resolved while services are being constructed.
 */
internal interface DataEnvironment {
    fun apiFactory(): BitbucketApiFactory

    fun credentialsProvider(): CredentialsProvider

    fun accountRegistry(): AccountRegistry

    /** The local draft store, or null when none is installed; sessions then show published items only. */
    fun draftStore(): DraftStore?

    /** Where Bitbucket calls and draft reads run; never the UI thread. */
    val ioDispatcher: CoroutineDispatcher

    /** Suspends for [duration]: grace periods and merge polling wait through this. */
    suspend fun delay(duration: Duration)
}

/** The environment of the running IDE: services of the application, IO on the IO dispatcher, real time. */
internal object PlatformDataEnvironment : DataEnvironment {
    override fun apiFactory(): BitbucketApiFactory = service()

    override fun credentialsProvider(): CredentialsProvider = service()

    override fun accountRegistry(): AccountRegistry = service()

    override fun draftStore(): DraftStore? = serviceOrNull()

    override val ioDispatcher: CoroutineDispatcher get() = Dispatchers.IO

    override suspend fun delay(duration: Duration) = kotlinx.coroutines.delay(duration)
}

/** Hands out REST clients for accounts and runs calls on the IO dispatcher. */
internal class ApiAccess(private val env: DataEnvironment) {
    /**
     * The REST client of [account]; `Unauthorized` when the account is not signed in, has no credentials, or
     * needs to sign in again (so no request is sent with a refused token). Clients of one account share their
     * cache, pacing and finished merges, so a new one per call is cheap and consistent.
     */
    fun client(account: AccountId): BitbucketResult<BitbucketApi> {
        val registered = env.accountRegistry().find(account)
        val usable = registered?.isUsable() == true
        val credentials = if (usable) env.credentialsProvider().credentials(account) else null
        return if (credentials == null) unauthorized() else BitbucketResult.Success(env.apiFactory().create(credentials))
    }

    /** Runs [block] with the client of [account] on the IO dispatcher; `Unauthorized` without a usable account. */
    suspend fun <T> call(
        account: AccountId,
        block: suspend (BitbucketApi) -> BitbucketResult<T>,
    ): BitbucketResult<T> = withContext(env.ioDispatcher) {
        when (val client = client(account)) {
            is BitbucketResult.Success -> block(client.value)
            is BitbucketResult.Failure -> client
        }
    }

    /**
     * [call], naming [scope] as the missing one when the answer is a `Forbidden` that names none ([namingScope]); left
     * as it is for an account whose server's tokens have no scopes.
     */
    suspend fun <T> callNeeding(scope: String, account: AccountId, block: suspend (BitbucketApi) -> BitbucketResult<T>): BitbucketResult<T> {
        val result = call(account, block)
        return if (env.accountRegistry().find(account)?.capabilities?.tokenScopes == false) result else result.namingScope(scope)
    }
}

internal fun unauthorized(): BitbucketResult.Failure = BitbucketResult.Failure(BitbucketError.Unauthorized())
