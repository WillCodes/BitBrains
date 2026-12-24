package org.willcodes.bitbrains.git.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.RepositoryPage
import org.willcodes.bitbrains.core.data.RepositoryPageToken
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale

/** A failure as the clone and share views show it: plain text, never HTML. */
internal data class GitHostingError(@Nls val message: String, val details: String)

/** What the clone view lists for the chosen account. */
internal sealed interface RepositoryListing {
    /** No Bitbucket account has been added: the view offers to sign in. */
    data object NoAccount : RepositoryListing

    /** The chosen account must sign in again before its repositories can be read. */
    data class NeedsSignIn(val account: AccountId) : RepositoryListing

    /**
     * The repositories read so far, in Bitbucket's order. [loading] while more pages are being read; [complete] once
     * the last page was read; [truncated] when reading stopped at the page limit; [error] when a page failed (the
     * repositories before it stay).
     */
    data class Shown(
        val repositories: List<Repository>,
        val loading: Boolean,
        val complete: Boolean = false,
        val truncated: Boolean = false,
        val error: GitHostingError? = null,
    ) : RepositoryListing
}

/** An ssh [host] the server offers for cloning, which the user has not named for [account] yet. */
internal data class SshHostOffer(val account: AccountId, val host: SshHost)

/** The repositories of one workspace, as the clone view groups them. */
internal data class RepositoryGroup(val workspace: String, val repositories: List<Repository>)

/**
 * The clone view without Swing: the account to list, its repositories read page after page as long as the view is open,
 * a filter applied as the user types, the repository chosen, how it is cloned and where.
 *
 * - The account is the one the user chose, else [preferredAccount], else the first signed-in account that can be used,
 *   else the first; when the chosen one is removed the next rule applies.
 * - Repositories stay in the order they were read (Bitbucket's full-name order) and are grouped by each run of one
 *   workspace, so a page read later only adds rows, and groups, after the ones already listed. The filter matches the
 *   name, slug or workspace, ignoring case, and keeps that order.
 * - The chosen repository stays chosen while it is listed; filtered out, nothing is chosen.
 * - The clone folder is [defaultParent]/slug of the chosen repository; once the user edits the folder, its parent is kept
 *   for the next choice.
 */
