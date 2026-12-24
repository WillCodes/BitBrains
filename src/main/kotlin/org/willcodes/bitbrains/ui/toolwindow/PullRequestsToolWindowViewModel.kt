package org.willcodes.bitbrains.ui.toolwindow

import com.intellij.collaboration.ui.codereview.list.ReviewListViewModel
import com.intellij.collaboration.ui.toolwindow.ReviewToolwindowProjectViewModel
import com.intellij.collaboration.ui.toolwindow.ReviewToolwindowTabs
import com.intellij.collaboration.ui.toolwindow.ReviewToolwindowViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.RepositoryState
import org.willcodes.bitbrains.core.account.RepositoryTarget
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.LinkTarget
import org.willcodes.bitbrains.core.links.MissingItem
import org.willcodes.bitbrains.core.links.NavigationOutcome
import org.willcodes.bitbrains.core.model.BitbucketRemote
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.ReviewKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** What the tool window shows, from where resolving the project's repository and account stands. */
internal sealed interface ToolWindowState {
    /** The project's remotes or accounts are not known yet: a neutral loading state. */
    data object Loading : ToolWindowState

    /** The project has no Bitbucket remote. */
    data object NoRemote : ToolWindowState

    /** The project has Bitbucket remotes but no account has been added: the user is asked to sign in. */
    data class NoAccount(val candidates: List<BitbucketRemote>) : ToolWindowState

    /** The list of [target]'s repository, read through its account (whatever that account's sign-in status). */
    data class Ready(val target: RepositoryTarget) : ToolWindowState

    companion object {
        /**
         * The state for the resolver's [repository] state and the signed-in [accounts]. A resolved target whose
         * account is not (yet) among the accounts is still loading, never shown as an error.
         */
        fun of(repository: RepositoryState, accounts: List<BitbucketAccount>): ToolWindowState = when (repository) {
            RepositoryState.Unknown -> Loading
            RepositoryState.NoBitbucketRemote -> NoRemote
            is RepositoryState.NoUsableAccount -> NoAccount(repository.candidates)
            is RepositoryState.Resolved -> if (accounts.any { it.id == repository.target.account }) Ready(repository.target) else Loading
        }
    }
}

/** Something following a link has to tell the user, beyond opening the place. */
internal sealed interface NavigationNotice {
    /** The item a link named is no longer on the pull request of [key], which was opened instead. */
    data class ItemMissing(val key: ReviewKey, val item: MissingItem) : NavigationNotice

    /** The link is for [repository], which this project shows, but its account must sign in first. */
    data class SignInNeeded(val repository: RepoRef) : NavigationNotice
}

/** What the tool window says when it has no list to show. Plain text. */
internal data class EmptyState(@Nls val text: String, @Nls val actionText: String?, val loading: Boolean) {
    companion object {
        /**
         * The text for [state]; null for [ToolWindowState.Ready], which shows the list. It speaks of servers other than
         * Bitbucket Cloud only when they are supported ([otherServers]).
         */
        fun of(state: ToolWindowState, otherServers: Boolean = false): EmptyState? = when (state) {
            ToolWindowState.Loading -> EmptyState(UiToolwindowBundle.message("empty.loading"), null, loading = true)
            ToolWindowState.NoRemote -> EmptyState(UiToolwindowBundle.message(if (otherServers) "empty.no.remote.servers" else "empty.no.remote"), null, loading = false)
            is ToolWindowState.NoAccount -> EmptyState(
                state.candidates.firstOrNull()?.let { UiToolwindowBundle.message("empty.no.account.repository", it.repository.fullName) }
                    ?: UiToolwindowBundle.message("empty.no.account"),
                UiToolwindowBundle.message("empty.signin"),
                loading = false,
            )
            is ToolWindowState.Ready -> null
        }
    }
}

/**
 * The review framework's project view model for one repository and account: the list and the open tabs.
 * It is replaced when the project's account or repository changes. The framework's refresh hook is inherited
 * as is (no bridge is generated for it); the list refreshes through [listVm] and the tool window's listeners.
 */
