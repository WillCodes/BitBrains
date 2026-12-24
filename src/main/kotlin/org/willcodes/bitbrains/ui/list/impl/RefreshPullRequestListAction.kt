package org.willcodes.bitbrains.ui.list.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import org.willcodes.bitbrains.ui.list.PullRequestListUi
import org.willcodes.bitbrains.ui.list.RefreshTrigger

/**
 * Reloads the project's pull request list from Bitbucket, bypassing the response cache. Shown on the list's
 * toolbar and available from Search Everywhere; a shortcut can be assigned in the keymap.
 */
public class RefreshPullRequestListAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PullRequestListUi.getInstance(project).refresh(RefreshTrigger.MANUAL)
    }
}
