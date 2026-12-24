package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareToggleAction
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.ui.diff.UiDiffBundle

/**
 * Marks the file shown in a pull request diff viewed at the pull request's source head, or no longer viewed; the same
 * mark the changed-files tree shows, and is named after what it will do. A viewed file stays so until it changes.
 */
internal class ToggleFileViewedInDiffAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    /** The diff's view model, the path of the file shown and the source head, when all are known. */
    private fun target(e: AnActionEvent): Triple<PullRequestDiffViewModel, String, String>? {
        val vm = e.getData(DiffDataKeys.DIFF_CONTEXT)?.getUserData(PullRequestDiffKeys.VIEW_MODEL) ?: return null
        val file = e.getData(DiffDataKeys.DIFF_REQUEST)?.getUserData(PullRequestDiffKeys.FILE) ?: return null
        val head = vm.session.details.value.lastValue?.source?.commitHash?.takeIf(CommitHashes::isValid) ?: return null
        return Triple(vm, file.path.takeIf { it.isNotEmpty() } ?: return null, head)
    }

    override fun update(e: AnActionEvent) {
        super.update(e)
        val inDiff = e.getData(DiffDataKeys.DIFF_CONTEXT)?.getUserData(PullRequestDiffKeys.VIEW_MODEL) != null
        e.presentation.isVisible = inDiff
        e.presentation.text = if (isSelected(e)) UiDiffBundle.message("action.mark.unread") else templatePresentation.text
        e.presentation.isEnabled = inDiff && target(e) != null
    }

    override fun isSelected(e: AnActionEvent): Boolean {
        val (vm, path, head) = target(e) ?: return false
        // Only what is in memory already (the details view holds it while open): an update never reads from disk.
        return service<LocalStateStore>().knownState(vm.key)?.isViewedAt(path, head) == true
    }

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        val (vm, path, head) = target(e) ?: return
        service<LocalStateStore>().startSetViewed(vm.key, listOf(path), head, state)
    }
}
