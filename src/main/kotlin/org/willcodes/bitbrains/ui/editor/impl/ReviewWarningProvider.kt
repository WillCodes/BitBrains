package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.components.panels.NonOpaquePanel
import com.intellij.ui.components.panels.VerticalLayout
import org.willcodes.bitbrains.ui.text.OutsideText
import java.util.function.Function
import javax.swing.JComponent

/**
 * Draws an editor's [EditorWarnings] as the IDE's own warning banner, over the full width of that editor: the message
 * at the left, cut off with its full text as the tooltip when there is no room for it, and its link at the right. Also
 * while the IDE indexes. The IDE asks here again each time the warnings of a file change.
 */
internal class ReviewWarningProvider : EditorNotificationProvider, DumbAware {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        val warnings = project.serviceIfCreated<EditorWarnings>()?.takeIf { it.hasWarnings(file) } ?: return null
        // Asked for each of the file's editors a moment later, so what each shows is read then.
        return Function { fileEditor -> banner(warnings, fileEditor) }
    }

    private fun banner(warnings: EditorWarnings, fileEditor: FileEditor): JComponent? {
        val editor = (fileEditor as? TextEditor)?.editor ?: return null
        return banner(fileEditor, warnings.warningsOf(editor)) { warnings.resolve(editor, it) }
    }

    companion object {
        private val STATUS = EditorNotificationPanel.Status.Warning

        /** The banner of [warnings], one below the other, for the top of [fileEditor]; null when there are none. */
        fun banner(fileEditor: FileEditor?, warnings: List<EditorWarning>, resolve: (WarningRemedy) -> Unit): JComponent? {
            val panels = warnings.map { warning ->
                EditorNotificationPanel(fileEditor, STATUS).apply {
                    text = markup(warning.text)
                    // Not among the intentions at the caret: there the link's text would stand without the message.
                    warning.remedy?.let { remedy -> createActionLabel(remedy.text, Runnable { resolve(remedy) }, false) }
                }
            }
            if (panels.size <= 1) return panels.singleOrNull()
            return NonOpaquePanel(VerticalLayout(0)).also { EditorNotificationPanel.wrapPanels(panels, it, STATUS) }
        }

        /** [text] as the panel needs it, which reads its text as HTML, in the message and in the tooltip. */
        private fun markup(text: String): String = if (text.any { it == '<' || it == '&' }) OutsideText.htmlFragment(text) else text
    }
}
