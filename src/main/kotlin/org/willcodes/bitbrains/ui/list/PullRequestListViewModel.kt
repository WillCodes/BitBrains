package org.willcodes.bitbrains.ui.list

import com.intellij.collaboration.ui.codereview.list.ReviewListViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.ListTarget
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestList
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.localstate.SeenMarks
import org.willcodes.bitbrains.core.localstate.valueOrNull
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User

/** Which account and repository the list shows. [accountName] is plain text. */
internal data class ListHeader(val target: ListTarget, val accountName: String, val needsSignIn: Boolean) {
    val account: AccountId get() = target.account

    /** What the line above the list says for this target: nothing while all is well. */
    fun notices(): List<ListNotice> = listOfNotNull(
        ListNotice.SignInAgain(account, accountName).takeIf { needsSignIn },
        ListNotice.RemoteChoice(target.remote.remoteName, target.repository.fullName, target.candidates.size).takeIf { target.isChoice },
    )
}

/** Something the line above the list says; the line is shown only while there is something to say. */
internal sealed interface ListNotice {
    /** The text shown. Plain text. */
    @get:Nls
    val text: String

    /** The account the list is read through must sign in again. */
    data class SignInAgain(val account: AccountId, val accountName: String) : ListNotice {
        override val text: String get() = UiListBundle.message("notice.signin.again", accountName)
    }

    /** The project has several Bitbucket remotes: the list shows [repository], from remote [remoteName], the first of [count]. */
    data class RemoteChoice(val remoteName: String, val repository: String, val count: Int) : ListNotice {
        override val text: String get() = UiListBundle.message("notice.remote.choice", remoteName, repository, count)
    }
}

/** What went wrong with the list, and what the user can do about it. Texts are plain text, never HTML. */
internal sealed interface ListProblem {
    val message: String
    val details: String

    /** Loading failed; retrying may help. The rows from before stay shown. */
    data class Failed(override val message: String, override val details: String) : ListProblem

    /** The account's token was refused or is missing: [account] must sign in again; the list never switches account. */
    data class SignInAgain(val account: AccountId, val accountName: String, override val message: String, override val details: String) : ListProblem
}

/**
 * The pull request list without Swing: rows, header, loading and error state over [PullRequestListService], and
 * the search that drives its filter.
 *
 * As a review-framework list model, [refresh] is an automatic (rate-limited) refresh and [reload] a manual one.
 */
internal interface PullRequestListViewModel : ReviewListViewModel {
    val search: PullRequestSearchViewModel

    /** The account and repository shown; null while the list has no target. */
    val header: StateFlow<ListHeader?>

    /** What the line above the list says; empty, and the line hidden, while all is well. */
    val notices: StateFlow<List<ListNotice>>

    /** The rows shown: the last loaded value, kept while reloading and after a failure. */
    val rows: StateFlow<List<PullRequestRow>>

    /** True while a page loads. */
    val loading: StateFlow<Boolean>

    /** The current problem, or null. */
    val problem: StateFlow<ListProblem?>

    /** True while more pages can be loaded. */
    val hasMore: StateFlow<Boolean>

    /** The text the list shows when it has no rows. Plain text. */
    val emptyText: StateFlow<String>

    /** Loads the next page, when there is one and nothing else is loading; returns whether it asked for one. */
    fun loadMore(): Boolean

    /** Refreshes for [trigger] in the background; an automatic refresh may be skipped by the rate limit. */
    fun requestRefresh(trigger: RefreshTrigger)

    /**
     * Refreshes for [trigger] and returns whether a load started: false when the rate limit skips an automatic
     * refresh, and when the list has no usable account to load with.
     */
    suspend fun refreshNow(trigger: RefreshTrigger): Boolean

    /** Says which rows are on screen, so their build states are read; does no work on the calling thread. */
    fun showingRows(visible: Set<PrId>)

    /** Tries again after a failure: a manual refresh. */
    fun retry()

    /** Users to offer in the author and reviewer filters: the signed-in user first, then everyone in the loaded rows. */
    fun userChoices(): List<User>

    /** Branch names to offer in the target branch filter: the repository's branches, or those in the loaded rows if they cannot be read. */
    suspend fun branchChoices(): List<String>
}

