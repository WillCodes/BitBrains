package org.willcodes.bitbrains.ui.comment

import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.User
import java.time.Instant

/** A marker shown beside a comment's author, in the slot the comment view reserves for them. */
internal sealed interface CommentMarker {
    /** A local draft, visible only in this IDE until published. */
    data object LocalDraft : CommentMarker

    /** A pending comment on Bitbucket, visible only to its author. */
    data object BitbucketDraft : CommentMarker

    /** Written by an AI agent; [clientName] is the agent's self-reported name, untrusted and shown as plain text. */
    data class Agent(val clientName: String? = null) : CommentMarker

    /** A comment that is itself a task, where tasks are comments. Whether it is resolved is shown with its controls. */
    data object Task : CommentMarker

    /** Text the user sent that Bitbucket has not answered yet. */
    data object Sending : CommentMarker
}

/**
 * One comment as the comment views show it. The data is a snapshot: when the comment changes, the owner supplies a
 * new view model and rebuilds the view.
 */
internal interface CommentViewModel {
    val id: EntityId

    /** Who wrote it; null when unknown. */
    val author: User?
    val createdAt: Instant

    /** When it was last edited, or null when it was not edited after it was written. */
    val editedAt: Instant?
    val isDeleted: Boolean

    /** The markdown body as written; empty for a deleted comment. Rendered by [CommentMarkdown]. */
    val body: String

    /** Names for the mentions in [body]. */
    val mentions: MentionDirectory
    val markers: List<CommentMarker>

    /** For a local draft, the draft as shown here, which is what publishing it from here is about; null otherwise. */
    val draft: Draft? get() = null
}

/** Who resolved a thread and when; [resolvedBy] is null when Bitbucket did not say. */
internal data class ThreadResolution(val resolvedBy: User?, val resolvedAt: Instant)

/**
 * What a thread view shows of its replies: [leading] replies, then a "show more" control for [hiddenCount] hidden
 * ones, then [trailing] replies. Nothing is hidden while the thread is expanded or short.
 */
internal data class ThreadLayout(val leading: List<CommentViewModel>, val hiddenCount: Int, val trailing: List<CommentViewModel>)

/**
 * A thread: a root comment and its replies in time order. A long thread starts collapsed, showing only its latest
 * replies, until [expand] is called.
 */
internal interface CommentThreadViewModel {
    /** The root comment's id, which identifies the thread. */
    val id: EntityId
    val root: CommentViewModel
    val replies: List<CommentViewModel>

    /** Where an inline thread sits; null for a general thread. */
    val anchor: CommentAnchor?

    /** Set when the thread is resolved. */
    val resolution: ThreadResolution?

    /** True for an inline thread whose lines changed after it was written. */
    val isOutdated: Boolean

    /** The commits the thread was written on, or null when Bitbucket did not say (and for a draft). */
    val writtenOn: WrittenOn?
    val layout: StateFlow<ThreadLayout>

    /** Shows every reply. */
    fun expand()
}

/** The pull request's [source] and [destination] commits when a thread was written: the code it was written on. */
internal data class WrittenOn(val source: String, val destination: String)

/**
 * A thread reduced to what fits in a gutter tooltip or a list row: who started it, how many comments it holds and
 * who took part, its state, and the start of its first comment as plain text ([snippet]; empty when deleted).
 */
internal data class CommentThreadSummary(
    val id: EntityId,
    val author: User?,
    val commentCount: Int,
    val participants: List<User>,
    val isResolved: Boolean,
    val isOutdated: Boolean,
    val hasDraft: Boolean,
    val hasAgentComment: Boolean,
    val latestAt: Instant,
    val snippet: String,
) {
    companion object {
        /** Most participants listed. */
        const val MAX_PARTICIPANTS: Int = 3

        /** Longest snippet. */
        const val SNIPPET_LENGTH: Int = 120

        /** The summary of [thread]. */
        fun of(thread: CommentThreadViewModel): CommentThreadSummary {
            val comments = listOf(thread.root) + thread.replies
            return CommentThreadSummary(
                id = thread.id,
                author = thread.root.author,
                commentCount = comments.count { !it.isDeleted },
                participants = comments.mapNotNull { it.author }.distinctBy { it.uuid }.take(MAX_PARTICIPANTS),
                isResolved = thread.resolution != null,
                isOutdated = thread.isOutdated,
                hasDraft = comments.any { CommentMarker.LocalDraft in it.markers },
                hasAgentComment = comments.any { comment -> comment.markers.any { it is CommentMarker.Agent } },
                latestAt = comments.maxOf { it.editedAt ?: it.createdAt },
                snippet = if (thread.root.isDeleted) "" else CommentMarkdown.toPlainText(thread.root.body, SNIPPET_LENGTH, thread.root.mentions),
            )
        }
    }
}
