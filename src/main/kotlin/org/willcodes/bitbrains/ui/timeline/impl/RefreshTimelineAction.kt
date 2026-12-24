package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import org.willcodes.bitbrains.ui.timeline.PullRequestTimelineDataKeys

/** Id of the action that reads a timeline's details, comments and activity again. */
internal const val REFRESH_TIMELINE_ACTION_ID: String = "BitBrains.Timeline.Refresh"

/**
 * Reads the details, comments and activity of the timeline it is invoked in again, bypassing the response cache.
 * Shown on the timeline's toolbar and available from Search Everywhere while a timeline has the focus; a shortcut can
 * be assigned in the keymap.
 */
internal class RefreshTimelineAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.getData(PullRequestTimelineDataKeys.VIEW_MODEL) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(PullRequestTimelineDataKeys.VIEW_MODEL)?.refresh()
    }
}
