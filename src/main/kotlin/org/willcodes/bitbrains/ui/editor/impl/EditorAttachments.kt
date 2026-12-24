package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.codeInsight.hint.HintManager
import com.intellij.collaboration.ui.codereview.comment.CodeReviewCommentUIUtil
import com.intellij.collaboration.ui.codereview.editor.CodeReviewCommentableEditorModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewComponentInlayRenderer
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorGutterActionableChangesModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorGutterChangesRenderer
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorGutterControlsRenderer
import com.intellij.collaboration.ui.codereview.editor.ReviewInEditorUtil
import com.intellij.ide.ActivityTracker
import com.intellij.collaboration.ui.codereview.editor.renderInlays
import com.intellij.diff.util.Range
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.InlayProperties
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.addComponentInlay
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.diff.PullRequestFileText
import org.willcodes.bitbrains.ui.editor.UiEditorBundle
import org.willcodes.bitbrains.ui.review.ReviewWritings
import java.util.concurrent.ConcurrentHashMap

/**
 * The review shown in each attached editor, following [core]: nothing while no review applies or the file is not one
 * the pull request changes; while the local code cannot show the review, the review toolbar offering to update and a
 * warning across the editor's top saying why; otherwise the pull request's changes in the gutter, its threads at their
 * lines, comments started from the gutter through the pull request's one writing state, the banner of listed and
 * waiting threads, warnings about what could not be read, and the toolbar. Each editor's part ends with [detach] or
 * [scope]; when it ends while the editor stays and a comment typed there is unsent, the editor says where the text is
 * kept.
 */
