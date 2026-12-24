package org.willcodes.bitbrains.ui.create.impl

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.PopupHandler
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.ui.create.UiCreateBundle
import javax.swing.JComponent

/**
 * The context menu of the preview's changed files, over the [selected] ones: Show Diff and Go to Source, each also on
 * its usual shortcut in the list.
 */
internal class PreviewFileActions(
    private val selected: () -> List<ChangedFile>,
    private val showDiff: (ChangedFile) -> Unit,
    private val goToSource: (List<ChangedFile>) -> Unit,
) {
    val showDiffAction: DumbAwareAction = object : DumbAwareAction(UiCreateBundle.message("preview.file.diff"), UiCreateBundle.message("preview.file.diff.description"), AllIcons.Actions.Diff) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = selected().isNotEmpty()
        }

        override fun actionPerformed(e: AnActionEvent) {
            selected().firstOrNull()?.let(showDiff)
        }
    }

    val goToSourceAction: DumbAwareAction = object : DumbAwareAction(UiCreateBundle.message("preview.file.source"), UiCreateBundle.message("preview.file.source.description"), null) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = withSource().isNotEmpty()
            // The menu shows it over the item, and the description in the status bar.
            e.presentation.putClientProperty(ActionUtil.TOOLTIP_TEXT, noSource())
            e.presentation.description = noSource() ?: templatePresentation.description
        }

        override fun actionPerformed(e: AnActionEvent) = goToSource(withSource())
    }

    /** The selected files that exist on the source side. */
    private fun withSource(): List<ChangedFile> = selected().filter { it.newPath != null }

    /** Why there is no source to go to; null when there is one, or nothing is selected. */
    private fun noSource(): String? =
        UiCreateBundle.message("preview.file.source.deleted").takeIf { selected().isNotEmpty() && withSource().isEmpty() }

    fun installOn(list: JComponent) {
        showDiffAction.registerCustomShortcutSet(CommonShortcuts.getDiff(), list)
        goToSourceAction.registerCustomShortcutSet(CommonShortcuts.getEditSource(), list)
        PopupHandler.installPopupMenu(list, DefaultActionGroup(showDiffAction, goToSourceAction), PLACE)
    }

    private companion object {
        const val PLACE = "BitBrains.Create.ChangedFiles"
    }
}
