package org.willcodes.bitbrains.ui.toolwindow.impl

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.ToolWindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.account.RepositoryState

/**
 * Whether the pull requests tool window is offered for a project: only while the project has a git repository with a
 * Bitbucket remote (on Bitbucket Cloud, signed in or not, or on a signed-in server). Null while the project's remotes
 * are not read yet: the window stays as it is.
 */
internal object ToolWindowAvailability {
    fun of(state: RepositoryState): Boolean? = when (state) {
        RepositoryState.Unknown -> null
        RepositoryState.NoBitbucketRemote -> false
        is RepositoryState.NoUsableAccount, is RepositoryState.Resolved -> true
    }

    /**
     * Follows [states] in [scope] and calls [apply] each time whether the window is offered changes; the window starts
     * not offered, so the first known answer is applied whatever it is.
     */
    fun follow(scope: CoroutineScope, states: Flow<RepositoryState>, apply: (Boolean) -> Unit): Job = scope.launch {
        states.map(::of).filterNotNull().distinctUntilChanged().collect { apply(it) }
    }
}

/**
 * Offers the pull requests tool window when the project's git remotes include a Bitbucket remote and takes it
 * away when the last one goes, as remotes are added, removed or edited, without a restart. Also starts closing the
 * editor tabs of accounts that are not listed any more.
 */
internal class ToolWindowAvailabilityActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        UnlistedAccountTabs.follow(PullRequestsToolWindow.getInstance(project).contentScope, project, service<AccountRegistry>())
        val states = project.service<RepositoryResolver>().state
        ToolWindowAvailability.follow(PullRequestsToolWindow.getInstance(project).contentScope, states) { available ->
            val manager = ToolWindowManager.getInstance(project)
            // Runs once the tool windows are registered, on the UI thread.
            manager.invokeLater {
                if (!project.isDisposed) manager.getToolWindow(TOOL_WINDOW_ID)?.isAvailable = available
            }
        }
    }
}