/**
 * The list view model over [listService]. Search text changes reach the list after [searchDebounceMillis] of quiet
 * on [clock]; every other filter change at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PullRequestListViewModelImpl(
    private val scope: CoroutineScope,
    private val listService: PullRequestListService,
    private val accounts: AccountRegistry,
    private val repositoryBranches: suspend (ListTarget) -> List<String>?,
    private val clock: ListClock = ListClock.System,
    private val searchDebounceMillis: Long = SEARCH_DEBOUNCE_MILLIS,
    override val search: PullRequestSearchViewModel = PullRequestSearchViewModel(scope),
    private val localState: LocalStateStore? = null,
) : PullRequestListViewModel {
    private val refresher = ListRefresher(clock, ::canLoad) { bypass ->
        // Seen marks another IDE process recorded show with the refreshed rows.
        listService.target.value?.let { localState?.reloadSeen(it.account) }
        listService.refresh(bypass)
    }

    /** The unread tracking of the target's account: null without a store or a target. */
    private val unreadTracking: StateFlow<UnreadTracking?> = if (localState == null) {
        MutableStateFlow(null)
    } else {
        listService.target.map { it?.account }.distinctUntilChanged().flatMapLatest { account ->
            if (account == null) flowOf(null)
            else combine(localState.seenMarks(account), localState.viewing) { marks, viewing -> UnreadTracking(account, marks.valueOrNull, viewing) }
        }.stateIn(scope, SharingStarted.Eagerly, initialTracking())
    }
    private val visibleRows = MutableStateFlow<Set<PrId>>(emptySet())

    override val header: StateFlow<ListHeader?> =
        combine(listService.target, accounts.accounts, ::headerOf).stateIn(scope, SharingStarted.Eagerly, headerOf(listService.target.value, accounts.accounts.value))

    override val notices: StateFlow<List<ListNotice>> =
        header.map { it?.notices().orEmpty() }.stateIn(scope, SharingStarted.Eagerly, header.value?.notices().orEmpty())

    override val rows: StateFlow<List<PullRequestRow>> =
        combine(listService.list, listService.buildStates, unreadTracking, ::rowsOf)
            .stateIn(scope, SharingStarted.Eagerly, rowsOf(listService.list.value, listService.buildStates.value, unreadTracking.value))

    /** Whether the listed account's server shows builds; where it does not, none are asked for and rows show none. */
    private fun showsBuilds(): Boolean =
        listService.target.value?.let { accounts.find(it.account) }?.capabilities?.buildStatuses != false

    override val loading: StateFlow<Boolean> =
        listService.list.map { it is LoadingState.Loading }.stateIn(scope, SharingStarted.Eagerly, listService.list.value is LoadingState.Loading)

    override val problem: StateFlow<ListProblem?> =
        combine(listService.list, header, ::problemOf).stateIn(scope, SharingStarted.Eagerly, problemOf(listService.list.value, header.value))

    override val hasMore: StateFlow<Boolean> =
        listService.list.map { it.lastValue?.hasMore == true }.stateIn(scope, SharingStarted.Eagerly, listService.list.value.lastValue?.hasMore == true)

    override val emptyText: StateFlow<String> =
        combine(loading, problem, search.searchState) { isLoading, current, searched -> emptyTextOf(isLoading, current, searched) }
            .stateIn(scope, SharingStarted.Eagerly, emptyTextOf(loading.value, problem.value, search.searchState.value))

    init {
        scope.launch {
            var applied: PullRequestSearch? = null
            search.searchState.collectLatest { wanted ->
                val previous = applied
                if (previous != null && previous.copy(searchQuery = null) == wanted.copy(searchQuery = null) && previous.searchQuery != wanted.searchQuery) {
                    clock.sleep(searchDebounceMillis)
                }
                applied = wanted
                listService.setFilter(wanted.toFilter())
            }
        }
        scope.launch {
            // Asked again whenever the list changes, so new rows and new commits are read; the list service skips the rest.
            combine(visibleRows, listService.list) { visible, _ -> visible }.collect { visible ->
                if (visible.isNotEmpty() && showsBuilds()) listService.requestBuildStates(visible)
            }
        }
        if (localState != null) {
            scope.launch {
                // A pull request open in a view is seen as the list shows it, so it is not unread once its view closes.
                combine(listService.list, unreadTracking, ::Pair).collect { (state, tracking) ->
                    val marks = tracking?.marks ?: return@collect
                    state.lastValue?.items.orEmpty()
                        .filter { ReviewKey(tracking.account, it.id) in tracking.viewing && !marks.isCurrent(it) }
                        .forEach { localState.markSeen(tracking.account, it) }
                }
            }
        }
    }

    private fun initialTracking(): UnreadTracking? {
        val store = localState ?: return null
        val account = listService.target.value?.account ?: return null
        return UnreadTracking(account, store.seenMarks(account).value.valueOrNull, store.viewing.value)
    }

    override fun refresh() = requestRefresh(RefreshTrigger.AUTOMATIC)

    override fun reload() = requestRefresh(RefreshTrigger.MANUAL)

    override fun requestRefresh(trigger: RefreshTrigger) {
        scope.launch { refresher.refresh(trigger) }
    }

    override suspend fun refreshNow(trigger: RefreshTrigger): Boolean = refresher.refresh(trigger)

    override fun retry() = requestRefresh(RefreshTrigger.MANUAL)

    override fun loadMore(): Boolean {
        if (!hasMore.value || loading.value) return false
        scope.launch { listService.loadMore() }
        return true
    }

    override fun showingRows(visible: Set<PrId>) {
        visibleRows.value = visible
    }

    /** True when the list has a target whose account is signed in, so a refresh loads. */
    private fun canLoad(): Boolean {
        val target = listService.target.value ?: return false
        return accounts.accounts.value.any { it.id == target.account && it.status == AccountStatus.ACTIVE }
    }

    override fun userChoices(): List<User> {
        val me = listService.currentUser.value
        val seen = rows.value.flatMap { row -> listOf(row.author) + row.reviewers.map { it.user } }
        val others = seen.filter { it.uuid != me?.uuid }.distinctBy { it.uuid }.sortedBy { it.displayName.lowercase() }
        return listOfNotNull(me) + others
    }

    override suspend fun branchChoices(): List<String> {
        val target = listService.target.value
        val read = target?.let { repositoryBranches(it) }
        val names = read ?: rows.value.map { it.targetBranch }
        return names.distinct().sortedWith(compareBy({ !isMainBranch(it) }, { it.lowercase() }))
    }

    private fun headerOf(target: ListTarget?, signedIn: List<BitbucketAccount>): ListHeader? {
        target ?: return null
        // Until the account is known by name there is no header, rather than one naming its internal id.
        val account = signedIn.firstOrNull { it.id == target.account } ?: return null
        return ListHeader(target, accountName(account), account.status == AccountStatus.NEEDS_SIGN_IN)
    }

    private fun accountName(account: BitbucketAccount): String {
        val user = account.user
        val nickname = user.nickname?.takeIf { it.isNotBlank() && it != user.displayName }
        return if (nickname != null) UiListBundle.message("header.account.name.with.nickname", user.displayName, nickname) else user.displayName
    }

    private fun rowsOf(state: LoadingState<PullRequestList>, builds: Map<PrId, BuildState>, tracking: UnreadTracking?): List<PullRequestRow> =
        state.lastValue?.items.orEmpty().map { PullRequestRow.of(it, buildState = builds[it.id], unread = tracking?.isUnread(it)) }

    /** The seen marks of [account] (null while they are read) and the pull requests open in a view, which count as read. */
    private data class UnreadTracking(val account: AccountId, val marks: SeenMarks?, val viewing: Set<ReviewKey>) {
        /** Whether [pr] is unread; null while the marks are read, so no marker shows yet. */
        fun isUnread(pr: PullRequest): Boolean? {
            val known = marks ?: return null
            return ReviewKey(account, pr.id) !in viewing && known.isUnread(pr)
        }
    }

    private fun problemOf(state: LoadingState<PullRequestList>, header: ListHeader?): ListProblem? {
        if (state !is LoadingState.Failed) return null
        val message = ErrorText.message(state.error)
        val details = ErrorText.details(state.error)
        if (state.error is BitbucketError.Unauthorized && header != null) {
            return ListProblem.SignInAgain(header.account, header.accountName, message, details)
        }
        return ListProblem.Failed(message, details)
    }

    private fun emptyTextOf(isLoading: Boolean, current: ListProblem?, searched: PullRequestSearch): String = when {
        isLoading -> UiListBundle.message("list.empty.loading")
        // The panel above says it.
        current != null -> ""
        searched.filterCount > 0 || !searched.searchQuery.isNullOrBlank() -> UiListBundle.message("list.empty.filtered")
        else -> UiListBundle.message("list.empty")
    }

    private fun isMainBranch(name: String): Boolean = name == "main" || name == "master"

    companion object {
        /** Quiet time after the last keystroke before the search text is applied. */
        const val SEARCH_DEBOUNCE_MILLIS: Long = 300
    }
}
