package org.willcodes.bitbrains.core.account.impl

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SettingsCategory
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.account.UnreadableAccount
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.User
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * The accounts added in the settings, without their tokens. An application service.
 *
 * The list is restored by the platform from `bitbrains-accounts.xml` when the service starts; tokens stay in the
 * credential store and are not read here. The file stays on this machine (not roamed, synced or exported), since
 * the tokens it refers to do not travel either. [lock] serialises every change that also touches the credential
 * store, so a token and its account entry change together.
 */
@State(
    name = "BitBrainsAccounts",
    storages = [Storage(ACCOUNTS_FILE, roamingType = RoamingType.DISABLED, exportable = false)],
    category = SettingsCategory.OTHER,
    exportable = false,
)
internal class AccountStore : PersistentStateComponent<AccountStore.Bean> {
    private val state = MutableStateFlow(Snapshot(emptyList(), emptyMap(), emptyList()))

    /**
     * The accounts as the rest of the plugin sees them: a usable account whose token the credential store did not
     * return is shown as needing sign-in until the token is back. That condition is kept for this session only and
     * never saved, because the store also returns nothing when it cannot be read for a moment.
     */
    val accounts: StateFlow<List<BitbucketAccount>> = MappedStateFlow(state, Snapshot::presented)

    /**
     * The stored entries that cannot be used, kept as they were read and written back with the others, so neither they
     * nor their tokens are lost without the user deciding it.
     */
    val unreadable: StateFlow<List<UnreadableAccount>> = MappedStateFlow(state) { current -> current.unreadable.map { it.account } }

    /** The ids of [accounts]. */
    val ids: StateFlow<Set<AccountId>> = MappedStateFlow(state) { current -> current.stored.map { it.id }.toSet() }

    /** Held while a change involving the credential store is in progress. */
    val lock: Mutex = Mutex()

    /** The account as stored, regardless of whether its token was found. */
    fun find(id: AccountId): BitbucketAccount? = state.value.stored.firstOrNull { it.id == id }

    /**
     * Adds [account], or replaces the account with the same id in place; either way its token counts as present.
     * Forgets the token kept in memory for it, since signing in, re-authenticating or a refusal changes it.
     */
    fun put(account: BitbucketAccount) {
        forgetToken(account.id)
        state.update { current ->
            val stored = current.stored
            val accounts = if (stored.any { it.id == account.id }) stored.map { if (it.id == account.id) account else it } else stored + account
            current.copy(stored = accounts, missing = current.missing - account.id)
        }
    }

    fun remove(id: AccountId) {
        forgetToken(id)
        state.update { current -> current.copy(stored = current.stored.filterNot { it.id == id }, missing = current.missing - id) }
    }

    /** Replaces the ssh hosts of [id] by what [change] makes of them; its token and status are not touched. */
    fun changeSshHosts(id: AccountId, change: (List<SshHost>) -> List<SshHost>) = state.update { current ->
        current.copy(stored = current.stored.map { if (it.id == id) it.copy(sshHosts = change(it.sshHosts)) else it })
    }

    /** Drops the unreadable entry [key]; its token is the caller's to delete first. */
    fun removeUnreadable(key: String) = state.update { current -> current.copy(unreadable = current.unreadable.filterNot { it.account.key == key }) }

    // ---- tokens kept in memory ----
    // So that a paged read does not ask the credential store (possibly the operating system's keychain) once per
    // request. Never logged and never part of any toString. Guarded by tokenLock.
    private val tokenLock = Any()
    private val tokens = HashMap<AccountId, String>()
    private var tokenGeneration = 0L

    /** The token of [id] kept in memory, or null when none is. */
    fun cachedToken(id: AccountId): String? = synchronized(tokenLock) { tokens[id] }

    /** A marker to pass to [cacheToken]: a token read from the credential store after it may be kept. */
    fun tokenGeneration(): Long = synchronized(tokenLock) { tokenGeneration }

    /**
     * Keeps [token] in memory for [id], unless a token was forgotten since [generation] was taken (a sign-in or a
     * refusal meanwhile), so a token read just before a change is never kept after it.
     */
    fun cacheToken(id: AccountId, token: String, generation: Long) = synchronized(tokenLock) {
        if (generation == tokenGeneration && find(id)?.status == AccountStatus.ACTIVE) tokens[id] = token
    }

    /** Forgets the token kept in memory for [id]. */
    fun forgetToken(id: AccountId) = synchronized(tokenLock) {
        tokenGeneration++
        tokens.remove(id)
    }

    /** When the credential store last returned no token for [id], or null when its token is not known to be missing. */
    fun missingCheckedAt(id: AccountId): Long? = state.value.missing[id]?.checkedAt

