package org.willcodes.bitbrains.ui.list

import com.intellij.collaboration.ui.codereview.list.search.ReviewListQuickFilter
import com.intellij.collaboration.ui.codereview.list.search.ReviewListSearchValue
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.data.PullRequestFilter
import org.willcodes.bitbrains.core.data.QuickFilter
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.User

/** The state choices of the list's state filter. */
internal enum class StateChoice(val states: Set<PullRequestState>, val draftOnly: Boolean) {
    OPEN(setOf(PullRequestState.OPEN), false),

    /** Open pull requests marked as draft. */
    DRAFT(setOf(PullRequestState.OPEN), true),
    MERGED(setOf(PullRequestState.MERGED), false),
    DECLINED(setOf(PullRequestState.DECLINED), false),
    ALL(PullRequestState.entries.toSet(), false),
    ;

    @Nls
    fun displayName(): String = when (this) {
        OPEN -> UiListBundle.message("filter.state.open")
        DRAFT -> UiListBundle.message("filter.state.draft")
        MERGED -> UiListBundle.message("filter.state.merged")
        DECLINED -> UiListBundle.message("filter.state.declined")
        ALL -> UiListBundle.message("filter.state.all")
    }
}

/**
 * What the user searches for in the pull request list: free text matched against titles, a state, an author, a
 * reviewer, a target branch and at most one quick filter relative to the signed-in user.
 *
 * A quick filter replaces the author or reviewer it implies (see [QuickFilter]), so choosing one clears them here
 * too; [toFilter] maps everything to the data layer's filter.
 */
internal data class PullRequestSearch(
    override val searchQuery: String? = null,
    val state: StateChoice? = StateChoice.OPEN,
    val author: User? = null,
    val reviewer: User? = null,
    val targetBranch: String? = null,
    val quickFilter: QuickFilter? = null,
) : ReviewListSearchValue {
    /** How many filters besides the text are set; the default state counts as unset. */
    override val filterCount: Int
        get() = listOf(state != null && state != StateChoice.OPEN, author != null, reviewer != null, targetBranch != null, quickFilter != null).count { it }

    /** The data layer's filter for this search. No state means every state. */
    fun toFilter(): PullRequestFilter {
        val choice = state ?: StateChoice.ALL
        return PullRequestFilter(
            states = choice.states,
            draftOnly = choice.draftOnly,
            authorUuid = author?.uuid.takeIf { quickFilter != QuickFilter.CREATED_BY_ME && quickFilter != QuickFilter.NEEDS_MY_ATTENTION },
            reviewerUuid = reviewer?.uuid.takeIf { quickFilter != QuickFilter.ASSIGNED_TO_ME && quickFilter != QuickFilter.NEEDS_MY_ATTENTION },
            destinationBranch = targetBranch?.trim()?.takeIf { it.isNotEmpty() },
            search = searchQuery?.trim()?.takeIf { it.isNotEmpty() },
            quickFilter = quickFilter,
        )
    }

    /** This search with [quick] as its quick filter, dropping the author or reviewer the quick filter replaces. */
    fun withQuickFilter(quick: QuickFilter?): PullRequestSearch = when (quick) {
        null -> copy(quickFilter = null)
        QuickFilter.CREATED_BY_ME -> copy(quickFilter = quick, author = null)
        QuickFilter.ASSIGNED_TO_ME -> copy(quickFilter = quick, reviewer = null)
        QuickFilter.NEEDS_MY_ATTENTION -> copy(quickFilter = quick, author = null, reviewer = null)
    }

    /** This search with [user] as the author filter; clears a quick filter that replaces the author. */
    fun withAuthor(user: User?): PullRequestSearch =
        copy(author = user, quickFilter = quickFilter.takeUnless { user != null && (it == QuickFilter.CREATED_BY_ME || it == QuickFilter.NEEDS_MY_ATTENTION) })

    /** This search with [user] as the reviewer filter; clears a quick filter that replaces the reviewer. */
    fun withReviewer(user: User?): PullRequestSearch =
        copy(reviewer = user, quickFilter = quickFilter.takeUnless { user != null && (it == QuickFilter.ASSIGNED_TO_ME || it == QuickFilter.NEEDS_MY_ATTENTION) })

    companion object {
        /** The list's starting search: open pull requests, nothing else. */
        val DEFAULT: PullRequestSearch = PullRequestSearch()

        /** No filter at all: every state, no text. */
        val EMPTY: PullRequestSearch = PullRequestSearch(state = null)
    }
}

/** The quick filters offered above the list; each is a complete search. */
internal enum class PullRequestQuickFilter(override val filter: PullRequestSearch) : ReviewListQuickFilter<PullRequestSearch> {
    OPEN(PullRequestSearch.DEFAULT),
    ASSIGNED_TO_ME(PullRequestSearch(quickFilter = QuickFilter.ASSIGNED_TO_ME)),
    CREATED_BY_ME(PullRequestSearch(quickFilter = QuickFilter.CREATED_BY_ME)),
    NEEDS_MY_ATTENTION(PullRequestSearch(quickFilter = QuickFilter.NEEDS_MY_ATTENTION)),
    ;

    @Nls
    fun displayName(): String = when (this) {
        OPEN -> UiListBundle.message("quick.open")
        ASSIGNED_TO_ME -> UiListBundle.message("quick.assigned.to.me")
        CREATED_BY_ME -> UiListBundle.message("quick.created.by.me")
        NEEDS_MY_ATTENTION -> UiListBundle.message("quick.needs.my.attention")
    }
}
