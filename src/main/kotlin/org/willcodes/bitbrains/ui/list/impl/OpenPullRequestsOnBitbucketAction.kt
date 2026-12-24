package org.willcodes.bitbrains.ui.list.impl

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import org.willcodes.bitbrains.core.data.ListTarget
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.willcodes.bitbrains.core.links.WebLinks

/** Id of the action that opens the listed repository's pull requests on Bitbucket. */
internal const val OPEN_ON_BITBUCKET_ACTION_ID: String = "BitBrains.List.OpenOnBitbucket"

/**
 * Opens Bitbucket's pull request page of the repository the list shows, in the browser. Shown beside Refresh on the
 * list's toolbar; enabled while the list has a repository.
 */
internal class OpenPullRequestsOnBitbucketAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isVisible = e.project != null
        e.presentation.isEnabled = target(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        target(e)?.let { BrowserUtil.browse(WebLinks.of(it.account).pullRequests(it.repository)) }
    }

    private fun target(e: AnActionEvent): ListTarget? = e.project?.service<PullRequestListService>()?.target?.value
}
