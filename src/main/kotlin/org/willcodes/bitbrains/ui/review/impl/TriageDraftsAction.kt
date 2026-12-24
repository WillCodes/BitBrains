package org.willcodes.bitbrains.ui.review.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.review.DraftTriageTabs

/** Opens the triage view of the drafts of the pull request in the context; hidden without one. */
internal class TriageDraftsAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && e.getData(GitDataKeys.REVIEW_KEY) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val key = e.getData(GitDataKeys.REVIEW_KEY) ?: return
        DraftTriageTabs.getInstance(project).open(key)
    }
}
