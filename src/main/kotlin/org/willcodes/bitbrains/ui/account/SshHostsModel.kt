package org.willcodes.bitbrains.ui.account

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.account.SshHostInput
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ServerAddress

/** What the SSH hosts part of the accounts settings shows. */
internal sealed interface SshHostsState {
    /** No account is on a Data Center server: the part is hidden. */
    data object None : SshHostsState

    /** Several accounts are on Data Center servers and none of them is selected in the accounts list. */
    data object ChooseAccount : SshHostsState

    /** The [hosts] of [account], in the order they were added; [title] names the account and its server. */
    data class Shown(val account: AccountId, @Nls val title: String, val hosts: List<SshHost>, val server: ServerAddress) : SshHostsState
}

/** What the text entered comes to: the [host] it would add, or null; [message] says which, or why not. Plain text. */
internal data class SshHostEntry(val host: SshHost?, @Nls val message: String?, val isProblem: Boolean)

/**
 * The SSH hosts of the Data Center account selected in the accounts list, or of the only such account, without Swing.
 * Like adding and removing accounts, changes take effect at once. A text typed for an account and not added yet is kept
 * with that account until the page is applied, which adds it, or reset. Used on the UI thread.
 */
internal class SshHostsModel(
    scope: CoroutineScope,
    private val rows: StateFlow<List<AccountRow>>,
    private val add: (AccountId, SshHost) -> Unit,
    private val remove: (AccountId, SshHost) -> Unit,
) {
    private val selected = MutableStateFlow<AccountId?>(null)

    /** What is typed and not added yet, for each account. */
    private val typed = mutableMapOf<AccountId, String>()

    val state: StateFlow<SshHostsState> = combine(rows, selected, ::stateOf).stateIn(scope, SharingStarted.Eagerly, SshHostsState.None)

    /** Follows the accounts list: [account] is selected there, or none. */
    fun select(account: AccountId?) {
        selected.value = account
    }

    /** The text typed for the account shown and not added yet. */
    val text: String get() = (state.value as? SshHostsState.Shown)?.let { typed[it.account] }.orEmpty()

    /** Keeps [text] as typed for the account shown. */
    fun type(text: String) {
        (state.value as? SshHostsState.Shown)?.let { typed[it.account] = text }
    }

    /** True while a text is typed that applying would add or refuse. */
    fun isModified(): Boolean = waiting().any { (_, entry) -> entry.host != null || entry.isProblem }

    /**
     * Why a typed text cannot be added, naming its account, or null when there is no such text. Checked before the page
     * is applied, so nothing typed is lost without a word.
     */
    @Nls
    fun problem(): String? = waiting().firstOrNull { (_, entry) -> entry.isProblem }
        ?.let { (row, entry) -> UiAccountBundle.message("ssh.hosts.not.added", row.title, entry.message.orEmpty()) }

    /** Adds every host typed and not added yet. */
    fun apply() {
        waiting().forEach { (row, entry) -> entry.host?.let { add(row.id, it) } }
        typed.clear()
    }

    /** Forgets what is typed for accounts no longer listed, so it does not come back, or stop the page, later. */
    fun forgetUnlisted() {
        val listed = rows.value.map { it.id }.toSet()
        typed.keys.retainAll(listed)
    }

    /** Forgets what is typed. */
    fun reset() = typed.clear()

    private fun waiting(): List<Pair<AccountRow, SshHostEntry>> = rows.value.mapNotNull { row ->
        typed[row.id]?.let { row to read(it, row.account.server, row.account.sshHosts) }
    }

    /** Reads [text] as the user types it. */
    fun read(text: String): SshHostEntry = (state.value as? SshHostsState.Shown).let { read(text, it?.server, it?.hosts.orEmpty()) }

    private fun read(text: String, server: ServerAddress?, hosts: List<SshHost>): SshHostEntry = when (val result = SshHostInput.read(text)) {
        is SshHostInput.Result.Read -> {
            val isThere = result.host in hosts
            val key = when {
                isThere -> "ssh.hosts.already"
                result.host.port != null -> "ssh.hosts.reads"
                result.host.host == (server as? ServerAddress.DataCenter)?.host -> "ssh.hosts.reads.own"
                else -> "ssh.hosts.reads.no.port"
            }
            SshHostEntry(
                host = result.host.takeUnless { isThere },
                message = UiAccountBundle.message(key, result.host.text),
                isProblem = false,
            )
        }
        is SshHostInput.Result.Refused -> when (result.problem) {
            SshHostInput.Problem.EMPTY -> SshHostEntry(null, null, isProblem = false)
            else -> SshHostEntry(null, UiAccountBundle.message("ssh.hosts.problem." + result.problem.name.lowercase().replace('_', '.')), isProblem = true)
        }
    }

    /** Adds the host in [text] to the account shown; false, adding nothing, when there is none to add. */
    fun add(text: String): Boolean {
        val account = (state.value as? SshHostsState.Shown)?.account ?: return false
        val host = read(text).host ?: return false
        typed.remove(account)
        add(account, host)
        return true
    }

    /** Removes [host] from the account shown. */
    fun remove(host: SshHost) {
        (state.value as? SshHostsState.Shown)?.let { remove(it.account, host) }
    }

    private fun stateOf(rows: List<AccountRow>, selected: AccountId?): SshHostsState {
        val onServers = rows.filter { it.account.server is ServerAddress.DataCenter }
        if (onServers.isEmpty()) return SshHostsState.None
        val row = onServers.firstOrNull { it.id == selected } ?: onServers.singleOrNull() ?: return SshHostsState.ChooseAccount
        return SshHostsState.Shown(row.id, UiAccountBundle.message("ssh.hosts.title.account", row.title, row.server), row.account.sshHosts, row.account.server)
    }
}
