package org.willcodes.bitbrains.core.account.impl

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.project.ProjectManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.willcodes.bitbrains.core.account.AccountManagement
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.BitbucketCredentials
import org.willcodes.bitbrains.core.account.CredentialsProvider
import org.willcodes.bitbrains.core.account.DefaultAccountSetting
import org.willcodes.bitbrains.core.account.SignInResult
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.account.UnreadableAccount
import org.willcodes.bitbrains.core.data.AccountVerifier
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.settings.ExperimentalSettings
import org.willcodes.bitbrains.core.settings.ExperimentalSettingsState
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import java.util.concurrent.atomic.AtomicBoolean
import org.willcodes.bitbrains.core.model.ServerAddress

/*
 * The account services all work on the one AccountStore, looked up when used. Each call builds its own
 * AccountOperations, which holds no state, so nothing here does work or I/O when the service is created.
 */

private fun operations() = AccountOperations(
    service<AccountStore>(),
    PasswordSafeTokenStore,
    onTokenMissing = { service<MissingTokenRecheck>().start() },
    supports = { ExperimentalSettings.getInstance().current.supports(it) },
) { service<AccountVerifier>() }

/**
 * Reads the credential store again, now and then, for accounts whose token was missing, so they become usable on
 * their own when the token is back (once an account shows as needing sign-in nothing else asks for its token).
 * Runs only while some token is missing; see [recheckMissingTokens] for how often it reads.
 */
@Service(Service.Level.APP)
internal class MissingTokenRecheck(private val scope: CoroutineScope) {
    private val running = AtomicBoolean(false)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        scope.launch {
            try {
                recheckMissingTokens(service<AccountStore>(), ::monotonicMillis, { delay(it) }) { operations().token(it) }
            } finally {
                running.set(false)
            }
            // A token that went missing between the last check and the reset above starts a new round.
            if (service<AccountStore>().missingTokens().isNotEmpty()) start()
        }
    }
}

/**
 * Reads the missing tokens of [store] with [read] when each is due ([AccountStore.nextRecheckAt]: one minute after
 * it went missing, then doubling up to half an hour, per account), until no token is missing. [now] gives
 * monotonic milliseconds and [delay] waits that many; both are replaceable in tests. A read that fails, or that
 * left nothing recorded, counts as a read that found nothing, so the credential store is never asked again at once.
 */
internal suspend fun recheckMissingTokens(
    store: AccountStore,
    now: () -> Long,
    delay: suspend (Long) -> Unit,
    read: suspend (AccountId) -> Unit,
) {
    while (true) {
        val missing = store.missingTokens()
        if (missing.isEmpty()) return
        val due = missing.mapNotNull { id -> store.nextRecheckAt(id)?.let { id to it } }
        val wait = (due.minOfOrNull { it.second } ?: return) - now()
        if (wait > 0) {
            delay(wait)
            continue
        }
        due.filter { it.second <= now() }.forEach { (id, _) ->
            try {
                read(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Could not read the token of account $id (${e.javaClass.simpleName})")
            }
            // Whatever the read did, the next one waits: a read that recorded nothing counts as finding nothing.
            if (store.nextRecheckAt(id)?.let { it <= now() } == true) store.tokenMissing(id, now())
        }
    }
}

/**
 * The accounts of [store] on the servers [settings] supports. The others stay in the store as they are and are only
 * left out here, so they are listed again as soon as their server is supported again.
 */
internal class SupportedAccounts(private val store: AccountStore, private val settings: StateFlow<ExperimentalSettingsState>) : AccountRegistry {
    override val accounts: StateFlow<List<BitbucketAccount>>
        get() = CombinedStateFlow(store.accounts, settings) { all, current -> all.filter { current.supports(it.server) } }

    override val unreadable: StateFlow<List<UnreadableAccount>>
        get() = CombinedStateFlow(store.unreadable, settings) { all, current -> all.filter { current.isOn(FeatureSwitch.DATA_CENTER) || !it.onServer } }

    override val stored: StateFlow<Set<AccountId>> get() = store.ids
}

/** The signed-in accounts, as restored from the settings and changed by sign-in, sign-out and refused tokens. */
internal class AccountRegistryImpl : AccountRegistry {
    private val supported: AccountRegistry get() = SupportedAccounts(service<AccountStore>(), ExperimentalSettings.getInstance().stateFlow)

    override val accounts: StateFlow<List<BitbucketAccount>> get() = supported.accounts

    override val unreadable: StateFlow<List<UnreadableAccount>> get() = supported.unreadable

    override val stored: StateFlow<Set<AccountId>> get() = supported.stored
}

internal class AccountManagementImpl : AccountManagement {
    override suspend fun signIn(server: ServerAddress, token: String, reauthenticate: AccountId?, userName: String?, allowPlainHttp: Boolean): SignInResult =
        operations().signIn(server, token, reauthenticate, userName, allowPlainHttp)

    /** Removes the account, then clears it as the default of every open project that had it. */
    override suspend fun remove(account: AccountId) {
        operations().remove(account)
        clearDefault(ProjectManager.getInstance().openProjects.mapNotNull { it.serviceIfCreated<DefaultAccountSetting>() }, account)
    }

    override suspend fun removeUnreadable(account: UnreadableAccount) = operations().removeUnreadable(account.key)

    override suspend fun addSshHost(account: AccountId, host: SshHost) = operations().addSshHost(account, host)

    override suspend fun removeSshHost(account: AccountId, host: SshHost) = operations().removeSshHost(account, host)
}

/** Clears [account] as the default in each of [settings] that names it. */
internal fun clearDefault(settings: List<DefaultAccountSetting>, account: AccountId) {
    settings.filter { it.defaultAccount.value == account }.forEach { it.setDefaultAccount(null) }
}

internal class CredentialsProviderImpl : CredentialsProvider {
    override fun credentials(account: AccountId): BitbucketCredentials? = operations().credentials(account)
}

/** The project's default account, kept in the workspace file. */
@State(name = "BitBrainsDefaultAccount", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class DefaultAccountSettingImpl : DefaultAccountSetting, PersistentStateComponent<DefaultAccountSettingImpl.Bean> {
    private val state = MutableStateFlow<AccountId?>(null)

    override val defaultAccount: StateFlow<AccountId?> = state.asStateFlow()

    override fun setDefaultAccount(account: AccountId?) {
        state.value = account
    }

    class Bean {
        var accountId: String? = null
    }

    override fun getState(): Bean = Bean().apply { accountId = state.value?.value }

    override fun loadState(bean: Bean) {
        state.value = bean.accountId?.let { text -> runCatching { AccountId(text) }.getOrNull() }
    }
}