internal class CloneViewModel(
    private val scope: CoroutineScope,
    val accounts: StateFlow<List<BitbucketAccount>>,
    private val readPage: suspend (AccountId, RepositoryPageToken?) -> BitbucketResult<RepositoryPage>,
    private val preferredAccount: AccountId? = null,
    initialProtocol: CloneProtocol = CloneProtocol.HTTPS,
    defaultParent: String = "",
    private val addSshHost: suspend (AccountId, SshHost) -> Unit = { _, _ -> },
    private val maxPages: Int = MAX_PAGES,
) {
    private val chosenAccount = MutableStateFlow<AccountId?>(null)
    private val reload = MutableStateFlow(0)
    private val listingState = MutableStateFlow<RepositoryListing>(RepositoryListing.NoAccount)
    private val filterText = MutableStateFlow("")
    private val chosenRepository = MutableStateFlow<RepoRef?>(null)
    private val protocolState = MutableStateFlow(initialProtocol)
    private val directoryText = MutableStateFlow(defaultParent)

    /** Where clones go: the folder the clone folder is made in. */
    @Volatile private var parent: String = defaultParent

    /** The account whose repositories are listed, or null when none has been added. */
    val account: StateFlow<BitbucketAccount?> = combine(accounts, chosenAccount) { list, chosen -> pick(list, chosen) }
        .stateIn(scope, SharingStarted.Eagerly, pick(accounts.value, null))

    val listing: StateFlow<RepositoryListing> = listingState.asStateFlow()

    val filter: StateFlow<String> = filterText.asStateFlow()

    /** The listed repositories that match the filter, by workspace. */
    val groups: StateFlow<List<RepositoryGroup>> = combine(listingState, filterText) { shown, text -> groupsOf(shown, text) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The chosen repository, while it is listed. */
    val selected: StateFlow<Repository?> = combine(groups, chosenRepository) { shown, chosen ->
        chosen?.let { ref -> shown.asSequence().flatMap { it.repositories }.firstOrNull { it.ref == ref } }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    val protocol: StateFlow<CloneProtocol> = protocolState.asStateFlow()

    private val address: StateFlow<Pair<AccountId, CloneAddress>?> = combine(selected, protocolState, account) { repository, protocol, current ->
        if (repository == null || current == null) null else current.id to CloneUrls.addressOf(repository, protocol, current.server, current.sshHosts)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /**
     * The URL the chosen repository is cloned from; null while none is chosen, or while the server offers ssh only on
     * hosts the user has not accepted ([sshOffers]). Never holds credentials.
     */
    val cloneUrl: StateFlow<String?> = address.map { it?.second?.url }.stateIn(scope, SharingStarted.Eagerly, null)

    /**
     * The host the user named that the chosen repository is cloned from over ssh; null when it is the server's own, or
     * not ssh.
     */
    val sshHostInUse: StateFlow<SshHost?> = address.map { it?.second?.named }.stateIn(scope, SharingStarted.Eagerly, null)

    /**
     * The ssh hosts the server offers for the chosen repository that are the user's to accept; empty unless SSH is
     * chosen.
     */
    val sshOffers: StateFlow<List<SshHostOffer>> = address.map { current -> current?.let { (id, at) -> at.offered.map { SshHostOffer(id, it) } }.orEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The folder the repository is cloned into. */
    val directory: StateFlow<String> = directoryText.asStateFlow()

    init {
        scope.launch {
            combine(account.map { it?.id to it?.status }.distinctUntilChanged(), reload, ::Pair).collectLatest { (current, _) ->
                val (id, status) = current
                when {
                    id == null -> listingState.value = RepositoryListing.NoAccount
                    status == AccountStatus.NEEDS_SIGN_IN -> listingState.value = RepositoryListing.NeedsSignIn(id)
                    else -> load(id)
                }
            }
        }
        scope.launch {
            selected.map { it?.ref }.distinctUntilChanged().collect { ref -> if (ref != null) directoryText.value = folderFor(ref) }
        }
    }

    private suspend fun load(account: AccountId) {
        val read = mutableListOf<Repository>()
        var after: RepositoryPageToken? = null
        listingState.value = RepositoryListing.Shown(emptyList(), loading = true)
        repeat(maxPages) {
            when (val page = readPage(account, after)) {
                is BitbucketResult.Failure -> {
                    listingState.value = RepositoryListing.Shown(read.toList(), loading = false, error = GitHostingError(ErrorText.message(page.error), ErrorText.details(page.error)))
                    return
                }
                is BitbucketResult.Success -> {
                    read += page.value.items
                    after = page.value.next
                    val last = after == null
                    listingState.value = RepositoryListing.Shown(read.toList(), loading = !last, complete = last)
                    if (last) return
                }
            }
        }
        listingState.value = RepositoryListing.Shown(read.toList(), loading = false, truncated = true)
    }

    private fun pick(list: List<BitbucketAccount>, chosen: AccountId?): BitbucketAccount? =
        list.firstOrNull { it.id == chosen }
            ?: list.firstOrNull { it.id == preferredAccount }
            ?: list.firstOrNull { it.status == AccountStatus.ACTIVE }
            ?: list.firstOrNull()

    private fun groupsOf(shown: RepositoryListing, text: String): List<RepositoryGroup> {
        val repositories = (shown as? RepositoryListing.Shown)?.repositories ?: return emptyList()
        val needle = text.trim().lowercase(Locale.ROOT)
        val runs = mutableListOf<Pair<String, MutableList<Repository>>>()
        repositories.asSequence()
            .distinctBy { it.ref }
            .filter { needle.isEmpty() || matches(it, needle) }
            .forEach { repository ->
                val last = runs.lastOrNull()
                if (last != null && last.first == repository.ref.workspace) last.second += repository else runs += repository.ref.workspace to mutableListOf(repository)
            }
        return runs.map { (workspace, items) -> RepositoryGroup(workspace, items) }
    }

    private fun matches(repository: Repository, needle: String): Boolean =
        repository.name.lowercase(Locale.ROOT).contains(needle) || repository.ref.fullName.contains(needle)

    private fun folderFor(ref: RepoRef): String {
        val base = parent.trim()
        if (base.isEmpty()) return CloneUrls.directoryName(ref)
        return try {
            Path.of(base).resolve(CloneUrls.directoryName(ref)).toString()
        } catch (_: InvalidPathException) {
            base
        }
    }

    fun selectAccount(account: AccountId) {
        chosenAccount.value = account
    }

    fun setFilter(text: String) {
        filterText.value = text
    }

    fun select(repository: Repository?) {
        chosenRepository.value = repository?.ref
    }

    fun setProtocol(protocol: CloneProtocol) {
        protocolState.value = protocol
    }

    /** Uses the host of [offer] for its account from now on. Only for the user's own choice. */
    fun accept(offer: SshHostOffer) {
        scope.launch { addSshHost(offer.account, offer.host) }
    }

    /** The folder typed by the user; its parent is where the next chosen repository's folder is suggested. */
    fun setDirectory(text: String) {
        if (text == directoryText.value) return
        directoryText.value = text
        parent = try {
            if (selected.value != null) Path.of(text).parent?.toString() ?: text else text
        } catch (_: InvalidPathException) {
            parent
        }
    }

    /** Reads the account's repositories again from the first page. */
    fun refresh() {
        reload.value += 1
    }

    companion object {
        /** At most this many pages of repositories are read for one account. */
        const val MAX_PAGES: Int = 50
    }
}
