package org.willcodes.bitbrains.ui.actions

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.ui.review.Publishable

/**
 * The drafts of a pull request that are not published yet, the user's and agents', comments and tasks, as its open
 * session holds them. Every view that says how many there are reads them here, so all say the same.
 */
internal object UnsentDrafts {
    /** The unpublished drafts [session] holds now; none without a session. */
    fun of(session: PullRequestSession?): List<Draft> =
        if (session == null) emptyList() else unsent(session.comments.value.lastValue, session.tasks.value.lastValue)

    /** How many there are, and how many of those submitting the review posts. */
    data class Numbers(val all: Int, val toPost: Int)

    /**
     * The numbers of [session]'s drafts, following each one written, accepted, rejected, published or discarded, and the
     * comments they reply to. A draft open in an editor counts as posted here: the editor itself is not followed.
     */
    fun numbers(session: PullRequestSession): Flow<Numbers> =
        combine(session.comments, session.tasks) { comments, tasks ->
            val unsent = unsent(comments.lastValue, tasks.lastValue)
            Numbers(unsent.size, toPost(unsent, emptySet(), comments.lastValue, session.commentsCutShort).size)
        }.distinctUntilChanged()

    /** The drafts of [unsent] that submitting the review posts, by the rules the submit dialog follows; [heldBack] are open in an editor, [comments] the pull request's, all of them unless [cutShort]. */
    fun toPost(unsent: List<Draft>, heldBack: Set<DraftId>, comments: List<ReviewComment>?, cutShort: Boolean): List<Draft> =
        Publishable.included(unsent, heldBack, Publishable.onGoneComments(unsent, comments, cutShort))

    /** The number as a title: "1 Draft", "3 Drafts". */
    @Nls
    fun text(count: Int): String = UiActionsBundle.message("drafts.count", count)

    private fun unsent(comments: List<ReviewComment>?, tasks: List<ReviewTask>?): List<Draft> =
        (comments.orEmpty().mapNotNull { (it as? ReviewComment.Drafted)?.draft } + tasks.orEmpty().mapNotNull { (it as? ReviewTask.Drafted)?.draft })
            .filter { !it.isPublished }
}
