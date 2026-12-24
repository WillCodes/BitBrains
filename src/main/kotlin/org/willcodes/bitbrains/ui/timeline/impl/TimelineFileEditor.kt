package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.panels.Wrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.SessionHolder
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.data.usable
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.review.ReviewWritings
import org.willcodes.bitbrains.ui.timeline.PullRequestTimelineViewModel
import org.willcodes.bitbrains.ui.timeline.UiTimelineBundle
import java.beans.PropertyChangeListener
import javax.swing.JComponent

/** Opens [PullRequestTimelineFile]s in a [TimelineFileEditor], in place of any other editor. */
internal class TimelineFileEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean = file is PullRequestTimelineFile

    override fun acceptRequiresReadAction(): Boolean = false

    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        TimelineFileEditor.create(project, file as PullRequestTimelineFile)

    override fun getEditorTypeId(): String = "BitBrains.Timeline"

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * The timeline of one pull request in an editor tab. The tab holds the pull request's session for as long as it is
 * open, through a [SessionHolder]; closing it cancels its work and lets the session go.
 *
 * When the account is signed out, or Bitbucket refuses its token, the timeline says it needs signing in. Once the
 * account is usable again the tab recovers in place: a session closed by signing out is replaced by a new one, shown
 * in a new view; a session still held reloads by itself what failed, and the tab reads again the snippets that failed.
 * Its "Try Again" link acquires the session again and reads it again on request.
 */
internal class TimelineFileEditor private constructor(
    private val project: Project,
    private val file: PullRequestTimelineFile,
    private val scope: CoroutineScope,
    private val context: CommentViewContext,
    private val sessions: SessionHolder,
) : UserDataHolderBase(), FileEditor {
    private class Shown(val scope: CoroutineScope, val session: PullRequestSession, val viewModel: PullRequestTimelineViewModel)

    private val holder = Wrapper()

    @Volatile
    private var shown: Shown? = null

    /** The session shown, held until the editor is disposed or a new one replaces it. */
    val session: PullRequestSession get() = current().session

    val viewModel: PullRequestTimelineViewModel get() = current().viewModel

    private fun current(): Shown = shown ?: throw IllegalStateException("The timeline editor shows a session from its creation on")

    /** Shows a new view of the session held, replacing the one shown before; on the UI thread. */
    fun attach() {
        if (!scope.isActive) return
        val session = sessions.session.value
        val child = scope.supervisedChildScope()
        val viewModel = PullRequestTimelineViewModelImpl(child, session, outdatedStore = ProjectTimelineOutdatedStore.getInstance(project)) { target -> TimelineDiffOpening.open(project, target) }
        val writing = ReviewWritings.getInstance(project).adopt(file.key, child, session)
        val panel = TimelinePanel.create(project, child, viewModel, context, reopen = { reload() }, writing = writing)
        val previous = shown
        shown = Shown(child, session, viewModel)
        previous?.scope?.cancel()
        holder.setContent(panel)
        holder.revalidate()
        holder.repaint()
    }

    /** Acquires the session again, shows it anew and reads it again: a session still held but refused before is read anew. On the UI thread. */
    fun reload() {
        sessions.reacquire()
        attach()
        shown?.viewModel?.refresh()
    }

    /** Shows each new session the holder takes, and reads the failed snippets again when the account is usable again, once no modal dialog (such as signing in) is open. */
    private fun follow() {
        val ui = Dispatchers.EDT + ModalityState.nonModal().asContextElement()
        scope.launch {
            sessions.session.collect { session -> withContext(ui) { if (shown?.session !== session) attach() } }
        }
        scope.launch {
            sessions.usableAgain.collect { withContext(ui) { shown?.viewModel?.retryFailedSnippets() } }
        }
        // A comment asked for from elsewhere: the timeline shown scrolls to its thread.
        val files = TimelineFiles.getInstance(project)
        scope.launch {
            files.reveals(file.key).filterNotNull().collect { comment ->
                withContext(ui) { shown?.viewModel?.reveal(comment) }
                files.takeReveal(file.key, comment)
            }
        }
    }

    companion object {
        /**
         * The editor of [file]: acquires the session and builds the view; [context] replaces the default comment
         * rendering, and [signedIn] whether the file's account is usable (by default, from the registry).
         */
        fun create(
            project: Project,
            file: PullRequestTimelineFile,
            context: CommentViewContext? = null,
            signedIn: Flow<Boolean>? = null,
        ): TimelineFileEditor {
            val parent = TimelineFiles.getInstance(project).scope
            val scope = parent.supervisedChildScope()
            val usable = signedIn ?: service<AccountRegistry>().usable(file.key.account)
            val open = project.service<PullRequestSessions>().open
            val sessions = SessionHolder(scope, file.key, { owner -> project.service<PullRequestSessions>().acquire(file.key, owner) }, open, usable)
            val editor = TimelineFileEditor(project, file, scope, context ?: CommentViewContext.default(account = file.key.account), sessions)
            editor.attach()
            editor.follow()
            return editor
        }
    }

    override fun getComponent(): JComponent = holder

    override fun getPreferredFocusedComponent(): JComponent? = null

    override fun getName(): String = UiTimelineBundle.message("editor.name")

    override fun getFile(): VirtualFile = file

    override fun setState(state: FileEditorState) = Unit

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = file.isValid

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() {
        scope.cancel()
    }
}
