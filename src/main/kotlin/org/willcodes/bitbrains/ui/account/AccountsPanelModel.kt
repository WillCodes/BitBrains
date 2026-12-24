package org.willcodes.bitbrains.ui.account

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.DefaultAccountSetting
import org.willcodes.bitbrains.core.account.OptionalScope
import org.willcodes.bitbrains.core.account.UnreadableAccount
import org.willcodes.bitbrains.core.account.missingOptionalScopes
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.ui.text.OutsideText
import java.time.Instant

/** One line of the accounts list. */
internal sealed interface AccountListRow {
    /** What stays the same while the line is shown, so it stays selected when the list changes. */
    val key: String

    /** The account's name as listed. Plain text on one line. */
    val title: String

    /** True when the user has to do something about it. */
    val needsAttention: Boolean

    /** The notes shown after the name, in order; dates are relative to [now] and written by [formatDate]. */
    fun notes(now: Instant, formatDate: (Instant) -> String): List<String>
}

/** A stored account that could not be read: it can only be removed. */
internal data class UnreadableAccountRow(val account: UnreadableAccount) : AccountListRow {
    override val key: String get() = "unreadable ${account.key}"

    override val title: String
        get() = account.name?.let(OutsideText::line)?.takeIf { it.isNotBlank() } ?: UiAccountBundle.message("accounts.unreadable.title")

    override val needsAttention: Boolean get() = true

    override fun notes(now: Instant, formatDate: (Instant) -> String): List<String> = listOf(UiAccountBundle.message("accounts.note.unreadable"))
}

/** One account as the accounts list shows it. */
internal data class AccountRow(
    val account: BitbucketAccount,
    val isDefault: Boolean,
    val needsSignIn: Boolean,
    val tokenExpiresAt: Instant?,
    val missingOptionalScopes: List<OptionalScope>,
) : AccountListRow {
    val id: AccountId get() = account.id

    override val key: String get() = id.value

    override val needsAttention: Boolean get() = needsSignIn

    /** The account's name as listed: display name, and the nickname when it differs. Plain text on one line. */
    override val title: String
        get() = OutsideText.line(
            account.user.nickname?.takeIf { it.isNotBlank() && it != account.user.displayName }
                ?.let { UiAccountBundle.message("accounts.title.with.nickname", account.user.displayName, it) }
                ?: account.user.displayName,
        )

    /**
     * The account's server as listed: Bitbucket Cloud, or a Data Center server's host (with its port when not the
     * default) and context path; an http server is written in full and marked as unencrypted. Plain text.
     */
    val server: String
        get() = when (val server = account.server) {
            ServerAddress.Cloud -> UiAccountBundle.message("accounts.server.cloud")
            is ServerAddress.DataCenter ->
                if (server.isHttps) server.baseUrl.removePrefix("https://")
                else UiAccountBundle.message("accounts.server.unencrypted", server.baseUrl)
        }

    /**
     * The notes shown after the name, in order: the [server], default for this project, needs sign-in, token expiry
     * (relative to [now], dates written by [formatDate]) and features off for lack of a scope.
     */
    override fun notes(now: Instant, formatDate: (Instant) -> String): List<String> = buildList {
        add(server)
        if (isDefault) add(UiAccountBundle.message("accounts.note.default"))
        if (needsSignIn) add(UiAccountBundle.message("accounts.note.needs.signin"))
        tokenExpiresAt?.let {
            add(UiAccountBundle.message(if (it.isAfter(now)) "accounts.note.expires" else "accounts.note.expired", formatDate(it)))
        }
        if (missingOptionalScopes.isNotEmpty()) {
            add(UiAccountBundle.message("accounts.note.features.off", missingOptionalScopes.joinToString(", ") { it.featureName() }))
        }
    }
}

/**
 * The accounts list of the settings page, without Swing. Adding and removing take effect at once (the token is
 * checked or deleted right away, by [removeAccount], which runs outside this page's lifetime); the project's
 * default account is a setting, changed by [apply] and [reset]. [accounts] may start empty and arrive later, so
 * the page never waits for the stored accounts to load. A chosen default whose account disappears is cleared on
 * the page, unless [isStored] says it is only not listed for now: then it stays the default for when it is listed
 * again. The stored setting changes only in [apply]. Accounts that could not be read ([unreadable]) are listed after
 * the others and can only be removed. While sharing a project is not offered ([offersSharing]) no row says that a token
 * lacks the scope for it.
 */
internal class AccountsPanelModel(
    scope: CoroutineScope,
    accounts: Flow<List<BitbucketAccount>>,
    private val defaultSetting: DefaultAccountSetting,
    unreadable: Flow<List<UnreadableAccount>> = flowOf(emptyList()),
    private val isStored: (AccountId) -> Boolean = { false },
    offersSharing: Flow<Boolean> = flowOf(true),
    private val removeAccount: (AccountListRow) -> Unit,
) {
    private val pendingDefault = MutableStateFlow(defaultSetting.defaultAccount.value)
    private val loaded = MutableStateFlow<List<BitbucketAccount>?>(null)

    /** The default account as chosen on the page, applied or not. */
    val chosenDefault: StateFlow<AccountId?> = pendingDefault.asStateFlow()

    val rows: StateFlow<List<AccountRow>> = combine(loaded, pendingDefault, offersSharing) { list, default, sharing -> rowsOf(list.orEmpty(), default, sharing) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Whether a listed account is the default, so there is one to clear. */
    val hasListedDefault: Boolean get() = rows.value.any { it.isDefault }

    /** Every line of the list: [rows], then the accounts that could not be read. */
    val listed: StateFlow<List<AccountListRow>> = combine(rows, unreadable) { read, notRead -> read + notRead.map(::UnreadableAccountRow) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        scope.launch {
            accounts.collect { list ->
                loaded.value = list
                val ids = list.map { it.id }.toSet()
                if (pendingDefault.value?.let { it !in ids && !isStored(it) } == true) pendingDefault.value = null
            }
        }
    }

    /** Chooses [account] as the project's default, or no default when null. */
    fun setDefault(account: AccountId?) {
        pendingDefault.value = account
    }

    /** Signs the account of [row] out, deleting its token. The caller confirms with the user first. */
    fun remove(row: AccountListRow) = removeAccount(row)

    fun isModified(): Boolean = pendingDefault.value != defaultSetting.defaultAccount.value

    fun apply() = defaultSetting.setDefaultAccount(pendingDefault.value)

    fun reset() {
        pendingDefault.value = defaultSetting.defaultAccount.value
    }

    private fun rowsOf(accounts: List<BitbucketAccount>, default: AccountId?, sharing: Boolean): List<AccountRow> = accounts.map {
        AccountRow(
            account = it,
            isDefault = it.id == default,
            needsSignIn = it.status == AccountStatus.NEEDS_SIGN_IN,
            tokenExpiresAt = it.tokenExpiresAt,
            missingOptionalScopes = it.missingOptionalScopes().filter { scope -> sharing || scope != OptionalScope.SHARE_PROJECT },
        )
    }
}
