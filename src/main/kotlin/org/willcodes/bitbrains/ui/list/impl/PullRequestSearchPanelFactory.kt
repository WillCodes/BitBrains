package org.willcodes.bitbrains.ui.list.impl

import com.intellij.collaboration.ui.codereview.list.search.DropDownComponentFactory
import com.intellij.collaboration.ui.codereview.list.search.ReviewListSearchPanelFactory
import kotlinx.coroutines.CoroutineScope
import org.willcodes.bitbrains.core.data.QuickFilter
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.list.FilterChooser
import org.willcodes.bitbrains.ui.list.PullRequestListViewModel
import org.willcodes.bitbrains.ui.list.PullRequestQuickFilter
import org.willcodes.bitbrains.ui.list.PullRequestSearch
import org.willcodes.bitbrains.ui.list.PullRequestSearchViewModel
import org.willcodes.bitbrains.ui.list.StateChoice
import org.willcodes.bitbrains.ui.list.UiListBundle
import org.willcodes.bitbrains.ui.text.inlineLabelText
import javax.swing.JComponent

/** The review framework's search panel for the pull request list: text, quick filters and four filter drop-downs. */
internal class PullRequestSearchPanelFactory(
    searchVm: PullRequestSearchViewModel,
    private val listVm: PullRequestListViewModel,
) : ReviewListSearchPanelFactory<PullRequestSearch, PullRequestQuickFilter, PullRequestSearchViewModel>(searchVm) {

    override fun getShortText(searchValue: PullRequestSearch): String = buildList {
        searchValue.searchQuery?.takeIf { it.isNotBlank() }?.let { add(UiListBundle.message("filter.short.text", it)) }
        searchValue.quickFilter?.let { add(quickFilterName(it)) }
        searchValue.state?.let { add(UiListBundle.message("filter.short.state", it.displayName())) }
        searchValue.author?.let { add(UiListBundle.message("filter.short.author", it.displayName)) }
        searchValue.reviewer?.let { add(UiListBundle.message("filter.short.reviewer", it.displayName)) }
        searchValue.targetBranch?.let { add(UiListBundle.message("filter.short.branch", it)) }
    }.joinToString(" ").let(::inlineLabelText)

    /**
     * The four filter drop-downs. Each opens a [FilterChooser], whose search field takes the keyboard focus (the review
     * framework's chooser keeps the focus on its list and only forwards the typed keys to its field, which then never
     * shows a caret). A chooser left without a choice gives the filter's value back, as the drop-down sets whatever it is
     * given: going from one filter to another clears neither.
     */
    override fun createFilters(viewScope: CoroutineScope): List<JComponent> = FilterChooser.group(listOf(
        DropDownComponentFactory(vm.stateFilter).create(viewScope, UiListBundle.message("filter.state"), { it.displayName() }) { point ->
            FilterChooser.choose(point, UiListBundle.message("filter.state"), StateChoice.entries, { it.displayName() }) ?: vm.stateFilter.value
        },
        DropDownComponentFactory(vm.authorFilter).create(viewScope, UiListBundle.message("filter.author"), { inlineLabelText(it.displayName) }) { point ->
            FilterChooser.choose(point, UiListBundle.message("filter.author"), listVm.userChoices(), ::userText, ::userSearchText) ?: vm.authorFilter.value
        },
        DropDownComponentFactory(vm.reviewerFilter).create(viewScope, UiListBundle.message("filter.reviewer"), { inlineLabelText(it.displayName) }) { point ->
            FilterChooser.choose(point, UiListBundle.message("filter.reviewer"), listVm.userChoices(), ::userText, ::userSearchText) ?: vm.reviewerFilter.value
        },
        DropDownComponentFactory(vm.branchFilter).create(viewScope, UiListBundle.message("filter.branch"), ::inlineLabelText) { point ->
            FilterChooser.choose(point, UiListBundle.message("filter.branch"), listVm.branchChoices(), { it }) ?: vm.branchFilter.value
        },
    ))

    override fun PullRequestQuickFilter.getQuickFilterTitle(): String = displayName()

    private fun userText(user: User): String = user.displayName

    /** A user is found by display name or nickname. */
    private fun userSearchText(user: User): String = listOfNotNull(user.displayName, user.nickname).joinToString(" ")

    private fun quickFilterName(filter: QuickFilter): String = when (filter) {
        QuickFilter.ASSIGNED_TO_ME -> PullRequestQuickFilter.ASSIGNED_TO_ME.displayName()
        QuickFilter.CREATED_BY_ME -> PullRequestQuickFilter.CREATED_BY_ME.displayName()
        QuickFilter.NEEDS_MY_ATTENTION -> PullRequestQuickFilter.NEEDS_MY_ATTENTION.displayName()
    }
}
