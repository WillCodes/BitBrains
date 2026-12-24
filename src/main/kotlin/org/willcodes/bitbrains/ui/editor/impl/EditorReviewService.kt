package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.git.CurrentBranchState
import org.willcodes.bitbrains.ui.comment.RepositoryPaths
import org.willcodes.bitbrains.ui.details.ChangedFileDiffRequest
import org.willcodes.bitbrains.ui.details.CommitSelection
import org.willcodes.bitbrains.ui.details.DiffLine
import org.willcodes.bitbrains.ui.details.FilesComparison
import org.willcodes.bitbrains.ui.details.PullRequestDiffOpener
import org.willcodes.bitbrains.ui.diff.NewSideThread
import org.willcodes.bitbrains.ui.editor.UiEditorBundle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent

/**
 * In-editor review for a project: chooses the pull request of the checked-out branch ([core]) and shows its review in
 * every editor of a file it changes, while review mode is on ([EditorAttachments]). Editors are only noted while the
 * project has no Bitbucket repository; nothing runs for them until it has one. A project service; everything ends
 * with the project, and each editor's part with the editor.
 */
@Service(Service.Level.PROJECT)
internal class EditorReviewService(private val project: Project, private val scope: CoroutineScope) {
    val modes: ReviewModeStore get() = ProjectReviewModeStore.getInstance(project)

    val core: EditorReviewCore by lazy {
        val branch = CurrentBranchState.getInstance(project).state
            .map { info -> info?.let { BranchState(it.rootPath, it.account, it.pullRequests, it.localHead) } }
            .stateIn(scope, SharingStarted.Eagerly, null)
        EditorReviewCore(scope, branch, modes, GitCommitAncestry(project)) { project.service<PullRequestSessions>() }
    }

    val reveals = PendingReveals()

    private val attachments by lazy {
        EditorAttachments(project, scope, core, modes, reveals, ::relativePath, ::openDiff, ::updateProject)
    }

    private val registered = ConcurrentHashMap<EditorEx, VirtualFile>()
    private val following = AtomicBoolean()

    /** True when the project has a Bitbucket repository, so review mode applies to it. */
    fun hasTarget(): Boolean = project.service<RepositoryResolver>().target.value != null

    /** Notes [editor], a text editor of [file], and shows the review in it whenever the project has a Bitbucket repository. */
    fun register(editor: EditorEx, file: VirtualFile) {
        registered[editor] = file
        followTarget()
        if (hasTarget()) attachIfRegistered(editor, file)
    }

    /**
     * Attaches [editor] unless it was forgotten meanwhile: [unregister] forgets before it detaches, so an editor
     * forgotten while it was being attached is detached here or there, never left attached.
     */
    private fun attachIfRegistered(editor: EditorEx, file: VirtualFile) {
        if (registered[editor] !== file) return
        attachments.attach(editor, file)
        if (registered[editor] !== file) attachments.detach(editor)
    }

    /** Forgets [editor] and stops showing the review in it. */
    fun unregister(editor: Editor) {
        registered.remove(editor)
        if (following.get()) attachments.detach(editor)
    }

    private fun followTarget() {
        if (!following.compareAndSet(false, true)) return
        scope.launch {
            project.service<RepositoryResolver>().target.map { it != null }.distinctUntilChanged().collect { has ->
                if (has) {
                    registered.forEach { (editor, file) -> attachIfRegistered(editor, file) }
                } else {
                    attachments.editors().forEach(attachments::detach)
                }
            }
        }
    }

    /** The file review shown in [editor] now, or null. */
    fun modelOf(editor: Editor): FileReviewModel? = if (following.get()) attachments.modelOf(editor) else null

    /** True when [editor] shows the review mode indicator, with review mode on or off (see [EditorAttachments.offersIndicator]). */
    fun offersIndicator(editor: Editor): Boolean = following.get() && attachments.offersIndicator(editor)

    /** The pull request the review mode indicator of [editor] is about: the one shown in it, else the branch's; null without one. */
    fun pullRequestOf(editor: Editor): ReviewKey? = if (following.get()) attachments.modelOf(editor)?.key ?: core.pullRequest.value else null

    /** True while the review shown in [editor] needs the project's code updated first. */
    fun updateRequired(editor: Editor): Boolean = following.get() && attachments.updateRequired(editor)

    /** Updates the project's code from [editor], as the review mode menu offers when the review needs it. */
    fun updateFrom(editor: EditorEx) = updateProject(editor)

