package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import org.willcodes.bitbrains.ui.diff.ThreadVisibility
import org.willcodes.bitbrains.ui.diff.UiDiffBundle

/** The view model of the pull request diff an action was invoked in, or null elsewhere. */
private fun AnActionEvent.diffViewModel(): PullRequestDiffViewModel? =
    getData(DiffDataKeys.DIFF_CONTEXT)?.getUserData(PullRequestDiffKeys.VIEW_MODEL)

/**
 * Moves to the next or previous thread of a pull request diff, across files, among the threads shown, both sides in
 * the order the diff shows them: from the last place moved to, a thread or the user's caret in either side, so it
 * works and is enabled as it should be whichever side has the focus, or none. Moving puts the caret on the thread's
 * line.
 */
internal abstract class ThreadNavigationAction(private val forward: Boolean) : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val vm = e.diffViewModel()
        e.presentation.isVisible = vm != null
        e.presentation.isEnabled = vm != null && vm.navigation.value.let { if (forward) it.hasNext else it.hasPrevious }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val vm = e.diffViewModel() ?: return
        val target = (if (forward) vm.nextThread() else vm.previousThread()) ?: return
        vm.goTo(target)
    }
}

/**
 * Comments on the lines selected in a pull request diff (or the caret's line without a selection), on one side: the
 * way to comment on several lines without dragging in the gutter. In the diff's toolbar and its text's context menu,
 * named for the lines it comments on; disabled where they cannot be commented on (lines of both sides, or none the
 * writing allows).
 */
internal class CommentOnSelectionAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    private fun target(e: AnActionEvent): Pair<DiffViewerSupport, Pair<org.willcodes.bitbrains.core.model.DiffSide, org.willcodes.bitbrains.core.model.LineRange>>? {
        val viewer = e.getData(DiffDataKeys.DIFF_VIEWER) ?: return null
        val support = DiffViewerSupport.existing(viewer) ?: return null
        val editor = e.getData(CommonDataKeys.EDITOR)?.takeIf { candidate -> ViewerScroll.editors(viewer).any { it === candidate } }
            ?: ViewerScroll.editors(viewer).firstOrNull { it.contentComponent.hasFocus() }
            ?: (viewer as? com.intellij.diff.tools.util.side.TwosideTextDiffViewer)?.currentEditor
            ?: ViewerScroll.editors(viewer).singleOrNull()
            ?: return null
        val lines = ViewerScroll.selectedLines(viewer, editor) ?: return null
        return support to lines
    }

    override fun update(e: AnActionEvent) {
        val inDiff = e.diffViewModel() != null
        e.presentation.isVisible = inDiff
        if (!inDiff) return
        val target = target(e)
        val lines = target?.second?.second
        e.presentation.isEnabled = target != null && target.first.controls.canComment(target.second.first, target.second.second)
        e.presentation.text = when {
            lines == null -> UiDiffBundle.message("action.BitBrains.Diff.CommentOnSelection.text")
            lines.start == lines.end -> UiDiffBundle.message("comment.on.line", lines.start)
            else -> UiDiffBundle.message("comment.on.lines", lines.start, lines.end)
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (support, location) = target(e) ?: return
        if (support.controls.canComment(location.first, location.second)) support.controls.requestComment(location.first, location.second)
    }
}

/** Reads the file shown in a pull request diff again, as after a failed read. */
internal class ReloadFileAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun file(e: AnActionEvent) = e.getData(DiffDataKeys.DIFF_REQUEST)?.getUserData(PullRequestDiffKeys.FILE)

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.diffViewModel() != null && file(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val file = file(e) ?: return
        e.diffViewModel()?.reload(file)
    }
}

internal class NextThreadAction : ThreadNavigationAction(forward = true)

internal class PreviousThreadAction : ThreadNavigationAction(forward = false)

/** Chooses which threads pull request diffs show; remembered for the project. */
internal abstract class ThreadVisibilityAction(private val visibility: ThreadVisibility) : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = e.diffViewModel() != null
    }

    override fun isSelected(e: AnActionEvent): Boolean = e.diffViewModel()?.visibility?.value == visibility

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        if (state) e.diffViewModel()?.setVisibility(visibility)
    }
}

internal class ShowAllThreadsAction : ThreadVisibilityAction(ThreadVisibility.ALL) {
    override fun isSelected(e: AnActionEvent): Boolean {
        val vm = e.diffViewModel() ?: return false
        return super.isSelected(e) || (vm.visibility.value == ThreadVisibility.UNRESOLVED && !vm.offersUnresolved)
    }
}

internal class ShowUnresolvedThreadsAction : ThreadVisibilityAction(ThreadVisibility.UNRESOLVED) {
    override fun update(e: AnActionEvent) {
        super.update(e)
        if (e.diffViewModel()?.offersUnresolved == false) e.presentation.isEnabledAndVisible = false
    }
}

internal class HideThreadsAction : ThreadVisibilityAction(ThreadVisibility.HIDDEN)

/**
 * Shows or hides the outdated threads listed above the file in pull request diffs; remembered for the project. Threads
 * at their lines are not affected.
 */
internal class ShowOutdatedThreadsAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = e.diffViewModel() != null
    }

    override fun isSelected(e: AnActionEvent): Boolean = e.diffViewModel()?.showOutdated?.value ?: true

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        e.diffViewModel()?.setShowOutdated(state)
    }
}
