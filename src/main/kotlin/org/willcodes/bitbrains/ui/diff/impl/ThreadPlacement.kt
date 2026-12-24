package org.willcodes.bitbrains.ui.diff.impl

import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.diff.ThreadVisibility

/** A thread shown at [line] (1-based) of [side]. */
internal data class PlacedThread(val thread: CommentThreadViewModel, val side: DiffSide, val line: Int)

/**
 * The threads of one file's diff: [placed] at their lines, [fileLevel] about the whole file (shown at its top),
 * [elsewhere]: threads on this file that do not belong at a line of this diff (outdated ones, and those written on
 * code this diff does not show), shown at the top with a way to see them on their own code, and [pending]: threads
 * that will be at a line once the file's text is read or the comments are confirmed for it, shown nowhere until then.
 */
internal data class FileThreads(
    val placed: List<PlacedThread> = emptyList(),
    val fileLevel: List<CommentThreadViewModel> = emptyList(),
    val elsewhere: List<CommentThreadViewModel> = emptyList(),
    val pending: List<CommentThreadViewModel> = emptyList(),
    /** How many outdated threads [withoutListedOutdated] left out of [elsewhere]. */
    val hiddenOutdated: Int = 0,
) {
    /** Only the threads [visibility] shows. */
    fun visible(visibility: ThreadVisibility): FileThreads = when (visibility) {
        ThreadVisibility.ALL -> this
        ThreadVisibility.HIDDEN -> EMPTY
        ThreadVisibility.UNRESOLVED -> FileThreads(
            placed.filter { it.thread.resolution == null },
            fileLevel.filter { it.resolution == null },
            elsewhere.filter { it.resolution == null },
            pending.filter { it.resolution == null },
        )
    }

    /** These threads without the outdated ones listed above the diff; placed and waiting threads stay as they are. */
    fun withoutListedOutdated(): FileThreads {
        val (outdated, kept) = elsewhere.partition { it.isOutdated }
        return copy(elsewhere = kept, hiddenOutdated = hiddenOutdated + outdated.size)
    }

    /** How many threads are listed above the diff: the file-level ones and those on other versions of the file. */
    val listedCount: Int get() = fileLevel.size + elsewhere.size

    val isEmpty: Boolean get() = placed.isEmpty() && fileLevel.isEmpty() && elsewhere.isEmpty() && pending.isEmpty()

    companion object {
        val EMPTY: FileThreads = FileThreads()
    }
}

/** Where a published thread came from: its file for a file-level thread, and the commits it was written on. */
internal data class ThreadOrigin(val filePath: String?, val sourceRevision: String?, val destinationRevision: String?) {
    companion object {
        /** The origins of the published comments in [items], by thread root id. */
        fun of(items: List<ReviewComment>): Map<EntityId, ThreadOrigin> =
            items.filterIsInstance<ReviewComment.Published>().associate { published ->
                val comment = published.comment
                comment.entityId to ThreadOrigin(comment.filePath, comment.sourceRevision, comment.destinationRevision)
            }
    }
}

/** Where a local draft thread was written: the source commit its lines belong to, and whether they still hold. */
internal data class DraftOrigin(val baseCommit: String?, val anchorStatus: AnchorStatus) {
    companion object {
        /** The origins of the draft thread roots in [items], by draft id. */
        fun of(items: List<ReviewComment>): Map<EntityId, DraftOrigin> =
            items.filterIsInstance<ReviewComment.Drafted>().filter { it.draft.parent == null }.associate { drafted ->
                drafted.draft.entityId to DraftOrigin(drafted.draft.baseCommit, drafted.draft.anchorStatus)
            }
    }
}

/**
 * What placement knows: the source head the comments are confirmed for ([commentsHead], null until a confirmation
 * succeeded), the published threads whose current values are the ones recorded by that confirmation
 * ([confirmedThreads]), the file's loaded content (null while it is read), every published thread that
 * confirmation recorded, changed since or not ([recordedThreads]), and the head of the destination branch the pull
 * request shows now ([destination], null while unknown): the destination commit, not the merge base its diff starts
 * from.
 */
