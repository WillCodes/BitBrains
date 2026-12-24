package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.collaboration.ui.codereview.editor.CodeReviewCommentableEditorModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorGutterActionableChangesModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorGutterControlsModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewEditorModel
import com.intellij.collaboration.ui.codereview.editor.CodeReviewInlayModel
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.util.containers.HashingStrategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.comment.CommentEditorViewModel
import org.willcodes.bitbrains.ui.comment.EditorKey
import java.util.concurrent.CopyOnWriteArrayList
import com.intellij.diff.util.LineRange as EditorLineRange
import com.intellij.openapi.vcs.ex.Range as MarkerRange

/** An inlay of the editor: a thread at its line, an editor of a new comment, or a comment just posted. Kept per [key] while it stays, so moving keeps it. */
internal sealed class EditorInlayModel : CodeReviewInlayModel {
    val editorLine: MutableStateFlow<Int?> = MutableStateFlow(null)
    val shown: MutableStateFlow<Boolean> = MutableStateFlow(true)
    override val line: StateFlow<Int?> get() = editorLine.asStateFlow()
    override val isVisible: StateFlow<Boolean> get() = shown.asStateFlow()
}

/** A thread at its line; [thread] is replaced when the thread changes. */
internal class ThreadInlay(val id: EntityId, thread: EditorThread) : EditorInlayModel() {
    val thread: MutableStateFlow<EditorThread> = MutableStateFlow(thread)
    override val key: Any get() = id
}

/** The editor of a new comment below its line. */
internal class NewCommentInlay(val editorKey: EditorKey.NewInline, val editor: CommentEditorViewModel) : EditorInlayModel() {
    override val key: Any get() = editorKey
}

/** A comment posted from here, marked as such below its line until its thread is shown. */
internal class PostedInlay(val id: EntityId) : EditorInlayModel() {
    override val key: Any get() = PostedKey(id)

    private data class PostedKey(val id: EntityId)
}

/** Inlay models are the same inlay while their keys are equal. */
internal object InlayKeys : HashingStrategy<EditorInlayModel> {
    override fun hashCode(value: EditorInlayModel?): Int = value?.key?.hashCode() ?: 0

    override fun equals(a: EditorInlayModel?, b: EditorInlayModel?): Boolean = a?.key == b?.key
}

/**
 * The review framework's editor model over one [FileReviewModel]: thread, new comment and posted comment inlays at
 * their mapped lines, gutter marks on lines with threads, and the gutter's offer of a new comment on a line or a
 * dragged range (end exclusive) where the file model allows one.
 */
internal class ReviewEditorModel(scope: CoroutineScope, val file: FileReviewModel) :
    CodeReviewEditorModel<EditorInlayModel>, CodeReviewCommentableEditorModel.WithMultilineComments {
    private val threadInlays = LinkedHashMap<EntityId, ThreadInlay>()
    private val editorInlays = LinkedHashMap<EditorKey.NewInline, NewCommentInlay>()
    private val postedInlays = LinkedHashMap<EntityId, PostedInlay>()

    override val inlays: StateFlow<Collection<EditorInlayModel>> =
        combine(file.threads, file.newComments, file.hiddenThreads, file.posted) { threads, editors, hidden, posted -> update(threads, editors, hidden, posted) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val gutterControlsState: StateFlow<CodeReviewEditorGutterControlsModel.ControlsState?> =
        combine(inlays, file.mapping, file.content, file.mode, file.writing.blockedReason) { list, mapping, content, mode, blocked ->
            val lines = list.filterIsInstance<ThreadInlay>().mapNotNull { it.editorLine.value }.toSet()
            val newLines = list.filterIsInstance<NewCommentInlay>().mapNotNull { it.editorLine.value }.toSet()
            Controls(lines, newLines, listOf(mapping, content, mode, blocked))
        }.stateIn(scope, SharingStarted.Eagerly, null)

    /** The gutter's state; [inputs] makes a new state (and a repaint) whenever what decides commentable lines changes. */
    private inner class Controls(
        override val linesWithComments: Set<Int>,
        override val linesWithNewComments: Set<Int>,
        private val inputs: List<Any?>,
    ) : CodeReviewEditorGutterControlsModel.ControlsState {
        override fun isLineCommentable(lineIdx: Int): Boolean = file.canComment(lineIdx)

        override fun equals(other: Any?): Boolean =
            other is Controls && other.linesWithComments == linesWithComments && other.linesWithNewComments == linesWithNewComments && other.inputs == inputs

        override fun hashCode(): Int = linesWithComments.hashCode() * 31 + linesWithNewComments.hashCode()
    }

    private fun update(threads: EditorThreads, editors: List<NewCommentLine>, hidden: Set<EntityId>, posted: List<PostedLine>): Collection<EditorInlayModel> = synchronized(threadInlays) {
        val seen = HashSet<EntityId>()
        for (placed in threads.placed) {
            val id = placed.thread.id
            seen += id
            val inlay = threadInlays.getOrPut(id) { ThreadInlay(id, placed) }
            inlay.thread.value = placed
            inlay.editorLine.value = placed.line
            inlay.shown.value = id !in hidden
        }
        threadInlays.keys.retainAll(seen)
        val keys = HashSet<EditorKey.NewInline>()
        for (line in editors) {
            keys += line.key
            val inlay = editorInlays[line.key]?.takeIf { it.editor === line.editor } ?: NewCommentInlay(line.key, line.editor).also { editorInlays[line.key] = it }
            inlay.editorLine.value = line.line
        }
        editorInlays.keys.retainAll(keys)
        val sent = HashSet<EntityId>()
        for (line in posted) {
            sent += line.id
            postedInlays.getOrPut(line.id) { PostedInlay(line.id) }.editorLine.value = line.line
        }
        postedInlays.keys.retainAll(sent)
        threadInlays.values.toList() + editorInlays.values.toList() + postedInlays.values.toList()
    }

    override fun canCreateComment(lineIdx: Int): Boolean = file.canComment(lineIdx)

    override fun requestNewComment(lineIdx: Int) {
        file.requestComment(lineIdx, lineIdx)
    }

    override fun cancelNewComment(lineIdx: Int) = file.cancelComment(lineIdx)

    override fun canCreateComment(lineRange: EditorLineRange): Boolean =
        lineRange.end > lineRange.start && file.canComment(lineRange.start, lineRange.end - 1)

    override fun requestNewComment(lineRange: EditorLineRange) {
        if (lineRange.end > lineRange.start) file.requestComment(lineRange.start, lineRange.end - 1)
    }

    override fun toggleComments(lineIdx: Int) = file.toggleThreads(lineIdx)
}

/**
 * The pull request's changes of one file for the framework's gutter renderer: ranges in document lines with their lines
 * in the merge base as the original text, so the gutter popup shows what the pull request replaced; its diff action
 * opens the pull request's diff of the file.
 */
internal class ReviewGutterChanges(private val file: FileReviewModel) : CodeReviewEditorGutterActionableChangesModel {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    override val reviewRanges: StateFlow<List<MarkerRange>> get() = file.markerRanges

    override fun isValid(): Boolean = true

    override var shouldHighlightDiffRanges: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            listeners.forEach { it() }
        }

    override fun getBaseContent(lines: EditorLineRange): String = file.baseContent(lines.start, lines.end)

    override fun showDiff(line: Int?) = file.showDiff(line)

    override fun addDiffHighlightListener(disposable: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(disposable) { listeners -= listener }
    }
}

