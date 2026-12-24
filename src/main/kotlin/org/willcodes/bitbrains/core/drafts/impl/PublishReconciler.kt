package org.willcodes.bitbrains.core.drafts.impl

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.drafts.CoreDraftsBundle
import org.willcodes.bitbrains.core.drafts.DRAFT_FIELD
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrTask
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

/**
 * Settles publishes that were interrupted after being recorded (the IDE stopped, the call was cancelled, or the
 * answer never arrived), so a retry never posts a second copy.
 *
 * - Only one settling runs per pull request at a time, and it never touches a publish that is running: it drops
 *   or completes only the exact record it read, and only while no publish of that draft is in progress.
 * - It reads the pull request's comments and tasks afresh and looks for one the signed-in user created no
 *   earlier than a few minutes before the publish started, with exactly the text, position and parent that were
 *   sent (from the record, not from the draft as it may be now), and not already the result of another draft.
 *   When found, the draft is marked published as that item; when not, the record is dropped and the draft can be
 *   posted again, but only once the record is at least [minimumAge] old by [clock]. A younger record stays
 *   unsettled (the draft stays frozen) and is looked at again on a later pass ([lookAgainAt]): the publish may
 *   still be on its way from an IDE process that was shutting down when this one took the drafts over.
 * - A comment found for a draft marked to become a task is kept with the draft, which stays: making the comment a task is
 *   left for the next publish. A record of only that last step is dropped, as nothing was to be posted.
 * - Where a task is a comment with a flag, one item never settles both a comment and another draft's task.
 * - When the comments or tasks cannot be read, or the signed-in user is not known within [userWait], nothing is decided: the
 *   record stays, the draft stays frozen, and the reason is returned for the draft.
 */
internal class PublishReconciler(
    private val userWait: kotlin.time.Duration = 10.seconds,
    private val clock: () -> Instant = Instant::now,
    private val minimumAge: Duration = MINIMUM_AGE,
) {
    /** Settles the interrupted publishes of [session]'s pull request; returns the drafts still unsettled with why. */
    suspend fun reconcile(store: DraftStoreInternal, session: PullRequestSession): Map<DraftId, BitbucketError> {
        val key = session.key
        if (store.interruptedPublishes(key).isEmpty()) return emptyMap()
        return store.settling(key).withLock { settle(store, session) }
    }

    private suspend fun settle(store: DraftStoreInternal, session: PullRequestSession): Map<DraftId, BitbucketError> {
        val key = session.key
        val records = store.interruptedPublishes(key)
        if (records.isEmpty()) return emptyMap()
        session.refresh(setOf(SessionPart.COMMENTS, SessionPart.TASKS), bypassCache = true)
        val commentState = session.comments.settled()
        val taskState = session.tasks.settled()
        val comments = loaded(commentState)?.filterIsInstance<ReviewComment.Published>()?.map { it.comment }
        val tasks = loaded(taskState)?.filterIsInstance<ReviewTask.Published>()?.map { it.task }
        // The signed-in user is filled in shortly after a session opens.
        val user = withTimeoutOrNull(userWait) { session.currentUser.first { it != null } }?.uuid
        val sameItems = session.capabilities.tasksAreComments
        val claimed = Claimed(store.publishedItems(key).toMutableSet(), sameItems)
        val unsettled = HashMap<DraftId, BitbucketError>()
        for (record in records) {
            if (record.postedComment != null) {
                store.settleInterrupted(key, record)
                continue
            }
            val readable = if (record.kind == DraftKind.COMMENT) comments else tasks
            if (readable == null || user == null) {
                unsettled[record.draft] = if (user == null) unknownUser() else failure(if (record.kind == DraftKind.COMMENT) commentState else taskState)
                continue
            }
            val since = record.startedAt.minus(CLOCK_TOLERANCE)
            val match: EntityId? = when (record.kind) {
                DraftKind.COMMENT -> comments.orEmpty().firstOrNull { isCopy(it, record, since, user, claimed) }?.entityId
                DraftKind.TASK -> tasks.orEmpty().firstOrNull { isCopy(it, record, since, user, claimed) }?.entityId
            }
            when {
                match != null -> {
                    val settled = if (record.asTask && match is EntityId.Comment) store.settlePosted(key, record, match.commentId) else store.settlePublished(key, record, match)
                    if (settled != null) claimed += match
                }
                isRecent(record) -> unsettled[record.draft] = recent()
                else -> store.settleInterrupted(key, record)
            }
        }
        return unsettled
    }

    /** The items other drafts became; where a task is a comment ([sameItems]), an item is claimed as either. */
    private class Claimed(private val items: MutableSet<EntityId>, private val sameItems: Boolean) {
        operator fun plusAssign(item: EntityId) {
            items += item
        }

        operator fun contains(item: EntityId): Boolean = item in items || (
            sameItems && when (item) {
                is EntityId.Comment -> EntityId.Task(item.pr, item.commentId) in items
                is EntityId.Task -> EntityId.Comment(item.pr, item.taskId) in items
                else -> false
            }
            )
    }

    private fun isCopy(comment: Comment, record: PublishMarker, since: Instant, user: String, claimed: Claimed): Boolean {
        if (comment.deleted || comment.pending || comment.entityId in claimed) return false
        if (comment.author.uuid != user || comment.createdOn.isBefore(since)) return false
        if (comment.parentId != record.parentComment || normalised(comment.content.raw) != normalised(record.text)) return false
        val anchor = record.anchor ?: return record.parentComment != null || comment.anchor == null
        val placed = comment.anchor ?: return false
        return placed.path == anchor.path && placed.side == anchor.side && placed.lines.end == anchor.lines.end
    }

    private fun isCopy(task: PrTask, record: PublishMarker, since: Instant, user: String, claimed: Claimed): Boolean {
        if (task.pending || task.entityId in claimed || task.creator.uuid != user) return false
        return !task.createdOn.isBefore(since) && task.commentId == record.parentComment && normalised(task.content.raw) == normalised(record.text)
    }

    /**
     * When the earliest of [records] that is too recent to be given up on stops being so, or null when none is:
     * when a pass should look at them again.
     */
    fun lookAgainAt(records: List<PublishMarker>): Instant? = records.filter(::isRecent).minOfOrNull { it.startedAt.plus(minimumAge) }

    private fun isRecent(record: PublishMarker): Boolean = clock().isBefore(record.startedAt.plus(minimumAge))

    private fun recent(): BitbucketError =
        BitbucketError.Rejected(fieldErrors = mapOf(DRAFT_FIELD to CoreDraftsBundle.message("refusal.unsettled.recent")))

    private fun unknownUser(): BitbucketError =
        BitbucketError.Rejected(fieldErrors = mapOf(DRAFT_FIELD to CoreDraftsBundle.message("refusal.unsettled")))

    private fun <T> loaded(state: LoadingState<List<T>>): List<T>? = (state as? LoadingState.Loaded)?.value

    private fun failure(state: LoadingState<*>): BitbucketError = (state as? LoadingState.Failed)?.error ?: BitbucketError.Unexpected()

    /** Bitbucket may change line endings and trailing white space of what it stores. */
    private fun normalised(text: String): String = text.replace("\r\n", "\n").lines().joinToString("\n") { it.trimEnd() }.trim()

    private companion object {
        /** How far the server's clock and this computer's may disagree. */
        val CLOCK_TOLERANCE: Duration = Duration.ofMinutes(10)

        /**
         * How old a publish record must be before not finding what it created means nothing was created: long
         * enough for a request still on its way from an IDE that is shutting down to land.
         */
        val MINIMUM_AGE: Duration = Duration.ofMinutes(2)
    }
}