internal data class PlacementContext(
    val commentsHead: String? = null,
    val content: FileDiffContent? = null,
    val confirmedThreads: Set<EntityId> = emptySet(),
    val recordedThreads: Set<EntityId> = confirmedThreads,
    val destination: String? = null,
)

/**
 * Decides where each thread of a pull request appears in the diff of one file.
 *
 * A thread is shown at a line only when the text shown and the thread are known to belong to the same commits; every
 * other thread on the file is listed for the file ([FileThreads.elsewhere]), never placed where it may not belong.
 * Bitbucket gives a thread's lines on the new side at the source head the comments were read at, and on the old side
 * at the merge base of the source with the destination commit the thread was written against (the head of the
 * destination branch then; a thread records that head, not the merge base), unless the thread is outdated. So a
 * thread sits at its line when:
 * - the file's text has been read at the source head the comments are confirmed for ([PlacementContext.commentsHead]
 *   equals the text's revision), and the thread is one the confirmation recorded, with the same anchor, outdated flag
 *   and commits now ([PlacementContext.confirmedThreads]); a new or changed thread waits for the next confirmation,
 *   local drafts follow their own rule, below;
 * - it is not outdated, and its line exists on that side of the shown text;
 * - in the pull request's own diff: on the new side; on the old side only when it was written against the destination
 *   head the text was read with (the text's old side being the merge base with that head);
 * - in a commit or range ending at that head: on the new side only;
 * - in the diff a thread was written on ([DiffBasis.AsOf]): when it was written on those same commits, outdated or
 *   not (no other thread is shown there).
 * A thread is on the file when its path is either of the file's paths, and can be at a line of it only when
 * [ChangedFile.holds] its anchor: a new-side thread on the new path, an old-side one on the old path.
 * The line of a range is its last line.
 *
 * A thread that is not at its line only because what decides it is not known yet is [FileThreads.pending], not
 * listed: one that would be at a line of this diff once the file's text is read, or, in the pull request's own diff
 * or a commit or range, once a confirmation covers it (none succeeded yet, the text is at another head than the one
 * confirmed, or the published thread is new since). A thread whose recorded values changed since the confirmation, an
 * outdated one, one on the other side or on code this diff does not show, one whose line is not in the text, and one
 * that exists only as a draft and is not in [drafts], is listed. Local draft threads given in [drafts] follow their own
 * rule (see [draftPlace]).
 */
internal object ThreadPlacement {
    fun place(
        threads: List<CommentThreadViewModel>,
        origins: Map<EntityId, ThreadOrigin>,
        file: ChangedFile,
        basis: DiffBasis,
        context: PlacementContext,
        drafts: Map<EntityId, DraftOrigin> = emptyMap(),
    ): FileThreads {
        val placed = ArrayList<PlacedThread>()
        val fileLevel = ArrayList<CommentThreadViewModel>()
        val elsewhere = ArrayList<CommentThreadViewModel>()
        val pending = ArrayList<CommentThreadViewModel>()
        val texts = context.content as? FileDiffContent.Texts
        val textHead = texts?.revision
        for (thread in threads) {
            val origin = origins[thread.id]
            val anchor = thread.anchor
            if (anchor == null) {
                if (file.names(origin?.filePath) && basis !is DiffBasis.AsOf) fileLevel += thread
                continue
            }
            if (!file.names(anchor.path)) continue
            val onSide = file.holds(anchor)
            val line = anchor.lines.end
            val fits = texts != null && line <= (if (anchor.side == DiffSide.NEW) texts.afterLines else texts.beforeLines)
            val draft = drafts[thread.id]
            if (draft != null) {
                when (draftPlace(draft, onSide, fits, basis, context, textHead, anchor.side)) {
                    Place.AT_LINE -> placed += PlacedThread(thread, anchor.side, line)
                    Place.PENDING -> pending += thread
                    Place.LISTED -> elsewhere += thread
                    Place.NONE -> Unit
                }
                continue
            }
            val confirmed = thread.id in context.confirmedThreads && sameHead(textHead, context.commentsHead)
            val atLine = onSide && fits && when (basis) {
                is DiffBasis.AsOf -> origin != null && CommitHashes.sameCommit(origin.sourceRevision, basis.source) &&
                    CommitHashes.sameCommit(origin.destinationRevision, basis.destination)
                is DiffBasis.WholePullRequest -> !thread.isOutdated && confirmed &&
                    (anchor.side == DiffSide.NEW || sameHead(origin?.destinationRevision, texts?.destination))
                is DiffBasis.SingleCommit, is DiffBasis.Between -> !thread.isOutdated && anchor.side == DiffSide.NEW &&
                    confirmed && sameHead(basis.newRevision, context.commentsHead)
            }
            when {
                atLine -> placed += PlacedThread(thread, anchor.side, line)
                onSide && waiting(thread, origin, basis, context, texts, fits) -> pending += thread
                basis !is DiffBasis.AsOf -> elsewhere += thread
            }
        }
        placed.sortWith(compareBy<PlacedThread> { it.line }.thenBy { it.side })
        return FileThreads(placed, fileLevel, elsewhere, pending)
    }

