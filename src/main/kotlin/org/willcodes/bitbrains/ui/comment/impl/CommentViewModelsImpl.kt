package org.willcodes.bitbrains.ui.comment.impl

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.CommentMarker
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentThreads
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.ThreadLayout
import org.willcodes.bitbrains.ui.comment.ThreadResolution
import org.willcodes.bitbrains.ui.comment.WrittenOn
import java.time.Duration
import java.time.Instant

/**
 * Differences smaller than this between Bitbucket's timestamps are not edits: Bitbucket sets the update time a little
 * after creation, and to the resolution time when a thread is resolved.
 */
private val EDIT_TOLERANCE: Duration = Duration.ofSeconds(2)

private fun isLater(time: Instant, than: Instant): Boolean = Duration.between(than, time) > EDIT_TOLERANCE

private fun isNear(time: Instant, other: Instant): Boolean = Duration.between(other, time).abs() <= EDIT_TOLERANCE

/**
 * A published comment. It counts as edited when it was updated more than a moment after it was written, unless the
 * update is its thread's resolution: resolving moves the root comment's update time to the resolution time.
 */
internal class PublishedCommentViewModel(
    val comment: Comment,
    override val mentions: MentionDirectory,
    byAgent: CommentMarker.Agent?,
) : CommentViewModel {
    override val id: EntityId get() = comment.entityId
    override val author: User get() = comment.author
    override val createdAt: Instant get() = comment.createdOn
    override val isDeleted: Boolean get() = comment.deleted
    override val body: String get() = if (comment.deleted) "" else comment.content.raw

    override val editedAt: Instant? = comment.updatedOn?.takeIf { updated ->
        !comment.deleted && isLater(updated, comment.createdOn) && comment.resolution?.let { isNear(updated, it.resolvedOn) } != true
    }

    override val markers: List<CommentMarker> = listOfNotNull(
        CommentMarker.BitbucketDraft.takeIf { comment.pending },
        CommentMarker.Task.takeIf { comment.task != null && !comment.deleted },
        byAgent,
    )
}

/** A local comment draft. */
internal class DraftCommentViewModel(
    override val draft: Draft,
    override val author: User?,
    override val mentions: MentionDirectory,
) : CommentViewModel {
    override val id: EntityId get() = draft.entityId
    override val createdAt: Instant get() = draft.createdAt
    override val editedAt: Instant? = draft.updatedAt.takeIf { isLater(it, draft.createdAt) }
    override val isDeleted: Boolean get() = false
    override val body: String get() = draft.text

    override val markers: List<CommentMarker> = listOfNotNull(
        CommentMarker.LocalDraft,
        (draft.author as? DraftAuthor.Agent)?.let { CommentMarker.Agent(it.clientName) },
    )
}

/** A thread whose long reply lists start collapsed. */
internal class CommentThreadViewModelImpl(
    override val root: CommentViewModel,
    override val replies: List<CommentViewModel>,
    override val anchor: CommentAnchor?,
    override val resolution: ThreadResolution?,
    override val isOutdated: Boolean,
    override val writtenOn: WrittenOn? = null,
) : CommentThreadViewModel {
    override val id: EntityId get() = root.id

    private val state = MutableStateFlow(layoutFor(expanded = false))
    override val layout: StateFlow<ThreadLayout> = state.asStateFlow()

    override fun expand() {
        state.value = layoutFor(expanded = true)
    }

    private fun layoutFor(expanded: Boolean): ThreadLayout =
        if (expanded || replies.size <= CommentThreads.FOLD_THRESHOLD) {
            ThreadLayout(replies, 0, emptyList())
        } else {
            val trailing = replies.takeLast(CommentThreads.COLLAPSED_TRAILING_REPLIES)
            ThreadLayout(emptyList(), replies.size - trailing.size, trailing)
        }
}
