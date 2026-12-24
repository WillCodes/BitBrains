package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.ui.comment.Suggestions
import org.willcodes.bitbrains.ui.comment.CommentActions
import org.willcodes.bitbrains.ui.comment.CommentAvatars
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentWriting
import org.willcodes.bitbrains.ui.comment.EditorKey
import org.willcodes.bitbrains.ui.diff.DiffCommentContext
import org.willcodes.bitbrains.ui.diff.DiffCommentControls
import org.willcodes.bitbrains.ui.diff.DiffCommentControlsProvider
import org.willcodes.bitbrains.ui.diff.DiffLineInlay
import org.willcodes.bitbrains.ui.diff.UiDiffBundle
import org.willcodes.bitbrains.ui.review.ReviewWritings
import org.willcodes.bitbrains.ui.text.plainLabel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/** Comments written from the diff: [WritingDiffControls] for every pull request file shown. */
internal class WritingDiffControlsProvider : DiffCommentControlsProvider {
    override fun create(scope: CoroutineScope, context: DiffCommentContext): DiffCommentControls {
        val writing = ReviewWritings.getInstance(context.project).adopt(context.key, scope, context.session).comments
        return WritingDiffControls(scope, context, writing, CommentComponents.writingActions(context.project, writing, CommentAvatars.PICTURES))
    }
}

/**
 * Writing comments in one file's diff over [writing] (the pull request's, shared with its other views, so an editor
 * and its text outlive this diff viewer), without Swing beyond the components it hands to the diff.
 *
 * A new comment can be started on a line, or a range dragged in the gutter, of either side only where Bitbucket will
 * put it on the lines the user sees: in the pull request's own diff, while it is open, when the text shown was read at
 * the pull request's current source commit and (for the old side) against its current destination commit, on a line
 * the text has, of a side the file has. Its editor opens below the line. A posted comment is shown at that line marked
 * "Posted" until the diff shows its thread (placed once the comments are confirmed for that commit) or lists it; a
 * saved draft is shown by the diff at once.
 */
internal class WritingDiffControls(
    private val scope: CoroutineScope,
    private val context: DiffCommentContext,
    private val writing: CommentWriting,
    override val actions: CommentActions,
) : DiffCommentControls {
    init {
        // A posted comment stops being shown as such once the diff shows or lists its thread.
        scope.launch {
            context.settledThreads.collect { settled -> writing.forgetPosted(settled) }
        }
    }

    private val session: PullRequestSession get() = context.session

    override fun canComment(side: DiffSide, line: Int): Boolean = line >= 1 && canComment(side, LineRange.single(line))

    override fun canComment(side: DiffSide, lines: LineRange): Boolean {
        if (!context.isCurrentDiff || writing.blockedReason.value != null) return false
        val details = session.details.value.lastValue ?: return false
        if (details.state != PullRequestState.OPEN) return false
        val text = context.shownText.value ?: return false
        if (!sameCommit(text.revision, details.source.commitHash)) return false
        if (side == DiffSide.OLD && !sameCommit(text.destination, details.destination.commitHash)) return false
        if (anchorPath(side) == null) return false
        return lines.end <= text.lines(side)
    }

    private fun anchorPath(side: DiffSide): String? = if (side == DiffSide.NEW) context.file.newPath else context.file.oldPath

    override fun requestComment(side: DiffSide, lines: LineRange) {
        if (!canComment(side, lines)) return
        val path = anchorPath(side) ?: return
        val text = context.shownText.value ?: return
        val base = text.revision ?: return
        val anchor = CommentAnchor(path, side, lines)
        val opened = writing.editor(EditorKey.NewInline(anchor)) == null
        // A suggestion on the new side starts from the lines as the diff shows them.
        val shownLines = text.after?.let { after -> { Suggestions.linesOf(after, lines.start, lines.end) } }
        val editor = writing.newInline(anchor, base, text.destination, commentedLines = shownLines.takeIf { side == DiffSide.NEW })
        if (opened) editor.requestFocus(this)
    }

    override fun cancelComment(side: DiffSide, line: Int) {
        // The gutter's close button closes the editor at once, text and all, asking nothing.
        writing.editors.value.forEach { (key, editor) ->
            if (key is EditorKey.NewInline && key.anchor.side == side && key.anchor.lines.end == line) editor.close()
        }
    }

    override val inlays: StateFlow<List<DiffLineInlay>> = combine(writing.editors, writing.posted, context.settledThreads) { editors, sent, settled ->
        val editorInlays = editors.mapNotNull { (key, editor) ->
            val anchor = (key as? EditorKey.NewInline)?.anchor ?: return@mapNotNull null
            if (anchor.path != anchorPath(anchor.side)) return@mapNotNull null
            DiffLineInlay(key, anchor.side, anchor.lines.end) { inlayScope ->
                CommentComponents.inEditorInlay(CommentComponents.editor(inlayScope, context.project, editor, writing.currentUser.value, focusOwner = this))
            }
        }
        val postedInlays = sent.filter { (id, anchor) -> id !in settled && anchor.path == anchorPath(anchor.side) }.map { (id, anchor) ->
            DiffLineInlay(PostedKey(id), anchor.side, anchor.lines.end) { postedLine() }
        }
        editorInlays + postedInlays
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The comments posted at [line] of [side] the diff does not show yet; for tests. */
    fun postedAt(side: DiffSide, line: Int): List<EntityId> =
        inlays.value.filter { it.side == side && it.line == line }.mapNotNull { (it.key as? PostedKey)?.id }

    private data class PostedKey(val id: EntityId)

    private fun postedLine(): JComponent = JPanel(HorizontalLayout(GAP)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(GAP)
        add(JBLabel(UiDiffBundle.message("writing.posted"), AnimatedIcon.Default(), SwingConstants.LEFT))
        add(plainLabel(UiDiffBundle.message("writing.posted.waiting")).apply { foreground = UIUtil.getContextHelpForeground() })
    }

    private fun sameCommit(a: String?, b: String?): Boolean = a != null && b != null && CommitHashes.sameCommit(a, b)

    private companion object {
        const val GAP = 6
    }
}
