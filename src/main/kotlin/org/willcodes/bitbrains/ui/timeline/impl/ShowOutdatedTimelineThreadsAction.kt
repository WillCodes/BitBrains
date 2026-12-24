package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareToggleAction
import org.willcodes.bitbrains.ui.timeline.PullRequestTimelineDataKeys

/** Id of the action that shows or hides outdated threads in a timeline. */
internal const val SHOW_OUTDATED_TIMELINE_ACTION_ID: String = "BitBrains.Timeline.ShowOutdated"

/**
 * Shows or hides the outdated code threads of the timeline it is invoked in; the choice is remembered for the project
 * and applies to every timeline. On the timeline's toolbar and in Search Everywhere while a timeline has the focus.
 */
internal class ShowOutdatedTimelineThreadsAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = e.getData(PullRequestTimelineDataKeys.VIEW_MODEL) != null
    }

    override fun isSelected(e: AnActionEvent): Boolean = e.getData(PullRequestTimelineDataKeys.VIEW_MODEL)?.showOutdated?.value ?: true

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        e.getData(PullRequestTimelineDataKeys.VIEW_MODEL)?.setShowOutdated(state)
    }
}
