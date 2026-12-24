package org.willcodes.bitbrains.core.api.impl

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketCredentials
import org.willcodes.bitbrains.core.api.BitbucketApi
import org.willcodes.bitbrains.core.api.BitbucketApiFactory
import org.willcodes.bitbrains.core.api.CommentsApi
import org.willcodes.bitbrains.core.api.PipelinesApi
import org.willcodes.bitbrains.core.api.PullRequestsApi
import org.willcodes.bitbrains.core.api.RepositoriesApi
import org.willcodes.bitbrains.core.api.TasksApi
import org.willcodes.bitbrains.core.api.UsersApi
import org.willcodes.bitbrains.core.api.dc.DataCenterApi
import org.willcodes.bitbrains.core.api.dc.impl.DcAccountState
import org.willcodes.bitbrains.core.api.dc.impl.DcRestClient
import org.willcodes.bitbrains.core.api.dc.impl.ServerHost
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** The REST client of one account (or of one unchecked token), grouped by area as the contract asks. */
internal class BitbucketApiImpl(client: RestClient) : BitbucketApi {
    override val pullRequests: PullRequestsApi = PullRequestsApiImpl(client)
    override val comments: CommentsApi = CommentsApiImpl(client)
    override val tasks: TasksApi = TasksApiImpl(client)
    override val pipelines: PipelinesApi = PipelinesApiImpl(client)
    override val repositories: RepositoriesApi = RepositoriesApiImpl(client)
    override val users: UsersApi = UsersApiImpl(client)
}

/**
 * Creates REST clients, chosen by the server of the credentials: the Bitbucket Cloud client for Cloud, and the
 * Bitbucket Data Center client, talking to that server only, for a Data Center server.
 *
 * It owns what the clients share per account: one response cache, one request throttle and the results of merges
 * Bitbucket finished at once, so several clients of the same account share them and two accounts never do. Data
 * Center accounts keep theirs under their server and account together, so one server's answers are never served
 * for another. Clients for an unchecked token get a throttle of their own and no cache. A 401 from the API host is
 * reported to the account's credentials with the token that was sent.
 *
 * Once a client has been created, the account registry is watched: while an account is signed out or needs to
 * sign in again its cache is emptied and serves and stores nothing; it is used again once the account is active.
 * When an account leaves the registry (removed), everything kept for it is dropped.
 *
 * While [dataCenterSupported] is false no Data Center client sends anything, also none made before: every operation
 * fails with `Unauthorized`, as for an account that signed out.
 */
