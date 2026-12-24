package org.willcodes.bitbrains.ui.diff

import org.willcodes.bitbrains.core.data.ConfirmedComments
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ThreadRecord
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.diff.impl.DiffBasis
import org.willcodes.bitbrains.ui.diff.impl.DraftOrigin
import org.willcodes.bitbrains.ui.diff.impl.PlacementContext
import org.willcodes.bitbrains.ui.diff.impl.ThreadOrigin
import org.willcodes.bitbrains.ui.diff.impl.ThreadPlacement

/** A thread at [line] (1-based, the last line of its range) of a file's new side. */
internal data class NewSideThread(val thread: CommentThreadViewModel, val line: Int)

/**
 * The threads of one file shown with only its new side, the pull request's text at its source commit: [placed] at
 * their lines, [listed] for the file as a whole (comments on the file itself, threads on the old side, outdated ones
 * and those written on code that text does not show), and [pending]: threads that will be at a line once the text is
 * read or the comments are confirmed for it.
 */
internal data class NewSideThreads(
    val placed: List<NewSideThread> = emptyList(),
    val listed: List<CommentThreadViewModel> = emptyList(),
    val pending: List<CommentThreadViewModel> = emptyList(),
) {
    companion object {
        val EMPTY: NewSideThreads = NewSideThreads()
    }
}

/**
 * The threads of a pull request with what placing them needs (where each came from, the drafts' commits and the
 * values of the published ones), built once per change of the comments and placed per file by the rules of the pull
 * request's own diff.
 */
internal class PlaceableThreads private constructor(
    val threads: List<CommentThreadViewModel>,
    private val origins: Map<EntityId, ThreadOrigin>,
    private val drafts: Map<EntityId, DraftOrigin>,
    private val records: Map<EntityId, ThreadRecord>,
) {
    /**
     * The threads on [file] as a view of its new side only shows them: as the pull request's diff places them with
     * [text] (null while it is read), the comments' last confirmation [confirmed] (null before one succeeded) and the
     * destination commit the pull request shows now ([destination]); threads the diff would place on the old side are
     * listed. Only the threads [visibility] shows.
     */
    fun onNewSide(
        file: ChangedFile,
        text: PullRequestFileText?,
        confirmed: ConfirmedComments?,
        destination: String?,
        visibility: ThreadVisibility = ThreadVisibility.ALL,
    ): NewSideThreads {
        val content = text?.let(PullRequestFileTexts::contentOf)
        val revision = (text as? PullRequestFileText.Read)?.revision
        val context = PlacementContext(confirmed?.head, content, matching(confirmed), confirmed?.records?.keys.orEmpty(), destination)
        val placement = ThreadPlacement.place(threads, origins, file, DiffBasis.WholePullRequest(revision), context, drafts).visible(visibility)
        val (newSide, oldSide) = placement.placed.partition { it.side == DiffSide.NEW }
        return NewSideThreads(
            newSide.map { NewSideThread(it.thread, it.line) },
            placement.fileLevel + oldSide.map { it.thread } + placement.elsewhere,
            placement.pending,
        )
    }

    /**
     * The threads of [file] a view of its new side at source commit [head] would place, without reading the text, with
     * their lines (1-based): published threads that are not outdated and are confirmed at [head] with the values they
     * have now, and drafts written at [head] whose lines still hold; top to bottom. A thread whose line the text turns
     * out not to have is placed nowhere once it is read.
     */
    fun stopsOnNewSide(file: ChangedFile, head: String, confirmed: ConfirmedComments?, visibility: ThreadVisibility = ThreadVisibility.ALL): List<NewSideThread> {
        if (visibility == ThreadVisibility.HIDDEN) return emptyList()
        val confirmation = confirmed?.takeIf { CommitHashes.sameCommit(it.head, head) }
        return threads.mapNotNull { thread ->
            val anchor = thread.anchor ?: return@mapNotNull null
            if (anchor.side != DiffSide.NEW || anchor.path != file.newPath) return@mapNotNull null
            if (visibility == ThreadVisibility.UNRESOLVED && thread.resolution != null) return@mapNotNull null
            val draft = drafts[thread.id]
            val shown = if (draft != null) {
                draft.anchorStatus != AnchorStatus.NEEDS_ATTENTION && draft.baseCommit != null && CommitHashes.sameCommit(draft.baseCommit, head)
            } else {
                !thread.isOutdated && confirmation != null && confirmation.records[thread.id]?.let { it == records[thread.id] } == true
            }
            if (shown) NewSideThread(thread, anchor.lines.end) else null
        }.sortedBy { it.line }
    }

    private fun matching(confirmed: ConfirmedComments?): Set<EntityId> =
        confirmed?.records?.filter { (id, record) -> records[id] == record }?.keys.orEmpty()

    companion object {
        val EMPTY: PlaceableThreads = PlaceableThreads(emptyList(), emptyMap(), emptyMap(), emptyMap())

        /** [threads], built from [items], ready to place. */
        fun of(items: List<ReviewComment>, threads: List<CommentThreadViewModel>): PlaceableThreads =
            PlaceableThreads(threads, ThreadOrigin.of(items), DraftOrigin.of(items), ThreadRecord.of(items))
    }
}
