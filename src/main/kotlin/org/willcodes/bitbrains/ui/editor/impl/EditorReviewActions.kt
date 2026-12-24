package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import org.willcodes.bitbrains.ui.editor.UiEditorBundle

/**
 * Hands each main editor of a local file to its project's [EditorReviewService] when it is created, and takes it
 * back when it is released. Nothing else runs here.
 */
internal class EditorReviewListener : EditorFactoryListener {
    override fun editorCreated(event: EditorFactoryEvent) {
        val editor = event.editor as? EditorEx ?: return
        if (editor.editorKind != EditorKind.MAIN_EDITOR) return
        val project = editor.project?.takeUnless { it.isDisposed || it.isDefault } ?: return
        val file = FileDocumentManager.getInstance().getFile(editor.document)?.takeIf { it.isInLocalFileSystem } ?: return
        EditorReviewService.getInstance(project).register(editor, file)
    }

    override fun editorReleased(event: EditorFactoryEvent) {
        val project = event.editor.project?.takeUnless { it.isDisposed || it.isDefault } ?: return
        EditorReviewService.getInstance(project).unregister(event.editor)
    }
}

/** True when [project] has a Bitbucket repository, so the review actions apply to it. */
private fun appliesTo(project: Project?): Boolean = project != null && !project.isDisposed && EditorReviewService.getInstance(project).hasTarget()

/** Turns review mode in the editor on and off for the project; remembered with the project. Shown only in projects with a Bitbucket repository. */
internal class ToggleReviewModeAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = appliesTo(e.project)
    }

    override fun isSelected(e: AnActionEvent): Boolean = e.project?.let { ProjectReviewModeStore.getInstance(it).mode.value.isOn } ?: false

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        val store = ProjectReviewModeStore.getInstance(e.project ?: return)
        store.set(if (state) store.lastOn() else ReviewMode.OFF)
    }
}

/** Moves to the next ([forward]) or previous comment thread of the pull request, across its files. */
internal abstract class MoveToCommentAction(private val forward: Boolean) : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = appliesTo(project) && project != null &&
            EditorReviewService.getInstance(project).hasStops(e.getData(CommonDataKeys.EDITOR))
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val service = EditorReviewService.getInstance(project)
        val editor = e.getData(CommonDataKeys.EDITOR)
        val target = service.target(editor, forward)
        if (target == null) {
            editor?.let { HintManager.getInstance().showInformationHint(it, UiEditorBundle.message(if (forward) "navigation.last" else "navigation.first")) }
            return
        }
        service.navigate(editor, target)
    }
}

internal class NextCommentAction : MoveToCommentAction(forward = true)

internal class PreviousCommentAction : MoveToCommentAction(forward = false)

/**
 * Starts a review comment on the caret's line, or the selected lines, of a file the pull request changes. Where none
 * can be started (a line changed locally is not in the pull request) it says why instead.
 */
internal class NewCommentAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val editor = e.getData(CommonDataKeys.EDITOR)
        e.presentation.isEnabledAndVisible = appliesTo(project) && project != null && editor != null &&
            EditorReviewService.getInstance(project).modelOf(editor) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val model = EditorReviewService.getInstance(project).modelOf(editor) ?: return
        val selection = editor.selectionModel
        val (start, end) = commentLines(editor.document, selection.hasSelection(), selection.selectionStart, selection.selectionEnd, editor.caretModel.logicalPosition.line)
        val refusal = model.refusal(start, end)
        if (refusal != null) {
            HintManager.getInstance().showInformationHint(editor, refusal.message())
            return
        }
        model.requestComment(start, end)
    }

    companion object {
        /**
         * The document lines (0-based, inclusive) a comment started from the caret or a selection covers: the caret's
         * line ([caretLine]) without a selection, else the selected lines, where a selection ending at the start of a
         * line does not take that line.
         */
        fun commentLines(document: Document, hasSelection: Boolean, selectionStart: Int, selectionEnd: Int, caretLine: Int): Pair<Int, Int> {
            if (!hasSelection) return caretLine to caretLine
            val first = document.getLineNumber(selectionStart)
            val endLine = document.getLineNumber(selectionEnd)
            val last = if (endLine > first && document.getLineStartOffset(endLine) == selectionEnd) endLine - 1 else endLine
            return first to maxOf(first, last)
        }
    }
}
