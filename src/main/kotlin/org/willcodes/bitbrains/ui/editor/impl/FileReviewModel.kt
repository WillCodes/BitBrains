package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.diff.comparison.DiffTooBigException
import com.intellij.diff.util.Range
import com.intellij.openapi.progress.DumbProgressIndicator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.comment.Suggestions
import org.willcodes.bitbrains.ui.comment.CommentEditorViewModel
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentWriting
import org.willcodes.bitbrains.ui.comment.EditorKey
import org.willcodes.bitbrains.ui.diff.NewSideThreads
import org.willcodes.bitbrains.ui.diff.PullRequestFileText
import org.willcodes.bitbrains.ui.editor.UiEditorBundle
import com.intellij.openapi.vcs.ex.Range as MarkerRange

/**
 * A thread shown in the editor at document [line] (0-based): its lines in the pull request's text are [lines]
 * (1-based); [editedLocally] when local edits changed any of them, so it sits at the nearest line still there.
 */
internal data class EditorThread(val thread: CommentThreadViewModel, val line: Int, val lines: LineRange, val editedLocally: Boolean)

/**
 * The threads of one file in the editor: [placed] at their lines, [listed] for the file as a whole (comments on the
 * file itself, on the old side, outdated ones, and those written on code the editor does not show), and [waiting] for
 * the file's text or the comments' confirmation. [settled] once the text and the local changes are known, so what is
 * neither placed nor waiting will not be placed.
 */
internal data class EditorThreads(
    val placed: List<EditorThread> = emptyList(),
    val listed: List<CommentThreadViewModel> = emptyList(),
    val waiting: List<CommentThreadViewModel> = emptyList(),
    val settled: Boolean = false,
) {
    val isEmpty: Boolean get() = placed.isEmpty() && listed.isEmpty() && waiting.isEmpty()

    /** Every thread shown here, placed, listed or waiting, by id. */
    val shownIds: Set<EntityId> get() = (placed.map { it.thread.id } + listed.map { it.id } + waiting.map { it.id }).toSet()

    companion object {
        val EMPTY: EditorThreads = EditorThreads()
    }
}

/** An editor for a new comment shown below document [line] (0-based). */
internal data class NewCommentLine(val key: EditorKey.NewInline, val editor: CommentEditorViewModel, val line: Int)

/** A comment posted from here, shown below document [line] (0-based) until its thread is shown. */
internal data class PostedLine(val id: EntityId, val line: Int)

/** Why no comment can be started at a line, worded for display only when asked ([message]). */
internal sealed interface CommentRefusal {
    fun message(): String

    data object NotReady : CommentRefusal {
        override fun message() = UiEditorBundle.message("comment.refused.not.ready")
    }

    data object Closed : CommentRefusal {
        override fun message() = UiEditorBundle.message("comment.refused.closed")
    }

    data object OldText : CommentRefusal {
        override fun message() = UiEditorBundle.message("comment.refused.old.text")
    }

    data object LocalChange : CommentRefusal {
        override fun message() = UiEditorBundle.message("comment.refused.local.change")
    }

    data object NotInPullRequest : CommentRefusal {
        override fun message() = UiEditorBundle.message("comment.refused.not.in.pull.request")
    }

    data object Off : CommentRefusal {
        override fun message() = UiEditorBundle.message("comment.refused.off")
    }

    /** The writing state refuses, for [reason] (already worded). */
    data class Blocked(val reason: String) : CommentRefusal {
        override fun message() = reason
    }
}