internal class ApiClients(
    private val scope: CoroutineScope?,
    private val transport: HttpTransport,
    private val limits: PacingLimits = PacingLimits(),
    private val registry: () -> AccountRegistry? = { null },
    private val requestLimits: RequestLimits = RequestLimits(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val dataCenterSupported: () -> Boolean = { true },
) : BitbucketApiFactory {
    private val accounts = ConcurrentHashMap<AccountId, AccountState>()
    private val serverAccounts = ConcurrentHashMap<Pair<ServerAddress.DataCenter, AccountId>, DcAccountState>()
    private val watching = AtomicBoolean(false)

    override fun create(credentials: BitbucketCredentials): BitbucketApi {
        val server = credentials.server
        if (server is ServerAddress.DataCenter) return dataCenter(credentials, server)
        if (server != ServerAddress.Cloud) return UnsupportedServerApi
        watchAccounts()
        val state = synchronized(accounts) {
            accounts.computeIfAbsent(credentials.account) { AccountState(ResponseCache(), RequestThrottle(limits)) }.also { state ->
                if (scope != null) {
                    registry()?.accounts?.value?.let { signedIn -> state.cache?.usable = signedIn.any { it.id == credentials.account && it.status == AccountStatus.ACTIVE } }
                }
            }
        }
        return BitbucketApiImpl(client(credentials.server, { credentials.token() }, state, tokenRefused = { credentials.tokenRefused(it) }))
    }

    override fun createUncached(server: ServerAddress, token: String): BitbucketApi {
        if (server is ServerAddress.DataCenter) {
            val state = DcAccountState(AccountState(cache = null, throttle = RequestThrottle(limits)))
            return DataCenterApi(dataCenterClient(server, { token }, state))
        }
        if (server != ServerAddress.Cloud) return UnsupportedServerApi
        return BitbucketApiImpl(client(server, { token }, AccountState(cache = null, throttle = RequestThrottle(limits))))
    }

    private fun client(server: ServerAddress, token: suspend () -> String?, state: AccountState, tokenRefused: suspend (String) -> Unit = {}) =
        RestClient(transport, token, state, limits = requestLimits, dispatcher = dispatcher, tokenRefused = tokenRefused, server = server)

    private fun dataCenter(credentials: BitbucketCredentials, server: ServerAddress.DataCenter): BitbucketApi {
        watchAccounts()
        val key = server to credentials.account
        val state = synchronized(accounts) {
            serverAccounts.computeIfAbsent(key) { DcAccountState(AccountState(ResponseCache(), RequestThrottle(limits))) }.also { state ->
                if (scope != null) {
                    registry()?.accounts?.value?.let { signedIn ->
                        state.setUsable(signedIn.any { it.id == credentials.account && it.server == server && it.status == AccountStatus.ACTIVE })
                    }
                }
            }
        }
        val client = dataCenterClient(server, { credentials.token() }, state, tokenRefused = { credentials.tokenRefused(it) })
        // The signed-in account's user, whose slug the verdict endpoints take; looked up at use, never kept here.
        return DataCenterApi(client) { registry()?.find(credentials.account)?.takeIf { it.server == server }?.user }
    }

    private fun dataCenterClient(server: ServerAddress.DataCenter, token: suspend () -> String?, state: DcAccountState, tokenRefused: suspend (String) -> Unit = {}) =
        DcRestClient(transport, ServerHost(server), token, state, limits = requestLimits, dispatcher = dispatcher, tokenRefused = tokenRefused, mayUse = dataCenterSupported)

    override fun clearCache(account: AccountId) {
        accounts[account]?.cache?.clear()
        serverAccounts.forEach { (key, state) -> if (key.second == account) state.clear() }
    }

    /** The cache of the Data Center [account] on [server], for tests. */
    internal fun cacheOf(server: ServerAddress.DataCenter, account: AccountId): ResponseCache? = serverAccounts[server to account]?.shared?.cache

    /** The cache of [account], for tests. */
    internal fun cacheOf(account: AccountId): ResponseCache? = accounts[account]?.cache

    private fun watchAccounts() {
        val scope = scope ?: return
        if (!watching.compareAndSet(false, true)) return
        scope.launch {
            val accountRegistry = registry() ?: return@launch
            accountRegistry.accounts.collect {
                // The registry's current list rather than the collected one, under the same lock as create(): a
                // collected list can be older than an account that has just signed in and had its state created.
                synchronized(accounts) {
                    val signedIn = accountRegistry.accounts.value
                    val usable = signedIn.filter { it.status == AccountStatus.ACTIVE }.map { it.id }.toSet()
                    val known = signedIn.map { it.id }.toSet()
                    accounts.forEach { (id, state) -> state.cache?.usable = id in usable }
                    // A removed account's cache, pacing and finished merges go with it.
                    accounts.entries.removeIf { (id, state) ->
                        (id !in known).also { removed -> if (removed) state.cache?.clear() }
                    }
                    // A Data Center account's state is usable only while that account is active on that same server.
                    val usableOnServer = signedIn.filter { it.status == AccountStatus.ACTIVE }.map { it.server to it.id }.toSet()
                    val knownOnServer = signedIn.map { it.server to it.id }.toSet()
                    serverAccounts.forEach { (key, state) -> state.setUsable(key in usableOnServer) }
                    serverAccounts.entries.removeIf { (key, state) ->
                        (key !in knownOnServer).also { removed -> if (removed) state.shared.cache?.clear() }
                    }
                }
            }
        }
    }
}

/**
 * The application service behind [BitbucketApiFactory]: real HTTP through the IDE's proxy and certificate
 * settings, which stops when the plugin unloads. Constructing it does no I/O; the HTTP client and the account registry are looked up on first use.
 */
internal class BitbucketApiFactoryImpl private constructor(scope: CoroutineScope, private val transport: JdkHttpTransport) :
    BitbucketApiFactory by ApiClients(
        scope = scope,
        transport = transport,
        registry = { ApplicationManager.getApplication()?.getService(AccountRegistry::class.java) },
        dataCenterSupported = { FeatureSwitch.DATA_CENTER.isOn },
    ),
    Disposable {
    constructor(scope: CoroutineScope) : this(scope, JdkHttpTransport())

    override fun dispose() = transport.close()
}
