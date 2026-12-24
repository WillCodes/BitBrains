package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotifications
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import org.willcodes.bitbrains.ui.editor.UiEditorBundle
import java.util.concurrent.ConcurrentHashMap

/** What a warning offers to do about it, as a link. */
internal enum class WarningRemedy {
    /** Updates the project's code, so the pull request's commits are there. */
    UPDATE_PROJECT,

    /** Reads the comments again. */
    RETRY_COMMENTS,
    ;

    /** The link's text. */
    val text: String
        get() = when (this) {
            UPDATE_PROJECT -> UiEditorBundle.message("indicator.update")
            RETRY_COMMENTS -> UiEditorBundle.message("comments.retry")
        }
}

/** Why an editor does not show all of its file's review: [text], plain and possibly with words from the server, and what can be done about it. */
internal data class EditorWarning(val text: String, val remedy: WarningRemedy? = null)

/**
 * The warnings each editor of the project shows across its top now ([ReviewWarningProvider] draws them). An editor has
 * them for as long as [show] runs for it. A project service; when it goes while the project stays, as it does when the
 * plugin is unloaded, it takes the banners with it, which the IDE would leave in place.
 */
@Service(Service.Level.PROJECT)
internal class EditorWarnings(private val project: Project) : Disposable {
    private class Shown(val file: VirtualFile, val warnings: List<EditorWarning>, val resolve: (WarningRemedy) -> Unit)

    private val shown = ConcurrentHashMap<Editor, Shown>()

    /** Shows in [editor], an editor of [file], what [warnings] holds, until cancelled; [resolve] does what a warning's link offers. */
    suspend fun show(editor: Editor, file: VirtualFile, warnings: Flow<List<EditorWarning>>, resolve: (WarningRemedy) -> Unit): Nothing {
        var current: Shown? = null
        fun replace(next: Shown?) {
            // Only what was put here is taken away: another call may show warnings in the editor by now.
            current?.let { shown.remove(editor, it) }
            if (next != null) shown[editor] = next
            if (current != null || next != null) lookAgain(file)
            current = next
        }
        try {
            warnings.distinctUntilChanged().collect { list -> replace(list.takeIf { it.isNotEmpty() }?.let { Shown(file, it, resolve) }) }
            awaitCancellation()
        } finally {
            replace(null)
        }
    }

    /** The warnings [editor] shows now. */
    fun warningsOf(editor: Editor): List<EditorWarning> = shown[editor]?.warnings.orEmpty()

    /** Whether any editor of [file] shows a warning now. */
    fun hasWarnings(file: VirtualFile): Boolean = shown.values.any { it.file == file }

    /** Does what the link of a warning in [editor] offers; nothing once the editor shows no warning. */
    fun resolve(editor: Editor, remedy: WarningRemedy) {
        shown[editor]?.resolve?.invoke(remedy)
    }

    /** Has the IDE ask again what the editors of [file] show at their top. */
    private fun lookAgain(file: VirtualFile) {
        if (!project.isDisposed) EditorNotifications.getInstance(project).updateNotifications(file)
    }

    override fun dispose() {
        shown.clear()
        if (!project.isDisposed) EditorNotifications.getInstance(project).removeNotificationsForProvider(ReviewWarningProvider())
    }

    companion object {
        fun getInstance(project: Project): EditorWarnings = project.service()
    }
}
