package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.details.PullRequestDetailsDataKeys
import org.willcodes.bitbrains.ui.timeline.PullRequestTimelineDataKeys
import org.willcodes.bitbrains.ui.timeline.PullRequestTimelines

/** Id of the action that opens the timeline of the pull request at hand. */
internal const val OPEN_TIMELINE_ACTION_ID: String = "BitBrains.Timeline.Open"

/** Opens the timeline of the pull request shown or selected where the action is invoked; not offered inside a timeline. */
internal class OpenTimelineAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && keyOf(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val key = keyOf(e) ?: return
        PullRequestTimelines.open(project, key)
    }

    private fun keyOf(e: AnActionEvent): ReviewKey? =
        if (e.getData(PullRequestTimelineDataKeys.VIEW_MODEL) != null) null
        else e.getData(PullRequestDetailsDataKeys.VIEW_MODEL)?.key ?: e.getData(GitDataKeys.REVIEW_KEY)
}