internal class EditorAttachments(
    private val project: Project,
    private val scope: CoroutineScope,
    private val core: EditorReviewCore,
    private val modes: ReviewModeStore,
    private val reveals: PendingReveals,
    /** [file]'s path relative to the git root at the root path given, or null when it is not under it. */
    private val pathOf: (rootPath: String, file: VirtualFile) -> String?,
    private val openDiff: (review: ActiveReview, file: ChangedFile, line: Int?) -> Unit,
    /** Updates the project's code, from the toolbar of [EditorEx]. */
    private val update: (EditorEx) -> Unit,
    /** Says in [EditorEx], still open, that a comment typed there is unsent and kept in the pull request's diff. */
    private val unsentKept: (EditorEx) -> Unit = { editor -> HintManager.getInstance().showInformationHint(editor, UiEditorBundle.message("unsent.kept")) },
) {
    private class Attachment(val model: MutableStateFlow<FileReviewModel?> = MutableStateFlow(null)) {
        @Volatile
        var job: Job? = null

        val banner = MutableStateFlow<StateFlow<FileBanner>?>(null)

        /** Whether the project's code must be updated to review this file, while the review is shown; null otherwise. */
        val updateRequired = MutableStateFlow<StateFlow<Boolean>?>(null)
    }

    private val attachments = ConcurrentHashMap<Editor, Attachment>()

    /** Starts showing the review in [editor], a text editor of [file], until [detach]; nothing when it already does. */
    fun attach(editor: EditorEx, file: VirtualFile) {
        val attachment = Attachment()
        if (attachments.putIfAbsent(editor, attachment) != null) return
        attachment.job = scope.launch { follow(editor, file, attachment) }
    }

    /** Stops showing the review in [editor] and lets go of everything it held. */
    fun detach(editor: Editor) {
        attachments.remove(editor)?.job?.cancel()
    }

    fun isAttached(editor: Editor): Boolean = attachments.containsKey(editor)

    /** The editors attached now. */
    fun editors(): Set<Editor> = attachments.keys.toSet()

    /** The file review shown in [editor] now, or null. */
    fun modelOf(editor: Editor): FileReviewModel? = attachments[editor]?.model?.value

    /** Updates the project's code, as asked from [editor]. */
    fun runUpdate(editor: EditorEx) = update(editor)

    /** True while [editor] shows a pull request's review of its file (whether review mode is on or off). */
    fun showsReview(editor: Editor): Boolean = attachments[editor]?.updateRequired?.value != null

    /**
     * True when [editor] shows the review mode indicator: while it shows a pull request's review of its file, and,
     * with review mode off (when no file of the pull request is read), in every attached editor while the checked-out
     * branch has a pull request, so review mode can be turned on again where it was turned off.
     */
    fun offersIndicator(editor: Editor): Boolean =
        attachments.containsKey(editor) && (showsReview(editor) || (!modes.mode.value.isOn && core.pullRequest.value != null))

    /** True while the review shown in [editor] needs the project's code updated first. */
    fun updateRequired(editor: Editor): Boolean = attachments[editor]?.updateRequired?.value?.value == true

    /** What [editor] shows for its file as a whole now, or null while it shows no review. */
    fun bannerOf(editor: Editor): StateFlow<FileBanner>? = attachments[editor]?.banner?.value

    private suspend fun follow(editor: EditorEx, file: VirtualFile, attachment: Attachment) {
        core.review.collectLatest { review ->
            if (review == null) return@collectLatest
            val path = pathOf(review.rootPath, file) ?: return@collectLatest
            val changes = review.files.map { files -> files?.let { ActiveReview.changedFileIn(it, path) } }
            // The same change while its path and status stay: new line counts (after a push, say) keep the view as it is.
            combine(changes.map { it?.let { change -> change.newPath to change.status } }, review.relation.map { it.reviewable }) { change, reviewable -> change to reviewable }
                .distinctUntilChanged()
                .collectLatest { (change, reviewable) ->
                    if (change == null) return@collectLatest
                    if (!reviewable) return@collectLatest showUpdateNeeded(editor, file, review, attachment)
                    coroutineScope {
                        val latest = changes.filterNotNull().stateIn(this)
                        showReview(editor, file, review, latest, attachment)
                    }
                }
        }
    }

    private suspend fun showReview(editor: EditorEx, file: VirtualFile, review: ActiveReview, latest: StateFlow<ChangedFile>, attachment: Attachment): Unit = coroutineScope {
        val changed = latest.value
        val writing = ReviewWritings.getInstance(project).adopt(review.key, this, review.session.value).comments
        val local = MutableStateFlow<List<Range>?>(null)
        val fileModel = FileReviewModel(this, review, latest, writing, local, core.mode, { file, line -> openDiff(review, file, line) })
        val editorModel = ReviewEditorModel(this, fileModel)
        val views = EditorInlayViews(project, writing, CommentViewContext.default(CommentComponents.writingActions(project, writing), review.key.account), fileModel)
        val banner = combine(fileModel.problem, fileModel.threads, review.commentsProblem, core.mode) { problem, threads, comments, mode ->
            FileBanner(FileBanner.problems(problem, comments.takeIf { mode.isOn }), threads.listed, threads.waiting)
        }
            .stateIn(this, SharingStarted.Eagerly, FileBanner.EMPTY)
        shownUpdate(attachment, review.updateRequired)
        attachment.model.value = fileModel
        attachment.banner.value = banner
        try {
            launch(Dispatchers.EDT) {
                fileModel.content.map { (it as? PullRequestFileText.Read)?.after }.distinctUntilChanged().collectLatest { text ->
                    local.value = null
                    if (text != null) ReviewInEditorUtil.trackDocumentDiffSync(text, editor.document) { local.value = it }
                }
            }
            launch(Dispatchers.EDT) {
                val changes = ReviewGutterChanges(fileModel)
                editor.putUserData(CodeReviewEditorGutterActionableChangesModel.KEY, changes)
                try {
                    CodeReviewEditorGutterChangesRenderer.render(changes, editor)
                } finally {
                    editor.putUserData(CodeReviewEditorGutterActionableChangesModel.KEY, null)
                }
            }
            launch(Dispatchers.EDT) {
                editor.putUserData(CodeReviewCommentableEditorModel.KEY, editorModel)
                try {
                    CodeReviewEditorGutterControlsRenderer.render(editorModel, editor)
                } finally {
                    editor.putUserData(CodeReviewCommentableEditorModel.KEY, null)
                }
            }
            launch(Dispatchers.EDT) { editor.renderInlays(editorModel.inlays, InlayKeys) { inlay -> views.render(this, inlay) } }
            launch(Dispatchers.EDT) { showThreads(editor, banner, views) }
            launch { showWarnings(editor, file, review, banner) }
            launch(Dispatchers.EDT) {
                val path = changed.newPath ?: return@launch
                combine(reveals.request, fileModel.threads) { request, threads -> request to threads }.collect { (request, threads) ->
                    if (request?.path == path) reveals.take(path, threads)?.let { moveTo(editor, fileModel, it) }
                }
            }
            awaitCancellation()
        } finally {
            attachment.model.value = null
            attachment.banner.value = null
            shownUpdate(attachment, null)
            if (FileReviewModel.holdsUnsentText(writing, changed) && attachments[editor] === attachment) sayUnsentKept(editor)
        }
    }

    private suspend fun showUpdateNeeded(editor: EditorEx, file: VirtualFile, review: ActiveReview, attachment: Attachment): Unit = coroutineScope {
        val writing = ReviewWritings.getInstance(project).find(review.key)?.comments
        val unsent = writing?.editors?.map { editors -> editors.values.count { it.wouldLoseText } } ?: flowOf(0)
        val banner = combine(review.relation, unsent) { relation, count -> FileBanner(listOf(FileBanner.updateNeeded(relation, count))) }
            .stateIn(this, SharingStarted.Eagerly, FileBanner(listOf(FileBanner.updateNeeded(review.relation.value, 0))))
        shownUpdate(attachment, review.updateRequired)
        attachment.banner.value = banner
        try {
            showWarnings(editor, file, review, banner)
        } finally {
            attachment.banner.value = null
            shownUpdate(attachment, null)
        }
    }

    /**
     * Records whether the review shown needs the project updated ([required], null while no review is shown), and asks
     * the editors' toolbars to look again, so the review mode indicator follows at once.
     */
    private fun shownUpdate(attachment: Attachment, required: StateFlow<Boolean>?) {
        attachment.updateRequired.value = required
        ActivityTracker.getInstance().inc()
    }

    /** Shows the warnings of [banner] across the top of [editor]; their links update the project or read the comments of [review] again. */
    private suspend fun showWarnings(editor: EditorEx, file: VirtualFile, review: ActiveReview, banner: StateFlow<FileBanner>): Nothing =
        EditorWarnings.getInstance(project).show(editor, file, banner.map { it.warnings }) { remedy ->
            when (remedy) {
                WarningRemedy.UPDATE_PROJECT -> update(editor)
                WarningRemedy.RETRY_COMMENTS -> review.retryComments()
            }
        }

    /** Shows the threads of [banner] above [editor]'s first line while it has any. */
    private suspend fun showThreads(editor: EditorEx, banner: StateFlow<FileBanner>, views: EditorInlayViews) {
        banner.map { it.hasThreads }.distinctUntilChanged().collectLatest { visible ->
            if (!visible) return@collectLatest
            coroutineScope {
                val component = CodeReviewCommentUIUtil.createEditorInlayPanel(views.banner(this, banner))
                val properties = InlayProperties().showAbove(true).relatesToPrecedingText(false).priority(BANNER_PRIORITY)
                val inlay = editor.addComponentInlay(0, properties, CodeReviewComponentInlayRenderer(component))
                try {
                    awaitCancellation()
                } finally {
                    inlay?.let(Disposer::dispose)
                }
            }
        }
    }

    private fun sayUnsentKept(editor: EditorEx) {
        scope.launch(Dispatchers.EDT) { if (!editor.isDisposed) unsentKept(editor) }
    }

    /** Moves [editor]'s caret to [thread], shown again if it was folded away. */
    fun moveTo(editor: Editor, model: FileReviewModel, thread: EditorThread) {
        model.reveal(thread.thread.id)
        editor.caretModel.moveToLogicalPosition(LogicalPosition(thread.line, 0))
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
    }

    /** Moves [editor]'s caret to the thread [id] when [editor] shows it at a line; true when it did. */
    fun moveTo(editor: Editor, id: EntityId): Boolean {
        val model = modelOf(editor) ?: return false
        val thread = model.threads.value.placed.firstOrNull { it.thread.id == id } ?: return false
        moveTo(editor, model, thread)
        return true
    }

    private companion object {
        /** Above anything else shown above the first line. */
        const val BANNER_PRIORITY = Int.MAX_VALUE
    }
}
