package org.willcodes.bitbrains.ui.toolwindow.impl

import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.DraftTargets
import org.willcodes.bitbrains.core.links.LinkTargets
import org.willcodes.bitbrains.core.links.NavigationOutcome
import org.willcodes.bitbrains.core.links.ReviewNavigator
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.ui.list.PullRequestListUi
import org.willcodes.bitbrains.ui.list.RefreshTrigger
import org.willcodes.bitbrains.ui.toolwindow.ContributedTab
import org.willcodes.bitbrains.ui.toolwindow.ContributedTabViewModel
import org.willcodes.bitbrains.ui.toolwindow.PullRequestTab
import org.willcodes.bitbrains.ui.toolwindow.PullRequestsToolWindowViewModel
import org.willcodes.bitbrains.ui.toolwindow.ToolWindowTab
import org.willcodes.bitbrains.ui.toolwindow.ToolWindowTabs

/** Id of the pull requests tool window. */
internal const val TOOL_WINDOW_ID: String = "BitBrains.PullRequests"

/** The project's pull requests tool window state, kept for the project's lifetime. A project service. */
@Service(Service.Level.PROJECT)
internal class PullRequestsToolWindow(private val project: Project, private val scope: CoroutineScope) {
    /** The tool window's view model, created on first use. */
    val viewModel: PullRequestsToolWindowViewModel by lazy {
        val list = PullRequestListUi.getInstance(project)
        PullRequestsToolWindowViewModel(
            scope,
            project.service<RepositoryResolver>().state,
            service<AccountRegistry>().accounts,
            listVm = { list.viewModel },
            titleOf = { pr -> list.viewModel.rows.value.firstOrNull { it.pullRequest.id == pr }?.title },
        )
    }

    /** The tabs open now. */
    val openTabs: StateFlow<Set<ToolWindowTab>> by lazy {
        viewModel.tabsModel.tabs.map { it.tabs.keys }.stateIn(scope, SharingStarted.Eagerly, viewModel.tabsModel.tabs.value.tabs.keys)
    }

    /** The pull request whose tab is selected now. */
    val selectedPullRequest: StateFlow<ReviewKey?> by lazy {
        viewModel.tabsModel.tabs.map { (it.selectedTab as? PullRequestTab)?.key }
            .stateIn(scope, SharingStarted.Eagerly, (viewModel.tabsModel.tabs.value.selectedTab as? PullRequestTab)?.key)
    }

    /** The coroutine scope of the tool window's content. */
    val contentScope: CoroutineScope get() = scope

    /** Refreshes the list automatically (rate-limited) when the tool window is visible. */
    fun refreshIfVisible() {
        val window = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        if (window.isVisible) PullRequestListUi.getInstance(project).refresh(RefreshTrigger.AUTOMATIC)
    }

    /**
     * Shows and focuses the tool window and brings the project's frame to the front. Asked for only for a pull request
     * of this project's repository, so the window is offered first: a link can arrive before the window was offered.
     */
    suspend fun bringToFront() = withContext(Dispatchers.EDT) {
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.let(::offerAndActivate)
        ProjectUtil.focusProjectWindow(project, true)
    }

    companion object {
        fun getInstance(project: Project): PullRequestsToolWindow = project.service()

        /** Makes [window] available, then activates it: activating a window that is not offered shows nothing. On the UI thread. */
        fun offerAndActivate(window: ToolWindow) {
            window.isAvailable = true
            window.activate(null)
        }
    }
}

/** The project's [ToolWindowTabs]: contributed tabs open in the pull requests tool window, which is brought forward. */
internal class PullRequestsToolWindowTabs(private val project: Project) : ToolWindowTabs {
    override fun open(tab: ContributedTabViewModel): Boolean {
        if (!PullRequestsToolWindow.getInstance(project).viewModel.openContributed(tab)) return false
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.let(PullRequestsToolWindow::offerAndActivate)
        return true
    }

    override fun close(tab: ContributedTab) = PullRequestsToolWindow.getInstance(project).viewModel.tabsModel.close(tab)

    override val openTabs: StateFlow<Set<ToolWindowTab>>
        get() = PullRequestsToolWindow.getInstance(project).openTabs

    override val selectedPullRequest: StateFlow<ReviewKey?>
        get() = PullRequestsToolWindow.getInstance(project).selectedPullRequest
}

/**
 * Opens link targets in the pull requests tool window. The project's [ReviewNavigator]. Items are looked up in the
 * pull request's session and the account's drafts, reading only; what is missing, or a sign-in that is needed, is said
 * in a notification.
 */
internal class PullRequestsReviewNavigator(private val project: Project) : ReviewNavigator {
    override suspend fun navigate(link: BitBrainsLink): NavigationOutcome = open(link, server = null)

    override suspend fun navigate(link: BitBrainsLink, server: ServerAddress): NavigationOutcome = open(link, server)

    private suspend fun open(link: BitBrainsLink, server: ServerAddress?): NavigationOutcome {
        val window = PullRequestsToolWindow.getInstance(project)
        return window.viewModel.navigate(
            link,
            target = { key, place ->
                project.service<PullRequestSessions>().withSession(key) { session ->
                    LinkTargets.resolve(session, place, DraftTargets { id -> service<DraftStore>().resolve(key.account, id) })
                }
            },
            notify = { notice -> NavigationNotifications.show(project, notice) },
            server = server,
        ) { window.bringToFront() }
    }
}