    /**
     * Whether a thread on its side of the file, not at its line, waits for the file's text or for a confirmation to
     * cover it (see [ThreadPlacement]); [fits] tells whether its line is in the text read.
     */
    private fun waiting(
        thread: CommentThreadViewModel,
        origin: ThreadOrigin?,
        basis: DiffBasis,
        context: PlacementContext,
        texts: FileDiffContent.Texts?,
        fits: Boolean,
    ): Boolean {
        val anchor = thread.anchor ?: return false
        // A thread that exists only as a draft is never confirmed, and an old-side thread written against another
        // destination than the pull request shows now never sits on its text: both are listed at once.
        if (origin == null) return false
        val couldBePlaced = when (basis) {
            is DiffBasis.AsOf -> CommitHashes.sameCommit(origin.sourceRevision, basis.source) &&
                CommitHashes.sameCommit(origin.destinationRevision, basis.destination)
            is DiffBasis.WholePullRequest -> !thread.isOutdated &&
                (anchor.side == DiffSide.NEW || context.destination == null || sameHead(origin.destinationRevision, context.destination))
            is DiffBasis.SingleCommit, is DiffBasis.Between -> !thread.isOutdated && anchor.side == DiffSide.NEW
        }
        if (!couldBePlaced) return false
        // A commit or range ending elsewhere than the head the comments are confirmed for shows none at a line.
        val confirmedElsewhere = (basis is DiffBasis.SingleCommit || basis is DiffBasis.Between) && context.commentsHead != null &&
            thread.id in context.recordedThreads && !sameHead(basis.newRevision, context.commentsHead)
        if (confirmedElsewhere) return false
        if (context.content == null) return true
        if (texts == null || !fits || basis is DiffBasis.AsOf) return false
        val head = context.commentsHead ?: return true
        if (thread.id !in context.recordedThreads) return true
        return basis is DiffBasis.WholePullRequest && texts.revision != null && !sameHead(texts.revision, head)
    }

    private enum class Place { AT_LINE, PENDING, LISTED, NONE }