    /**
     * When the credential store should next be read for the missing token of [id], or null when it is not known to
     * be missing. The first re-read is [FIRST_RECHECK_MILLIS] after the token was found missing; each read that
     * still finds nothing doubles the wait, up to [MAX_RECHECK_MILLIS]. Signing in or finding the token starts over.
     */
    fun nextRecheckAt(id: AccountId): Long? = state.value.missing[id]?.let { it.checkedAt + it.recheckAfter }

    /** The usable accounts whose token is known to be missing. */
    fun missingTokens(): Set<AccountId> = state.value.let { current ->
        current.stored.filter { it.id in current.missing && it.status == AccountStatus.ACTIVE }.map { it.id }.toSet()
    }

    /**
     * Records that the credential store returned no token for [id] at [checkedAt]; when it was already missing, the
     * wait before the next re-read doubles. Ignored for an unknown account.
     */
    fun tokenMissing(id: AccountId, checkedAt: Long) {
        forgetToken(id)
        recordMissing(id, checkedAt)
    }

    private fun recordMissing(id: AccountId, checkedAt: Long) = state.update { current ->
        if (current.stored.none { it.id == id }) return@update current
        val recheckAfter = current.missing[id]?.let { (it.recheckAfter * 2).coerceAtMost(MAX_RECHECK_MILLIS) } ?: FIRST_RECHECK_MILLIS
        current.copy(missing = current.missing + (id to MissingToken(checkedAt, recheckAfter)))
    }

    /** Records that the credential store returned the token of [id] again. */
    fun tokenFound(id: AccountId) = state.update { current ->
        if (id in current.missing) current.copy(missing = current.missing - id) else current
    }

    /** A token the credential store did not return: when it last looked, and how long to wait before looking again. */
    private data class MissingToken(val checkedAt: Long, val recheckAfter: Long)

    /** An account that cannot be read, with its [entries] as they were stored: several when one id was stored for several servers. */
    private class Unreadable(val account: UnreadableAccount, val entries: List<AccountBean>)

    private data class Snapshot(val stored: List<BitbucketAccount>, val missing: Map<AccountId, MissingToken>, val unreadable: List<Unreadable>) {
        fun presented(): List<BitbucketAccount> = if (missing.isEmpty()) {
            stored
        } else {
            stored.map { if (it.id in missing && it.status == AccountStatus.ACTIVE) it.copy(status = AccountStatus.NEEDS_SIGN_IN) else it }
        }
    }

    /**
     * Persisted form of the account list. [accounts] holds Bitbucket Cloud accounts only, in the form every version
     * reads. Accounts on any other server are kept apart in [serverAccounts], which a version that does not know
     * servers ignores: it leaves them out instead of taking them for Cloud accounts and sending their tokens there.
     */
    class Bean {
        @XCollection(style = XCollection.Style.v2)
        var accounts: MutableList<AccountBean> = mutableListOf()

        @XCollection(style = XCollection.Style.v2)
        var serverAccounts: MutableList<ServerAccountBean> = mutableListOf()
    }

    /**
     * Persisted form of an account on a server other than Cloud: [server] is its text form, [position] its place in the
     * list, [sshHosts] the text form of each of its ssh hosts.
     */
    @Tag("serverAccount")
    class ServerAccountBean : AccountBean() {
        var server: String? = null
        var position: Int = -1

        @XCollection(style = XCollection.Style.v2)
        var sshHosts: MutableList<String> = mutableListOf()
    }

    /** Persisted form of one account: who it is, what its token may do and whether it works. Never the token. */
    @Tag("account")
    open class AccountBean {
        var id: String? = null
        var userUuid: String? = null
        var displayName: String? = null
        var atlassianAccountId: String? = null
        var nickname: String? = null
        var avatarUrl: String? = null

        @XCollection(style = XCollection.Style.v2)
        var grantedScopes: MutableList<String> = mutableListOf()
        var status: String? = null
        var tokenExpiresAt: String? = null
    }

    override fun getState(): Bean = Bean().apply {
        val current = state.value
        current.stored.forEachIndexed { index, account ->
            when (account.server) {
                ServerAddress.Cloud -> accounts += AccountBean().fill(account)
                is ServerAddress.DataCenter -> serverAccounts += ServerAccountBean().fill(account).apply {
                    server = account.server.asString()
                    position = index
                    sshHosts = account.sshHosts.map { it.text }.toMutableList()
                }
            }
        }
        current.unreadable.flatMap { it.entries }.forEach { if (it is ServerAccountBean) serverAccounts += it else accounts += it }
    }

