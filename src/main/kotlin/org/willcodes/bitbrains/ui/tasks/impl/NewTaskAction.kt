package org.willcodes.bitbrains.ui.tasks.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.details.PullRequestDetailsDataKeys
import org.willcodes.bitbrains.ui.tasks.TaskTarget
import org.willcodes.bitbrains.ui.tasks.TaskWriting
import org.willcodes.bitbrains.ui.tasks.TaskWritings

/** Starts a new task on the pull request whose details are shown. */
internal class NewTaskAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun writing(e: AnActionEvent): TaskWriting? {
        val project = e.project ?: return null
        if (e.getData(PullRequestDetailsDataKeys.VIEW_MODEL) == null) return null
        return e.getData(GitDataKeys.REVIEW_KEY)?.let { TaskWritings.getInstance(project).find(it) }
    }

    override fun update(e: AnActionEvent) {
        val writing = writing(e)
        e.presentation.isVisible = writing != null
        e.presentation.isEnabled = writing?.canCreate(TaskTarget.PullRequest) == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        writing(e)?.takeIf { it.canCreate(TaskTarget.PullRequest) }?.let(TasksPanelComponent::openNewTask)
    }
}