/**
 * The review of one file in one editor, without Swing: the pull request's changes as gutter ranges, the threads at
 * their lines, new comment editors, and where a comment can be started. Lines are mapped from the pull request's text
 * of the file (at its current source commit) to the document through [localChanges], the document's differences from
 * that text (null until they are known), so threads stay at their lines while the file has local edits, and new
 * comments are offered only on lines that are in the pull request.
 *
 * Threads are placed by the diff's rules for its new side ([org.willcodes.bitbrains.ui.diff.PlaceableThreads]). The
 * text is read again when reading failed (after [retryDelay] for each attempt) and when the session reads the pull
 * request's changes again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class FileReviewModel(
    private val scope: CoroutineScope,
    private val review: ActiveReview,
    /** The file's change as the pull request lists it now; its path and status stay, its line counts may change. */
    private val changedFile: StateFlow<ChangedFile>,
    val writing: CommentWriting,
    private val localChanges: StateFlow<List<Range>?>,
    val mode: StateFlow<ReviewMode>,
    private val openDiff: (file: ChangedFile, line: Int?) -> Unit = { _, _ -> },
    private val retryDelay: (attempt: Int) -> Long = DEFAULT_RETRY_DELAY,
) {
    constructor(
        scope: CoroutineScope,
        review: ActiveReview,
        file: ChangedFile,
        writing: CommentWriting,
        localChanges: StateFlow<List<Range>?>,
        mode: StateFlow<ReviewMode>,
        openDiff: (file: ChangedFile, line: Int?) -> Unit = { _, _ -> },
        retryDelay: (attempt: Int) -> Long = DEFAULT_RETRY_DELAY,
    ) : this(scope, review, MutableStateFlow(file), writing, localChanges, mode, openDiff, retryDelay)

    /** The pull request reviewed. */
    val key: ReviewKey get() = review.key

    /** The file's change as the pull request lists it now. */
    val file: ChangedFile get() = changedFile.value

    private val mutableContent = MutableStateFlow<PullRequestFileText?>(null)

    /** True once the text was read the first time, whatever came of it. */
    private val readOnce = MutableStateFlow(false)

    /** The pull request's text of the file at its current source commit; null while it is read. */
    val content: StateFlow<PullRequestFileText?> = mutableContent.asStateFlow()

    /** The texts when they were read in full. */
    val texts: PullRequestFileText.Read? get() = content.value as? PullRequestFileText.Read

    /** The mapping between the pull request's text and the document, null until the local changes are known. */
    val mapping: StateFlow<LineMapping?> = localChanges.map { it?.let(::LineMapping) }.stateIn(scope, SharingStarted.Eagerly, null)

    private val hidden = MutableStateFlow<Set<EntityId>>(emptySet())

    /** The diff's placement of the file's threads on its new side, for the review mode. */
    private val placement: StateFlow<NewSideThreads> = combine(
        review.threads,
        review.confirmed,
        content,
        combine(review.details, changedFile) { details, file -> details to file },
        mode,
    ) { threads, confirmed, content, (details, file), mode ->
        if (!mode.isOn) NewSideThreads.EMPTY
        else threads.onNewSide(file, content, confirmed, details?.destination?.commitHash, mode.visibility)
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, NewSideThreads.EMPTY)

    /**
     * The threads as the editor shows them now. Before the text was read the first time, threads that only wait for
     * it are not shown as waiting: they are placed a moment later, and the banner does not appear and go meanwhile.
     */
    val threads: StateFlow<EditorThreads> = combine(placement, mapping, content, mode, readOnce) { placement, mapping, content, mode, read ->
        if (!mode.isOn) return@combine EditorThreads.EMPTY
        if (!read) return@combine EditorThreads(listed = placement.listed)
        // Until the local changes are known no line can be named; the threads at lines follow in a moment.
        if (mapping == null) return@combine EditorThreads(listed = placement.listed, waiting = placement.pending)
        val placed = placement.placed.mapNotNull { at ->
            val anchor = at.thread.anchor ?: return@mapNotNull null
            val mapped = mapping.toDocument(anchor.lines.end - 1)
            val edited = mapped.editedLocally || mapping.edited(anchor.lines.start - 1, anchor.lines.end - 1)
            EditorThread(at.thread, mapped.line, anchor.lines, edited)
        }
        EditorThreads(placed.sortedBy { it.line }, placement.listed, placement.pending, settled = content != null)
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, EditorThreads.EMPTY)

    /** What keeps the file's text from being shown, worded for display; null while it is read or once it is. */
    val problem: StateFlow<String?> = content.map { content ->
        when (content) {
            null, is PullRequestFileText.Read -> null
            is PullRequestFileText.Failed -> UiEditorBundle.message("file.problem.failed")
            PullRequestFileText.Binary -> UiEditorBundle.message("file.problem.binary")
            PullRequestFileText.TooLarge -> UiEditorBundle.message("file.problem.too.large")
            PullRequestFileText.Mismatch, PullRequestFileText.Unavailable -> UiEditorBundle.message("file.problem.unavailable")
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** The threads the user folded away from the gutter, by id. */
    val hiddenThreads: StateFlow<Set<EntityId>> = hidden.asStateFlow()

    /** Editors of new comments on this file's new side, at their mapped lines. */
    val newComments: StateFlow<List<NewCommentLine>> = combine(writing.editors, mapping, mode) { editors, mapping, mode ->
        if (!mode.isOn || mapping == null) return@combine emptyList()
        editors.mapNotNull { (key, editor) ->
            val anchor = (key as? EditorKey.NewInline)?.anchor ?: return@mapNotNull null
            if (anchor.side != DiffSide.NEW || anchor.path != file.newPath) return@mapNotNull null
            NewCommentLine(key, editor, mapping.toDocument(anchor.lines.end - 1).line)
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Comments posted from an editor on this file's new side whose threads are not shown here yet, at their mapped lines. */
    val posted: StateFlow<List<PostedLine>> = combine(writing.posted, threads, mapping, mode) { posted, threads, mapping, mode ->
        if (!mode.isOn || mapping == null) return@combine emptyList()
        val shown = threads.shownIds
        posted.mapNotNull { (id, anchor) ->
            if (id in shown || anchor.side != DiffSide.NEW || anchor.path != file.newPath) null
            else PostedLine(id, mapping.toDocument(anchor.lines.end - 1).line)
        }.sortedBy { it.line }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The pull request's changed lines of the file: in the pull request's text (2) against its merge base (1). */
    private val changes: StateFlow<List<Range>?> = content.map { content ->
        val texts = content as? PullRequestFileText.Read ?: return@map null
        try {
            ComparisonManager.getInstance().compareLines(texts.before, texts.after, ComparisonPolicy.DEFAULT, DumbProgressIndicator.INSTANCE)
                .map { Range(it.startLine1, it.endLine1, it.startLine2, it.endLine2) }
        } catch (_: DiffTooBigException) {
            null
        }
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, null)

    /** The pull request's changes as gutter ranges in document lines, with their lines in the merge base as the original; sorted, never overlapping. */
    val markerRanges: StateFlow<List<MarkerRange>> = combine(changes, mapping, mode) { changes, mapping, mode ->
        if (!mode.isOn || changes == null || mapping == null) return@combine emptyList()
        mergeOverlapping(
            changes.map { change ->
                val start = mapping.boundaryToDocument(change.start2, atStart = true)
                val end = maxOf(start, mapping.boundaryToDocument(change.end2, atStart = false))
                MarkerRange(start, end, change.start1, change.end1)
            },
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val beforeLines: StateFlow<List<String>> = content.map { (it as? PullRequestFileText.Read)?.before?.split('\n').orEmpty() }
        .flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        scope.launch {
            // Read again at each new source commit, and when the session reads the changes again while what was read
            // is not the text in full; a failed read is tried again after a pause.
            // The pause grows with each failure in a row at the same commit; a refresh reads at once but does not
            // shorten the next pause.
            var failures = 0
            var failuresAt: String? = null
            combine(review.head, review.refreshes) { head, _ -> head }.collectLatest { head ->
                if (head == null) {
                    mutableContent.value = null
                    return@collectLatest
                }
                if (head != failuresAt) {
                    failures = 0
                    failuresAt = head
                }
                val current = mutableContent.value
                if (current is PullRequestFileText.Read && CommitHashes.sameCommit(current.revision, head)) return@collectLatest
                if (current is PullRequestFileText.Read) mutableContent.value = null
                while (true) {
                    val read = review.texts(file, head)
                    mutableContent.value = read
                    readOnce.value = true
                    if (read !is PullRequestFileText.Failed) {
                        failures = 0
                        break
                    }
                    delay(retryDelay(failures++))
                }
            }
        }
        // A posted comment stops being shown as such once its thread is shown here.
        scope.launch {
            combine(writing.posted, threads) { posted, threads -> posted.keys.intersect(threads.shownIds) }.collect { shown ->
                if (shown.isNotEmpty()) writing.forgetPosted(shown)
            }
        }
    }

    /** The merge base's text of lines [start]..[end] (0-based, end exclusive), joined with line breaks. */
    fun baseContent(start: Int, end: Int): String {
        val lines = beforeLines.value
        if (start >= end || start >= lines.size) return ""
        return lines.subList(start.coerceAtLeast(0), end.coerceAtMost(lines.size)).joinToString("\n")
    }

    /** Opens the pull request's diff of this file at document line [line] (0-based), or at its start when the line is not in the pull request. */
    fun showDiff(line: Int?) {
        val prLine = line?.let { mapping.value?.toPullRequest(it) }
        openDiff(file, prLine?.plus(1))
    }

    /**
     * Why no comment can be started at document line [line] (0-based) now, or null when one can: review mode must be
     * on, the pull request open and its text read at its current source commit, and the line one the pull request has:
     * a line added or changed locally is not, so a comment there is refused.
     */
    fun refusal(line: Int): CommentRefusal? {
        if (!mode.value.isOn) return CommentRefusal.Off
        val texts = texts ?: return CommentRefusal.NotReady
        val details = review.details.value ?: return CommentRefusal.NotReady
        writing.blockedReason.value?.let { return CommentRefusal.Blocked(it) }
        if (details.state != PullRequestState.OPEN) return CommentRefusal.Closed
        if (!CommitHashes.sameCommit(texts.revision, details.source.commitHash)) return CommentRefusal.OldText
        if (file.newPath == null) return CommentRefusal.NotReady
        val mapping = mapping.value ?: return CommentRefusal.NotReady
        val prLine = mapping.toPullRequest(line) ?: return CommentRefusal.LocalChange
        if (prLine >= texts.afterLines) return CommentRefusal.NotInPullRequest
        return null
    }

    /**
     * Why no comment can be started on document lines [start]..[end] (0-based, inclusive), or null when one can: each
     * line must take one, and the lines must follow each other in the pull request too, so a range over lines deleted
     * locally (which the user cannot see) is refused.
     */
    fun refusal(start: Int, end: Int): CommentRefusal? {
        if (start > end) return CommentRefusal.NotInPullRequest
        for (line in start..end) refusal(line)?.let { return it }
        val mapping = mapping.value ?: return CommentRefusal.NotReady
        val first = mapping.toPullRequest(start) ?: return CommentRefusal.LocalChange
        val last = mapping.toPullRequest(end) ?: return CommentRefusal.LocalChange
        return if (last - first == end - start) null else CommentRefusal.LocalChange
    }

    fun canComment(line: Int): Boolean = refusal(line) == null

    /** Whether a comment can be started on document lines [start]..[end] (0-based, inclusive); see [refusal]. */
    fun canComment(start: Int, end: Int): Boolean = refusal(start, end) == null

    /**
     * Opens the editor of a new comment on document lines [start]..[end] (0-based, inclusive), anchored at their lines in
     * the pull request's text and the commits that text was read at; nothing when [canComment] says no. Returns the
     * editor, newly opened or already open.
     */
    fun requestComment(start: Int, end: Int): CommentEditorViewModel? {
        if (!canComment(start, end)) return null
        val mapping = mapping.value ?: return null
        val texts = texts ?: return null
        val path = file.newPath ?: return null
        val first = mapping.toPullRequest(start) ?: return null
        val last = mapping.toPullRequest(end) ?: return null
        val anchor = CommentAnchor(path, DiffSide.NEW, LineRange(first + 1, last + 1))
        val opened = writing.editor(EditorKey.NewInline(anchor)) == null
        // A suggestion starts from the commented lines of the pull request's text, which the editor shows unchanged there.
        val editor = writing.newInline(anchor, texts.revision, review.details.value?.destination?.commitHash, commentedLines = {
            Suggestions.linesOf(texts.after, anchor.lines.start, anchor.lines.end)
        })
        if (opened) editor.requestFocus(this)
        return editor
    }

    /** Closes the new comment editors at document line [line], text and all, as the gutter's close button does. */
    fun cancelComment(line: Int) {
        newComments.value.filter { it.line == line }.forEach { it.editor.close() }
    }

    /** True when an editor of a new comment on this file holds text the user would lose. */
    fun holdsUnsentText(): Boolean = holdsUnsentText(writing, file)

    /** Hides the threads at document line [line] when any of them is shown, else shows them again. */
    fun toggleThreads(line: Int) {
        val ids = threads.value.placed.filter { it.line == line }.map { it.thread.id }.toSet()
        if (ids.isEmpty()) return
        hidden.value = if (ids.any { it !in hidden.value }) hidden.value + ids else hidden.value - ids
    }

    /** Shows the thread [id] again when it was folded away. */
    fun reveal(id: EntityId) {
        hidden.value -= id
    }

    companion object {
        /** The pause before reading again after failure [attempt] (0 for the first): 2 s, doubling up to a minute. */
        val DEFAULT_RETRY_DELAY: (Int) -> Long = { attempt -> minOf(60_000L, 2_000L shl minOf(attempt, 5)) }

        /** [ranges] sorted, with ranges that overlap or touch joined into one, as the gutter needs them. */
        fun mergeOverlapping(ranges: List<MarkerRange>): List<MarkerRange> {
            val sorted = ranges.sortedWith(compareBy<MarkerRange> { it.line1 }.thenBy { it.line2 })
            val merged = ArrayList<MarkerRange>()
            for (range in sorted) {
                val last = merged.lastOrNull()
                if (last != null && range.line1 <= last.line2) {
                    merged[merged.lastIndex] = MarkerRange(
                        last.line1,
                        maxOf(last.line2, range.line2),
                        minOf(last.vcsLine1, range.vcsLine1),
                        maxOf(last.vcsLine2, range.vcsLine2),
                    )
                } else {
                    merged += range
                }
            }
            return merged
        }

        /** True when an editor of a new comment on [file]'s new side in [writing] holds text the user would lose. */
        fun holdsUnsentText(writing: CommentWriting, file: ChangedFile): Boolean = writing.editors.value.any { (key, editor) ->
            key is EditorKey.NewInline && key.anchor.path == file.newPath && editor.wouldLoseText
        }
    }
}