    /**
     * Where a local draft thread goes. A draft's lines belong to the source commit it was written on (or moved to as
     * the pull request changed): it sits at its line only when the text shown was read at that commit, its lines still
     * hold and its line is in the text; it waits while the text is read; otherwise it is listed for the file, so a draft
     * is never lost from view. A draft on the old side is always listed: the old text depends on the destination commit
     * too, which a draft does not record. The diff a thread was written on shows no drafts.
     */
    private fun draftPlace(
        draft: DraftOrigin,
        onSide: Boolean,
        fits: Boolean,
        basis: DiffBasis,
        context: PlacementContext,
        textHead: String?,
        side: DiffSide,
    ): Place {
        if (basis is DiffBasis.AsOf) return Place.NONE
        val placeable = onSide && side == DiffSide.NEW && draft.anchorStatus != AnchorStatus.NEEDS_ATTENTION && draft.baseCommit != null &&
            when (basis) {
                is DiffBasis.WholePullRequest -> true
                is DiffBasis.SingleCommit, is DiffBasis.Between -> sameHead(basis.newRevision, draft.baseCommit)
                is DiffBasis.AsOf -> false
            }
        return when {
            placeable && context.content == null -> Place.PENDING
            placeable && fits && sameHead(textHead, draft.baseCommit) -> Place.AT_LINE
            else -> Place.LISTED
        }
    }

    private fun sameHead(a: String?, b: String?): Boolean = a != null && b != null && CommitHashes.sameCommit(a, b)
}
/**
 * A thread to move to: the file's index in the diff's file list and the thread's line. A [waiting] target is a file
 * whose threads wait for its text to be read: moving there shows the file, and its first thread (its last when
 * [fromBelow]) once they are placed. [rank] is where the line stands in the diff, as [DiffRows.rank] gives it.
 */
internal data class ThreadTarget(
    val fileIndex: Int,
    val threadId: EntityId,
    val side: DiffSide,
    val line: Int,
    val waiting: Boolean = false,
    val fromBelow: Boolean = false,
    val rank: Int = DiffRows.plain(side, line),
)

/** Whether there is a thread to move to before and after the place moved to in file [fileIndex] of the chain. */
internal data class ThreadNavigationState(val fileIndex: Int, val hasPrevious: Boolean, val hasNext: Boolean)

/**
 * Where the user is in the diff: a file and a line of one of its sides (0 before the first line), and [rank], where
 * that line stands in the diff, as [DiffRows.rank] gives it.
 */
internal data class DiffPosition(val fileIndex: Int, val line: Int, val side: DiffSide = DiffSide.OLD, val rank: Int = DiffRows.plain(side, line))

/**
 * The order of "next thread" and "previous thread": the files in the diff's order, and in each file the threads of
 * both sides as the diff shows them, top to bottom (old side first on the same row), by the file's [DiffRows]. Threads
 * listed at a file's top are not stops. A file with no thread at a line yet, whose threads wait for its text, is one
 * stop at its top.
 */
internal object ThreadNavigation {
    fun order(
        perFile: List<List<PlacedThread>>,
        waiting: List<EntityId?> = emptyList(),
        rows: List<DiffRows> = emptyList(),
    ): List<ThreadTarget> = perFile.flatMapIndexed { index, placed ->
        val first = waiting.getOrNull(index)
        if (placed.isEmpty() && first != null) return@flatMapIndexed listOf(ThreadTarget(index, first, DiffSide.OLD, 0, waiting = true))
        val fileRows = rows.getOrNull(index) ?: DiffRows.NONE
        placed.map { ThreadTarget(index, it.thread.id, it.side, it.line, rank = fileRows.rank(it.side, it.line)) }
            .sortedWith(compareBy<ThreadTarget> { it.rank }.thenBy { it.side }.thenBy { it.line })
    }

    /** The first stop after [position], or null at the end. */
    fun next(order: List<ThreadTarget>, position: DiffPosition): ThreadTarget? = order.firstOrNull { compare(it, position) > 0 }

    /** The last stop before [position], or null at the start. */
    fun previous(order: List<ThreadTarget>, position: DiffPosition): ThreadTarget? =
        order.lastOrNull { compare(it, position) < 0 }?.let { if (it.waiting) it.copy(fromBelow = true) else it }

    private fun compare(target: ThreadTarget, position: DiffPosition): Int = when {
        target.fileIndex != position.fileIndex -> target.fileIndex.compareTo(position.fileIndex)
        target.rank != position.rank -> target.rank.compareTo(position.rank)
        target.side != position.side -> target.side.compareTo(position.side)
        else -> target.line.compareTo(position.line)
    }
}