@JvmDefaultWithoutCompatibility
internal class PullRequestsProjectViewModel(
    val target: RepositoryTarget,
    override val listVm: ReviewListViewModel,
    private val tabsModel: PullRequestTabsModel,
) : ReviewToolwindowProjectViewModel<ToolWindowTab, ToolWindowTabViewModel> {
    override val projectName: String get() = target.repository.fullName

    override val tabs: StateFlow<ReviewToolwindowTabs<ToolWindowTab, ToolWindowTabViewModel>> get() = tabsModel.tabs

    override fun selectTab(tab: ToolWindowTab?) = tabsModel.select(tab)

    override fun closeTab(tab: ToolWindowTab) = tabsModel.close(tab)
}

/**
 * The tool window without Swing: what it shows ([state]), the framework's project view model while there is a
 * list ([projectVm]), the open tabs, and navigation to a pull request.
 *
 * Tabs are keyed by account and pull request. When the project moves to another account or repository, tabs of
 * the old one are closed; while the target only waits for sign-in, they stay.
 */
internal class PullRequestsToolWindowViewModel(
    scope: CoroutineScope,
    repositoryState: StateFlow<RepositoryState>,
    private val accounts: StateFlow<List<BitbucketAccount>>,
    private val listVm: () -> ReviewListViewModel,
    private val titleOf: (PrId) -> String? = { null },
) : ReviewToolwindowViewModel<PullRequestsProjectViewModel> {
    val tabsModel: PullRequestTabsModel = PullRequestTabsModel()

    val state: StateFlow<ToolWindowState> =
        combine(repositoryState, accounts, ToolWindowState::of).stateIn(scope, SharingStarted.Eagerly, ToolWindowState.of(repositoryState.value, accounts.value))

    private val shownTarget: StateFlow<RepositoryTarget?> =
        state.map { (it as? ToolWindowState.Ready)?.target }.stateIn(scope, SharingStarted.Eagerly, (state.value as? ToolWindowState.Ready)?.target)

    private var current: PullRequestsProjectViewModel? = null

    /** The number of the latest jump asked for, per pull request. */
    private val jumps = ConcurrentHashMap<PrId, AtomicLong>()

    override val projectVm: StateFlow<PullRequestsProjectViewModel?> =
        shownTarget.map(::projectVmFor).stateIn(scope, SharingStarted.Eagerly, projectVmFor(shownTarget.value))

    init {
        scope.launch {
            state.collect { shown ->
                when (shown) {
                    is ToolWindowState.Ready -> tabsModel.retain { account, repository -> account == shown.target.account && repository == shown.target.repository }
                    ToolWindowState.NoRemote, is ToolWindowState.NoAccount -> tabsModel.retain { _, _ -> false }
                    ToolWindowState.Loading -> Unit
                }
            }
        }
    }

    /** Opens (or selects again) the tab of [pr] read through the shown account; false when no list is shown. */
    fun openPullRequest(pr: PrId, link: BitBrainsLink? = null): Boolean {
        val target = (state.value as? ToolWindowState.Ready)?.target ?: return false
        if (target.repository != pr.repo) return false
        tabsModel.open(ReviewKey(target.account, pr), titleOf(pr), link)
        return true
    }

    /**
     * Opens (or selects again) the contributed [tab]; false, opening nothing, when no list is shown for its account and
     * repository.
     */
    fun openContributed(tab: ContributedTabViewModel): Boolean {
        val target = (state.value as? ToolWindowState.Ready)?.target ?: return false
        if (target.account != tab.tab.account || target.repository != tab.tab.repository) return false
        tabsModel.open(tab)
        return true
    }

    /**
     * Follows [link] in this project. Waits up to [resolveTimeoutMillis] for the project's repository to be known.
     *
     * - A link to the shown repository opens its pull request's tab and calls [show] to bring the window forward;
     *   [target] then looks the link's item up (reading only), and the tab is asked to show where it is. An item that
     *   is gone leaves the tab on the pull request and is told through [notify]
     *   ([NavigationOutcome.OPENED_ITEM_MISSING]). The lookup is given at most [lookupTimeoutMillis] (then the link is
     *   passed on as it is), and its answer is dropped when the user has moved on meanwhile: the tab was closed or another
     *   tab selected, the tab was asked to go elsewhere (by another link, or a jump made in it), or a later [navigate]
     *   to the same pull request started: of two that overlap, the later one is shown.
     * - When the shown account must sign in again, the tab opens and is passed the link as it is; when no account was
     *   added, the window (which then asks to sign in) is shown. Either is told through [notify]
     *   ([NavigationOutcome.SIGN_IN_NEEDED]).
     * - A link that names its [server] is only followed in a project whose shown account is on that server.
     * - A link to another repository, or to a project with no Bitbucket remote, is [NavigationOutcome.NOT_THIS_PROJECT]
     *   and shows nothing.
     */
    suspend fun navigate(
        link: BitBrainsLink,
        resolveTimeoutMillis: Long = RESOLVE_TIMEOUT_MILLIS,
        lookupTimeoutMillis: Long = LOOKUP_TIMEOUT_MILLIS,
        target: suspend (ReviewKey, BitBrainsLink) -> LinkTarget = { _, place -> LinkTarget.Found(place) },
        notify: (NavigationNotice) -> Unit = {},
        server: ServerAddress? = null,
        show: suspend () -> Unit,
    ): NavigationOutcome {
        // Of two jumps to the same pull request that overlap, the later one wins, whichever lookup ends first.
        val jump = jumps.computeIfAbsent(link.pr) { AtomicLong() }
        val number = jump.incrementAndGet()
        withTimeoutOrNull(resolveTimeoutMillis) { state.first { it != ToolWindowState.Loading } }
        val repository = link.pr.repo
        return when (val shown = state.value) {
            is ToolWindowState.Ready -> {
                if (shown.target.repository != repository) return NavigationOutcome.NOT_THIS_PROJECT
                if (server != null && accounts.value.none { it.id == shown.target.account && it.server == server }) return NavigationOutcome.NOT_THIS_PROJECT
                val key = ReviewKey(shown.target.account, link.pr)
                tabsModel.open(key, titleOf(link.pr))
                show()
                if (accounts.value.firstOrNull { it.id == key.account }?.status == AccountStatus.NEEDS_SIGN_IN) {
                    tabOf(key)?.navigateTo(link)
                    notify(NavigationNotice.SignInNeeded(repository))
                    return NavigationOutcome.SIGN_IN_NEEDED
                }
                val tab = tabOf(key)
                val asked = tab?.navigationRequests?.value?.serial
                val found = withTimeoutOrNull(lookupTimeoutMillis) { target(key, link) } ?: LinkTarget.Found(link)
                // A late answer is not shown when the user has moved on: the tab was closed or left, asked to go elsewhere,
                // or a later jump to the pull request was asked for.
                val current = tabOf(key)
                if (jump.get() != number || current == null || current !== tab || tabsModel.tabs.value.selectedTab != PullRequestTab(key) ||
                    current.navigationRequests.value?.serial != asked
                ) {
                    return NavigationOutcome.OPENED
                }
                current.navigateTo(found.place)
                when (found) {
                    is LinkTarget.Found -> NavigationOutcome.OPENED
                    is LinkTarget.Missing -> {
                        notify(NavigationNotice.ItemMissing(key, found.item))
                        NavigationOutcome.OPENED_ITEM_MISSING
                    }
                }
            }
            is ToolWindowState.NoAccount -> {
                if (server is ServerAddress.DataCenter || shown.candidates.none { it.repository == repository }) return NavigationOutcome.NOT_THIS_PROJECT
                show()
                notify(NavigationNotice.SignInNeeded(repository))
                NavigationOutcome.SIGN_IN_NEEDED
            }
            ToolWindowState.Loading, ToolWindowState.NoRemote -> NavigationOutcome.NOT_THIS_PROJECT
        }
    }

    private fun tabOf(key: ReviewKey): PullRequestTabViewModel? = tabsModel.tabs.value.tabs[PullRequestTab(key)] as? PullRequestTabViewModel

    private fun projectVmFor(target: RepositoryTarget?): PullRequestsProjectViewModel? = synchronized(this) {
        val existing = current
        when {
            target == null -> null
            existing != null && existing.target.account == target.account && existing.target.repository == target.repository -> existing
            else -> PullRequestsProjectViewModel(target, listVm(), tabsModel)
        }.also { current = it }
    }

    companion object {
        /** How long a link waits for the project's repository to be resolved. */
        const val RESOLVE_TIMEOUT_MILLIS: Long = 10_000

        /** How long looking a link's item up may take before the link is passed to the tab as it is. */
        const val LOOKUP_TIMEOUT_MILLIS: Long = 5_000
    }
}
