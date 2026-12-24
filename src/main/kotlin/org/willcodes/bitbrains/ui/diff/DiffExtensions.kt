package org.willcodes.bitbrains.ui.diff

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.comment.CommentActions
import javax.swing.JComponent

/** Which comment threads a pull request's diff shows. */
internal enum class ThreadVisibility {
    /** Every thread. */
    ALL,

    /** Threads that are not resolved. */
    UNRESOLVED,

    /** None. */
    HIDDEN,
}

/** What the diff of one file is: the pull request, the file and whether it shows the pull request's current code. */
internal class DiffCommentContext(
    val project: Project,
    val key: ReviewKey,
    private val currentSession: () -> PullRequestSession,
    val file: ChangedFile,
    /** True when the diff is the pull request's own current diff, where new comments belong; false for older code. */
    val isCurrentDiff: Boolean,
    /** The text shown, null while it is read (or when the file is binary or too large). */
    val shownText: StateFlow<DiffShownText?> = MutableStateFlow<DiffShownText?>(null).asStateFlow(),
    /**
     * The threads of the file that are shown at a line or listed for the file (whatever the visibility setting), as
     * opposed to waiting to be placed or not known yet.
     */
    val settledThreads: StateFlow<Set<EntityId>> = MutableStateFlow<Set<EntityId>>(emptySet()).asStateFlow(),
) {
    /** The pull request's session now (the diff takes a new one if the previous one is closed while it is open). */
    val session: PullRequestSession get() = currentSession()
}

/**
 * The text a diff shows: the source commit it was read at ([revision]), the destination commit its old side is the
 * merge base with ([destination]), both null when not known, and the number of lines on each side; [after] is the new
 * side's text, when known.
 */
internal data class DiffShownText(val revision: String?, val destination: String?, val beforeLines: Int, val afterLines: Int, val after: String? = null) {
    fun lines(side: DiffSide): Int = if (side == DiffSide.NEW) afterLines else beforeLines
}

/** A component shown below a line of the diff, such as an editor for a new comment. Identified by [key]. */
internal class DiffLineInlay(val key: Any, val side: DiffSide, val line: Int, val create: (CoroutineScope) -> JComponent)

/**
 * Comment controls a diff of one file offers: gutter controls to start a comment on a line or a range, components
 * below lines (editors), and the controls in the comment action slots of the threads shown. The diff is read-only
 * without them.
 */
internal interface DiffCommentControls {
    /** Whether a comment can be started at [line] (1-based) on [side]; the gutter then offers it. */
    fun canComment(side: DiffSide, line: Int): Boolean

    /**
     * Whether a comment can be started on [lines] (1-based, inclusive) of [side], as when lines are selected by dragging
     * in the gutter. A range always lies on one side. By default, when both its ends can be commented.
     */
    fun canComment(side: DiffSide, lines: LineRange): Boolean = canComment(side, lines.start) && canComment(side, lines.end)

    /** The user asked to comment on [lines] of [side] (one line or a range dragged in the gutter, always on one side). */
    fun requestComment(side: DiffSide, lines: LineRange)

    /** The user cancelled the new comment at [line] of [side] from the gutter. */
    fun cancelComment(side: DiffSide, line: Int) = Unit

    /**
     * Components shown below lines, kept in place while their key stays in the list (and moved when the same key comes
     * with another line). Their lines are marked in the gutter as lines with new comments.
     */
    val inlays: StateFlow<List<DiffLineInlay>>

    /** The controls of the comment action slots (reply, edit, resolve, more) of the threads shown. */
    val actions: CommentActions

    companion object {
        /** Offers nothing. */
        val NONE: DiffCommentControls = object : DiffCommentControls {
            override fun canComment(side: DiffSide, line: Int): Boolean = false

            override fun requestComment(side: DiffSide, lines: LineRange) = Unit

            override val inlays: StateFlow<List<DiffLineInlay>> = MutableStateFlow<List<DiffLineInlay>>(emptyList()).asStateFlow()

            override val actions: CommentActions = CommentActions.NONE
        }
    }
}

/** Supplies the [DiffCommentControls] of a file's diff. The first registered provider that returns controls is used. */
internal interface DiffCommentControlsProvider {
    /** The controls for one shown file, or null for none; their coroutines run in [scope], cancelled when the file's diff is closed. */
    fun create(scope: CoroutineScope, context: DiffCommentContext): DiffCommentControls?

    companion object {
        val EP_NAME: ExtensionPointName<DiffCommentControlsProvider> = ExtensionPointName("org.willcodes.BitBrains.diffCommentControls")
    }
}
