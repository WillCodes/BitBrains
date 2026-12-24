package org.willcodes.bitbrains.ui.tasks.impl

import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.actionSystem.ShortcutSet
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.fileTypes.PlainTextLanguage
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.EditorTextField
import com.intellij.ui.LanguageTextField
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import org.willcodes.bitbrains.ui.comment.CommentAvatars
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.FieldFrame
import org.willcodes.bitbrains.ui.comment.MentionOffers
import org.willcodes.bitbrains.ui.tasks.TaskEditorViewModel
import java.awt.Dimension

/**
 * The text field of the task editor [editor]: one line, unless the task's text has several or the field [isRoomy].
 * Enter sends (while [sendable]; in a roomy field it starts another line) and Escape cancels, unless the list of people
 * `@` offers is open and takes the key. Shows the editor's text as it changes, also from another view of the same
 * editor, while [scope] runs.
 */
internal class TaskTextField(
    scope: CoroutineScope,
    private val project: Project,
    private val editor: TaskEditorViewModel,
    sendable: Boolean,
    /** What it shows while it is empty. */
    hint: String,
    /** Whether it has the room of a comment's field, and lines that wrap. */
    private val isRoomy: Boolean = false,
) : EditorTextField(
    // A document with a file behind it: without one, each letter typed closes the open list of people.
    LanguageTextField.createDocument(
        StringUtil.convertLineSeparators(editor.text.value), PlainTextLanguage.INSTANCE, project, LanguageTextField.SimpleDocumentCreator(),
    ),
    project, PlainTextFileType.INSTANCE, false, !isRoomy && '\n' !in editor.text.value,
) {
    /** Whether the text can be changed; it can be selected and copied either way. */
    var isEditable: Boolean = sendable
        set(value) {
            field = value
            (getEditor() as? EditorEx)?.isViewer = !value
        }

    init {
        val lifetime = Disposer.newDisposable("Task text field")
        setPlaceholder(hint)
        setShowPlaceholderWhenFocused(true)
        setDisposedWith(lifetime)
        getAccessibleContext().accessibleName = hint
        isOpaque = false
        background = CommentLook.FIELD_BACKGROUND
        setPreferredWidth(JBUI.scale(PREFERRED_WIDTH))
        document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                if (editor.text.value != text) editor.text.value = text
            }
        }, lifetime)
        addSettingsProvider { shown ->
            shown.isViewer = !isEditable
            if (isRoomy) shown.settings.isUseSoftWraps = true
            FieldFrame.put(shown)
            shown.contentComponent.accessibleContext.accessibleName = hint
            MentionOffers.attach(scope, project, editor.mentions, shown, CommentAvatars.INITIALS, onlyPeople = true)
        }
        if (!isRoomy) onKey(CommonShortcuts.ENTER) { if (sendable) editor.submit() }
        onKey(CommonShortcuts.ESCAPE) { editor.close() }
        TaskViews.onUi(scope, editor.text) { value -> if (text != value) text = value }
        // Last, as a scope that has ended already runs this at once; the editor is let go of on the UI thread.
        scope.coroutineContext.job.invokeOnCompletion {
            ApplicationManager.getApplication().invokeLater({ Disposer.dispose(lifetime) }, ModalityState.any())
        }
    }

    private fun onKey(keys: ShortcutSet, act: () -> Unit) {
        object : DumbAwareAction() {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = getEditor()?.let { LookupManager.getActiveLookup(it) } == null
            }

            override fun actionPerformed(e: AnActionEvent) = act()
        }.registerCustomShortcutSet(keys, this)
    }

    override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
        val shown = getEditor()?.takeIf { isRoomy && !it.isDisposed } ?: return@apply
        val frame = FieldFrame.getBorderInsets(shown.component)
        height = maxOf(height, ROOMY_LINES * shown.lineHeight + frame.top + frame.bottom)
    }

    fun focus() {
        IdeFocusManager.getInstance(project).requestFocus(this, true)
    }

    private companion object {
        const val PREFERRED_WIDTH = 240

        /** How many lines a roomy field shows at least. */
        const val ROOMY_LINES = 4
    }
}
