package org.willcodes.bitbrains.ui.list

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.data.ListTarget
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.ui.list.impl.LocalStateNotice
import org.willcodes.bitbrains.ui.list.impl.PullRequestListPanel
import javax.swing.JComponent

/**
 * The project's pull request list as the tool window shows it. A project service: the view model, with its search
 * and filters, lives as long as the project, so closing and reopening the tool window keeps them.
 */
@Service(Service.Level.PROJECT)
internal class PullRequestListUi(private val project: Project, private val scope: CoroutineScope) {
    /** The list's view model, created on first use. */
    val viewModel: PullRequestListViewModel by lazy {
        val store = service<LocalStateStore>()
        LocalStateNotice.watch(project, scope, store)
        PullRequestListViewModelImpl(scope, project.service<PullRequestListService>(), service<AccountRegistry>(), ::branchesOf, localState = store)
    }

    /**
     * The list component: header, search and filters, rows, error and retry. [onOpen] is called on the UI thread
     * when the user opens a row. The component's coroutines run in [componentScope].
     */
    fun createComponent(componentScope: CoroutineScope, onOpen: (PullRequest) -> Unit): JComponent =
        PullRequestListPanel.create(project, componentScope, viewModel, onOpen)

    /** Refreshes the list for [trigger]; an automatic refresh may be skipped by the rate limit. */
    fun refresh(trigger: RefreshTrigger) = viewModel.requestRefresh(trigger)

    private suspend fun branchesOf(target: ListTarget): List<String>? =
        when (val read = service<RepositoryService>().branches(target.account, target.repository)) {
            is BitbucketResult.Success -> read.value.items.map { it.name }
            is BitbucketResult.Failure -> null
        }

    companion object {
        fun getInstance(project: Project): PullRequestListUi = project.service()
    }
}