    /** True when "next comment" or "previous comment" has anywhere to go; cheap, for action updates. */
    fun hasStops(editor: Editor?): Boolean {
        if (!following.get() || !hasTarget()) return false
        val review = core.shown.value ?: return false
        return review.stops.value.isNotEmpty() || editor?.let(::modelOf)?.threads?.value?.placed?.isNotEmpty() == true
    }

    /** The thread "next comment" ([forward]) or "previous comment" goes to from [editor]'s caret, or null. */
    fun target(editor: Editor?, forward: Boolean): CommentTarget? {
        val review = core.shown.value ?: return null
        val files = review.files.value ?: return null
        val model = editor?.let(::modelOf)
        val line = editor?.caretModel?.logicalPosition?.line?.plus(1) ?: 0
        val stops = review.stops.value
        return EditorNavigation.target(files, model?.file, line, forward) { file ->
            if (model != null && file == model.file) {
                val hidden = model.hiddenThreads.value
                model.threads.value.placed.filter { it.thread.id !in hidden }.map { NewSideThread(it.thread, it.line + 1) }
            } else {
                file.newPath?.let(stops::get).orEmpty()
            }
        }
    }

    /** Moves to the thread [target] names: in [editor] when it shows that file, else in the file's editor, opened for it. */
    fun navigate(editor: Editor?, target: CommentTarget) {
        reveals.clear()
        val model = editor?.let(::modelOf)
        if (editor != null && model != null && model.file == target.file) {
            attachments.moveTo(editor, target.thread)
            return
        }
        val review = core.shown.value ?: return
        val path = target.file.newPath ?: return
        val root = LocalFileSystem.getInstance().findFileByPath(review.rootPath) ?: return
        val file = RepositoryPaths.fileIn(root, path) ?: return
        val request = reveals.ask(path, target.thread)
        scope.launch {
            delay(PendingReveals.TIMEOUT_MILLIS)
            reveals.expire(request)
        }
        // Opens the file with the caret at the thread's line; the editor's review reveals the thread once it is placed.
        OpenFileDescriptor(project, file, (target.line - 1).coerceAtLeast(0), 0).navigate(true)
    }

    private fun openDiff(review: ActiveReview, file: ChangedFile, line: Int?) {
        val files = review.files.value ?: return
        val request = ChangedFileDiffRequest(
            review.key, file, CommitSelection.All, files, FilesComparison.WholePullRequest(review.head.value), line?.let { DiffLine(DiffSide.NEW, it) },
        )
        PullRequestDiffOpener.get().open(project, request, focus = true)
    }

    /**
     * Runs the IDE's own "Update Project", which pulls the branch as the user has set it to; says in [editor] why when
     * it cannot run there now.
     */
    private fun updateProject(editor: EditorEx) {
        update(project, ActionManager.getInstance().getAction(UPDATE_PROJECT_ACTION), editor.contentComponent) { reason ->
            ApplicationManager.getApplication().invokeLater {
                if (!editor.isDisposed) HintManager.getInstance().showInformationHint(editor, reason)
            }
        }
    }

    companion object {
        /**
         * Runs [action], the IDE's "Update Project", from [component], or gives [say] why it cannot run: an update or a
         * commit of [project] is still running, which is no fault of the branch, or anything else (as for a branch with
         * no upstream).
         */
        fun update(project: Project, action: AnAction?, component: JComponent, say: (reason: String) -> Unit) {
            if (ProjectLevelVcsManager.getInstance(project).isBackgroundVcsOperationRunning) return say(UiEditorBundle.message("update.busy"))
            runOrSay(action, component) { say(UiEditorBundle.message("update.cannot.run")) }
        }

        /** Runs [action] from [component], or calls [cannotRun] when there is no such action or it is disabled there. */
        fun runOrSay(action: AnAction?, component: JComponent, cannotRun: () -> Unit) {
            if (action == null) return cannotRun()
            ActionManager.getInstance().tryToExecute(action, null, component, ACTION_PLACE, true).doWhenRejected(Runnable { cannotRun() })
        }

        /** The IDE's "Update Project" action. */
        const val UPDATE_PROJECT_ACTION: String = "Vcs.UpdateProject"

        private const val ACTION_PLACE = "BitBrains.Editor.Review"

        fun getInstance(project: Project): EditorReviewService = project.service()

        /** [file]'s path relative to the git root at [rootPath], or null when it is not under it. */
        fun relativePath(rootPath: String, file: VirtualFile): String? {
            val root = LocalFileSystem.getInstance().findFileByPath(rootPath) ?: return null
            return VfsUtilCore.getRelativePath(file, root, '/')
        }
    }
}