    override fun loadState(bean: Bean) {
        synchronized(tokenLock) {
            tokenGeneration++
            tokens.clear()
        }
        // An id in both lists, or on two servers, cannot say which server its token belongs to: no entry of it is used.
        val onTwoServers = bean.serverAccounts.groupBy { it.id }.filterValues { entries -> entries.map { it.server }.distinct().size > 1 }.keys
        val inBoth = (bean.accounts.mapNotNull { it.id }.toSet() intersect bean.serverAccounts.mapNotNull { it.id }.toSet()) + onTwoServers.filterNotNull()
        val notRead = mutableListOf<AccountBean>()
        val restored = mutableListOf<BitbucketAccount>()
        bean.accounts.forEach { entry ->
            val account = if (entry.id in inBoth) null else fromBean(entry, ServerAddress.Cloud)
            if (account != null) restored += account else notRead += entry
        }
        // Each server account goes back to the place it had among all accounts, so the order of adding is kept.
        bean.serverAccounts.sortedBy { it.position }.forEach { entry ->
            // A server that cannot be read is never guessed, so a token never goes elsewhere.
            val server = if (entry.id in inBoth) null else entry.server?.let(ServerAddress::parse)?.takeUnless { it == ServerAddress.Cloud }
            // A host that cannot be read is dropped: git is then not sent there, and the account stays usable.
            val account = server?.let { fromBean(entry, it) }?.copy(sshHosts = entry.sshHosts.mapNotNull { SshHost.of(it) }.distinct())
            if (account != null) restored.add(entry.position.coerceIn(0, restored.size), account) else notRead += entry
        }
        state.value = Snapshot(restored.distinctBy { it.id }, emptyMap(), unreadableOf(notRead))
    }

    /** [entries] as the user sees them: one for each id, and one for each entry whose id cannot be read. */
    private fun unreadableOf(entries: List<AccountBean>): List<Unreadable> {
        if (entries.isEmpty()) return emptyList()
        LOG.warn("${entries.size} stored account entries could not be read; they are kept and shown in the settings")
        val byId = entries.groupBy { entry -> entry.id?.let { text -> runCatching { AccountId(text) }.getOrNull() } }
        val named = byId.filterKeys { it != null }.map { (id, same) -> Triple("id:$id", id, same) }
        val nameless = byId[null].orEmpty().mapIndexed { index, entry -> Triple("entry:$index", null, listOf(entry)) }
        return (named + nameless).map { (key, id, same) ->
            Unreadable(UnreadableAccount(key, id, same.firstNotNullOfOrNull { entry -> entry.displayName?.takeIf(String::isNotBlank) }, onServer = same.any { it is ServerAccountBean }), same)
        }
    }

    private fun <T : AccountBean> T.fill(account: BitbucketAccount): T = apply {
        id = account.id.value
        userUuid = account.user.uuid
        displayName = account.user.displayName
        atlassianAccountId = account.user.accountId
        nickname = account.user.nickname
        avatarUrl = account.user.avatarUrl
        grantedScopes = account.grantedScopes.sorted().toMutableList()
        status = account.status.name
        tokenExpiresAt = account.tokenExpiresAt?.toString()
    }

    /** Restores one account of [server]; null when the entry cannot be read. */
    private fun fromBean(bean: AccountBean, server: ServerAddress): BitbucketAccount? {
        val id = bean.id?.takeIf { it.isNotBlank() } ?: return null
        val uuid = bean.userUuid?.takeIf { it.isNotBlank() } ?: return null
        return try {
            BitbucketAccount(
                id = AccountId(id),
                user = User(uuid, bean.displayName.orEmpty(), bean.atlassianAccountId, bean.nickname, bean.avatarUrl),
                grantedScopes = bean.grantedScopes.filter { it.isNotBlank() }.toSet(),
                // A status this version does not know (written by a newer one) is not trusted as usable.
                status = AccountStatus.entries.firstOrNull { it.name == bean.status } ?: AccountStatus.NEEDS_SIGN_IN,
                tokenExpiresAt = bean.tokenExpiresAt?.let(::parseInstant),
                server = server,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun parseInstant(text: String): Instant? = try {
        Instant.parse(text)
    } catch (_: DateTimeParseException) {
        null
    }
}

private const val ACCOUNTS_FILE = "bitbrains-accounts.xml"

/** How long after a token is found missing the credential store is first read again. */
internal const val FIRST_RECHECK_MILLIS: Long = 60_000

/** The longest wait between background reads of a missing token. */
internal const val MAX_RECHECK_MILLIS: Long = 30 * 60_000
