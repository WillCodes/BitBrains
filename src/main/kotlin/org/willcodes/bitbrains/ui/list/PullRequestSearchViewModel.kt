package org.willcodes.bitbrains.ui.list

import com.intellij.collaboration.ui.codereview.list.search.ReviewListSearchHistoryModel
import com.intellij.collaboration.ui.codereview.list.search.ReviewListSearchPanelViewModelBase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import org.willcodes.bitbrains.core.model.User

/**
 * The search and filters above the pull request list, without Swing. [searchState] holds the whole search; the
 * text field edits its query through [queryState], and each filter drop-down edits one part through the flows
 * below. A quick filter replaces the whole search.
 */
internal class PullRequestSearchViewModel(
    scope: CoroutineScope,
    history: ReviewListSearchHistoryModel<PullRequestSearch> = RecentSearches(),
) : ReviewListSearchPanelViewModelBase<PullRequestSearch, PullRequestQuickFilter>(
    scope,
    history,
    PullRequestSearch.EMPTY,
    PullRequestSearch.DEFAULT,
) {
    override val quickFilters: List<PullRequestQuickFilter> = PullRequestQuickFilter.entries

    override fun PullRequestSearch.withQuery(query: String?): PullRequestSearch = copy(searchQuery = query)

    /** The state filter; null means every state. */
    val stateFilter: MutableStateFlow<StateChoice?> = searchState.partialState(PullRequestSearch::state) { value -> copy(state = value) }

    /** The author filter. */
    val authorFilter: MutableStateFlow<User?> = searchState.partialState(PullRequestSearch::author) { value -> withAuthor(value) }

    /** The reviewer filter. */
    val reviewerFilter: MutableStateFlow<User?> = searchState.partialState(PullRequestSearch::reviewer) { value -> withReviewer(value) }

    /** The target branch filter. */
    val branchFilter: MutableStateFlow<String?> = searchState.partialState(PullRequestSearch::targetBranch) { value -> copy(targetBranch = value) }
}

/** The recent searches of the list, kept in memory for the IDE session, newest last, at most [limit]. */
internal class RecentSearches(private val limit: Int = 10) : ReviewListSearchHistoryModel<PullRequestSearch> {
    private val entries = ArrayList<PullRequestSearch>()

    override var lastFilter: PullRequestSearch? = null

    override fun getHistory(): List<PullRequestSearch> = synchronized(entries) { entries.toList() }

    override fun add(search: PullRequestSearch) {
        synchronized(entries) {
            entries.remove(search)
            entries.add(search)
            while (entries.size > limit) entries.removeAt(0)
        }
    }
}
