package org.willcodes.bitbrains.ui.comment

import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.tooltipText

/** A short label with its tooltip. Both are plain text, never HTML. */
internal data class LabelText(val text: String, val tooltip: String? = null)

private const val MAX_AGENT_NAME = 40

/** How an agent is named where a person's name would be: by [clientName] when it gave one. Plain text. */
internal fun agentText(clientName: String?): String {
    val name = plainText(clientName, MAX_AGENT_NAME)
    return if (name.isEmpty()) UiCommentBundle.message("comment.marker.agent") else UiCommentBundle.message("comment.marker.agent.named", name)
}

/** The texts of a comment's header and body placeholder, all plain text. */
internal data class CommentHeaderText(
    val author: String,
    val time: LabelText,
    val edited: LabelText?,
    val markers: List<LabelText>,
    /** Shown instead of the body; set for a deleted comment. */
    val placeholder: String?,
    /** The [markers] shown as tags, so they stand out: a local draft, a Bitbucket pending comment and a task. */
    val tags: Set<LabelText> = emptySet(),
)

/** The texts of a thread's status line, all plain text; [isEmpty] when there is nothing to show. */
internal data class ThreadStatusText(val resolved: LabelText?, val outdated: LabelText?) {
    val isEmpty: Boolean get() = resolved == null && outdated == null
}

/** The texts of a thread summary, all plain text. */
internal data class ThreadSummaryText(val count: String, val states: List<String>, val tooltip: String?)

/**
 * The texts of a thread folded to one line: who started it, the first words of its first comment as written, on one
 * line without direction controls (empty when deleted), its states ("Resolved", "Outdated") and how many replies it
 * has, all for labels that never read HTML; [outdated] is the one of [states] that says so; [tooltip] is the start of the comment as a tooltip showing it literally.
 */
internal data class FoldedThreadText(val author: String, val firstWords: String, val states: List<String>, val replies: String, val tooltip: String?, val outdated: String? = null)

/** Turns view models into the texts the comment views show. Names and other text from Bitbucket are reduced to plain text. */
internal class CommentPresentation(private val time: CommentTimeFormatter) {
    fun header(comment: CommentViewModel): CommentHeaderText = CommentHeaderText(
        author = userName(comment.author),
        time = LabelText(time.relative(comment.createdAt), time.absolute(comment.createdAt)),
        edited = comment.editedAt?.let { LabelText(UiCommentBundle.message("comment.edited"), UiCommentBundle.message("comment.edited.tooltip", time.absolute(it))) },
        markers = comment.markers.map(::marker),
        tags = comment.markers.filter { it in TAGS }.map(::marker).toSet(),
        placeholder = if (comment.isDeleted) UiCommentBundle.message("comment.deleted") else null,
    )

    fun status(thread: CommentThreadViewModel): ThreadStatusText = ThreadStatusText(
        resolved = thread.resolution?.let { resolution ->
            val text = resolution.resolvedBy?.let { UiCommentBundle.message("thread.resolved.by", userName(it)) } ?: UiCommentBundle.message("thread.resolved")
            LabelText(text, time.absolute(resolution.resolvedAt))
        },
        outdated = if (thread.isOutdated) LabelText(UiCommentBundle.message("thread.outdated"), UiCommentBundle.message("thread.outdated.tooltip")) else null,
    )

    /** The "show more" text for [hiddenCount] hidden replies. */
    fun showMoreReplies(hiddenCount: Int): String = UiCommentBundle.message("thread.show.more", hiddenCount)

    fun summary(summary: CommentThreadSummary): ThreadSummaryText = ThreadSummaryText(
        count = UiCommentBundle.message("summary.comments", summary.commentCount),
        states = listOfNotNull(
            UiCommentBundle.message("summary.resolved").takeIf { summary.isResolved },
            UiCommentBundle.message("summary.outdated").takeIf { summary.isOutdated },
            UiCommentBundle.message("summary.draft").takeIf { summary.hasDraft },
            UiCommentBundle.message("comment.marker.agent").takeIf { summary.hasAgentComment },
        ),
        tooltip = plainText(summary.snippet, CommentThreadSummary.SNIPPET_LENGTH).ifEmpty { null }
            ?.let { snippet -> summary.author?.let { "${userName(it)}: $snippet" } ?: snippet },
    )

    /** The one line [thread] folds to. */
    fun folded(thread: CommentThreadViewModel): FoldedThreadText {
        val summary = CommentThreadSummary.of(thread)
        val line = OutsideText.line(summary.snippet).trim()
        val firstWords = if (line.length <= FOLDED_FIRST_WORDS) line else line.take(FOLDED_FIRST_WORDS).let {
            if (it.last().isHighSurrogate()) it.dropLast(1) else it
        }.trimEnd() + "\u2026"
        val replies = thread.replies.count { !it.isDeleted }
        return FoldedThreadText(
            author = userName(thread.root.author),
            firstWords = firstWords,
            states = listOfNotNull(
                UiCommentBundle.message("summary.resolved").takeIf { thread.resolution != null },
                UiCommentBundle.message("summary.outdated").takeIf { thread.isOutdated },
            ),
            replies = UiCommentBundle.message("thread.folded.replies", replies),
            outdated = UiCommentBundle.message("summary.outdated").takeIf { thread.isOutdated },
            tooltip = line.takeIf { it.isNotEmpty() }?.let { tooltipText(it) { parts -> parts.single() } },
        )
    }

    fun userName(user: User?): String = plainText(user?.displayName).ifEmpty { UiCommentBundle.message("comment.author.unknown") }

    private fun marker(marker: CommentMarker): LabelText = when (marker) {
        CommentMarker.LocalDraft -> LabelText(UiCommentBundle.message("comment.marker.draft"), UiCommentBundle.message("comment.marker.draft.tooltip"))
        CommentMarker.BitbucketDraft ->
            LabelText(UiCommentBundle.message("comment.marker.bitbucket.draft"), UiCommentBundle.message("comment.marker.bitbucket.draft.tooltip"))
        CommentMarker.Task -> LabelText(UiCommentBundle.message("comment.marker.task"), UiCommentBundle.message("comment.marker.task.tooltip"))
        CommentMarker.Sending -> LabelText(UiCommentBundle.message("comment.marker.sending"), UiCommentBundle.message("comment.marker.sending.tooltip"))
        is CommentMarker.Agent -> LabelText(agentText(marker.clientName), UiCommentBundle.message("comment.marker.agent.tooltip"))
    }

    private companion object {
        val TAGS: Set<CommentMarker> = setOf(CommentMarker.LocalDraft, CommentMarker.BitbucketDraft, CommentMarker.Task)

        /** Longest start of the first comment a folded thread shows. */
        const val FOLDED_FIRST_WORDS = 80
    }
}
