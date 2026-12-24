package org.willcodes.bitbrains.core.sync

import kotlinx.serialization.Serializable
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.InstantSerializer
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.settings.NotificationEvent
import java.time.Instant

/**
 * What the last poll that looked at a pull request found, so the next one tells only what came after: the pull request
 * as listed then, the newest comment and task considered, the others' verdicts, and the finished builds of its source
 * commit. Holds no text, only ids, times, counts and states.
 */
@Serializable
internal data class PollMark(
    @Serializable(with = InstantSerializer::class) val updatedOn: Instant,
    val commentCount: Int,
    val taskCount: Int,
    val sourceCommit: String? = null,
    /** True when the user was asked to review it then: a reviewer of an open pull request that is not a draft. */
    val reviewer: Boolean = false,
    val lastCommentId: Long = 0,
    val lastTaskId: Long = 0,
    /** The verdicts of the other participants, by user uuid; only approvals and change requests are kept. */
    val verdicts: Map<String, ReviewVerdict> = emptyMap(),
    /** The finished builds of [sourceCommit], by build key. */
    val builds: Map<String, BuildState> = emptyMap(),
    /** True when a build of [sourceCommit] was still running. */
    val buildsRunning: Boolean = false,
    /** How many reads in a row of the builds of [sourceCommit] found none at all. */
    val emptyBuildReads: Int = 0,
) {
    /** True when [pr] as listed now differs from the listing this mark was made from. */
    fun differsFrom(pr: PullRequest): Boolean =
        pr.updatedOn != updatedOn || pr.commentCount != commentCount || pr.taskCount != taskCount ||
            !sameCommit(pr.source.commitHash, sourceCommit)
}

/**
 * What a poll read about one pull request beyond its listing; null for what was not read this time, which then
 * counts as unchanged. [reviewRequester] is who last changed the pull request when the user's review request is
 * found, null when unknown.
 */
internal data class PullRequestReads(
    val comments: List<Comment>? = null,
    val tasks: List<PrTask>? = null,
    val statuses: List<BuildStatus>? = null,
    val reviewRequester: User? = null,
)

/** What [ChangeDetector.detect] found: the events to tell, in a stable order, and the mark to keep. */
internal data class Detection(val events: List<ReviewEvent>, val mark: PollMark)

/**
 * Works out what is new on a pull request between polls. Pure: no I/O, no clock.
 *
 * An item counts as new when it came after the previous poll's mark (by id for comments and tasks, by state for
 * verdicts and builds, and by being newly asked to review) and, as the user's own seen marks say, after the user last
 * had the pull request open ([seenSince]). Without a previous mark, the seen marks alone decide, by time; an item
 * without a time is then not told. The user's own items and actions are never events.
 */
/** After this many reads in a row find no build of a head commit, its builds are read only with the periodic re-check. */
internal const val EMPTY_BUILD_READS_LIMIT: Int = 3

/** Every this many polls, the builds of the user's own pull requests are read whatever their marks say. */
internal const val BUILD_RECHECK_EVERY: Int = 4

internal object ChangeDetector {
    /** Build states that mean a build has finished. */
    private val FINISHED = setOf(BuildState.SUCCESSFUL, BuildState.FAILED, BuildState.STOPPED)

    /**
     * The events of [pr] for [me], of the [enabled] kinds, and the mark to keep. [previous] is the mark of the last poll
     * that looked at it, if any; [seenSince] the time up to which the user has seen it, and [seenCommentCount] how many
     * comments it had then (null when not known): while it has no more comments than that, no comment counts as new.
     */
    fun detect(
        key: ReviewKey,
        me: User,
        pr: PullRequest,
        previous: PollMark?,
        seenSince: Instant,
        reads: PullRequestReads,
        enabled: Set<NotificationEvent>,
        seenCommentCount: Int? = null,
    ): Detection {
        val mine = pr.author.uuid == me.uuid
        val events = mutableListOf<ReviewEvent>()
        fun add(kind: NotificationEvent, event: () -> ReviewEvent) {
            if (kind in enabled) events += event()
        }

        val asked = isAskedToReview(pr, me)
        val requestedNow = asked && previous?.reviewer != true
        val requestedUnseen = if (previous == null) pr.updatedOn.isAfter(seenSince) else true
        val requester = reads.reviewRequester
        // Someone else asked: the latest change was not the user's own (adding themselves), and it is not their pull request.
        if (requestedNow && requestedUnseen && requester?.uuid != me.uuid && pr.author.uuid != me.uuid) {
            add(NotificationEvent.REVIEW_REQUESTED) { ReviewEvent(NotificationEvent.REVIEW_REQUESTED, key, pr.title, pr.entityId, actor = requester ?: pr.author, at = pr.updatedOn) }
        }

        // Where a task is a comment, the same item is in both lists: it is told once, as the task it is.
        val newTasks = reads.tasks.orEmpty().filter { task ->
            mine && isNew(task.id, task.createdOn, previous?.lastTaskId, seenSince) && !task.pending && task.creator.uuid != me.uuid
        }.sortedBy { it.id }
        val toldAsTasks = if (NotificationEvent.NEW_TASK in enabled) newTasks.mapTo(HashSet()) { it.id } else emptySet()

        val comments = reads.comments
        val commentsSeen = seenCommentCount != null && pr.commentCount <= seenCommentCount
        if (comments != null && !commentsSeen) {
            val byId = comments.associateBy { it.id }
            comments.sortedBy { it.id }.forEach { comment ->
                if (!isNew(comment.id, comment.createdOn, previous?.lastCommentId, seenSince)) return@forEach
                if (comment.deleted || comment.pending || comment.author.uuid == me.uuid) return@forEach
                if (comment.task != null && comment.id in toldAsTasks) return@forEach
                val kind = when {
                    comment.isReply && tookPartInThread(comment, byId, me) && NotificationEvent.THREAD_REPLY in enabled -> NotificationEvent.THREAD_REPLY
                    mine && NotificationEvent.NEW_COMMENT in enabled -> NotificationEvent.NEW_COMMENT
                    else -> return@forEach
                }
                events += ReviewEvent(kind, key, pr.title, comment.entityId, actor = comment.author, at = comment.createdOn)
            }
        }

        val taskComments = comments.orEmpty().filter { it.task != null }.associateBy { it.id }
        newTasks.forEach { task ->
            // A task that is a comment opens as that comment, in its thread.
            val item = taskComments[task.id]?.entityId ?: task.entityId
            add(NotificationEvent.NEW_TASK) { ReviewEvent(NotificationEvent.NEW_TASK, key, pr.title, item, actor = task.creator, at = task.createdOn) }
        }

        val verdicts = pr.participants
            .filter { it.user.uuid != me.uuid && it.verdict != ReviewVerdict.NONE }
            .associate { it.user.uuid to it.verdict }
        if (mine) {
            pr.participants.filter { it.user.uuid != me.uuid && it.verdict != ReviewVerdict.NONE }.forEach { participant ->
                val changed = if (previous == null) {
                    participant.participatedOn?.isAfter(seenSince) == true
                } else {
                    previous.verdicts[participant.user.uuid] != participant.verdict && participant.participatedOn?.isAfter(seenSince) != false
                }
                if (!changed) return@forEach
                val kind = if (participant.verdict == ReviewVerdict.APPROVED) NotificationEvent.APPROVAL else NotificationEvent.CHANGES_REQUESTED
                add(kind) { ReviewEvent(kind, key, pr.title, pr.entityId, actor = participant.user, at = participant.participatedOn) }
            }
        }

        val head = pr.source.commitHash
        val sameHead = previous != null && sameCommit(head, previous.sourceCommit)
        val statuses = reads.statuses
        val builds = when {
            statuses != null -> statuses
                .filter { it.state in FINISHED && (head == null || sameCommit(it.commitHash, head)) }
                .associate { it.key to it.state }
            sameHead -> previous.builds
            else -> emptyMap()
        }
        val running = when {
            statuses != null -> statuses.any { it.state !in FINISHED && (head == null || sameCommit(it.commitHash, head)) }
            sameHead -> previous.buildsRunning
            else -> false
        }
        val emptyReads = when {
            statuses != null -> if (statuses.any { head == null || sameCommit(it.commitHash, head) }) 0 else (if (sameHead) previous.emptyBuildReads else 0) + 1
            sameHead -> previous.emptyBuildReads
            else -> 0
        }
        if (mine && statuses != null) {
            statuses.filter { it.state in FINISHED && (head == null || sameCommit(it.commitHash, head)) }.sortedBy { it.key }.forEach { status ->
                val finishedNow = if (sameHead) {
                    previous.builds[status.key] != status.state && status.updatedOn?.isAfter(seenSince) != false
                } else {
                    status.updatedOn?.isAfter(seenSince) == true
                }
                if (!finishedNow) return@forEach
                add(NotificationEvent.BUILD_RESULT) {
                    ReviewEvent(NotificationEvent.BUILD_RESULT, key, pr.title, pr.entityId, at = status.updatedOn, build = BuildResult(status.name ?: status.key, status.state))
                }
            }
        }

        val mark = PollMark(
            updatedOn = pr.updatedOn,
            commentCount = pr.commentCount,
            taskCount = pr.taskCount,
            sourceCommit = head,
            reviewer = asked,
            lastCommentId = maxOf(previous?.lastCommentId ?: 0, comments?.maxOfOrNull { it.id } ?: 0),
            lastTaskId = maxOf(previous?.lastTaskId ?: 0, reads.tasks?.maxOfOrNull { it.id } ?: 0),
            verdicts = verdicts,
            builds = builds,
            buildsRunning = running,
            emptyBuildReads = emptyReads,
        )
        return Detection(events, mark)
    }

    /**
     * True when the builds of [pr] may have changed since [previous]: never looked at, a new head commit, a build still
     * running, or none finished yet, unless [EMPTY_BUILD_READS_LIMIT] reads in a row found no build of the head at all.
     */
    fun buildsMayHaveChanged(pr: PullRequest, previous: PollMark?): Boolean =
        previous == null || !sameCommit(pr.source.commitHash, previous.sourceCommit) || previous.buildsRunning ||
            (previous.builds.isEmpty() && previous.emptyBuildReads < EMPTY_BUILD_READS_LIMIT)

    /** True when [me] is asked to review [pr]: a reviewer of someone else's open pull request that is not a draft. */
    fun isAskedToReview(pr: PullRequest, me: User): Boolean =
        pr.state == PullRequestState.OPEN && !pr.draft && pr.author.uuid != me.uuid && pr.reviewers.any { it.uuid == me.uuid }

    /** True when [pr] waits for [me]: asked to review it, with no verdict given yet. */
    fun waitsFor(pr: PullRequest, me: User): Boolean = isAskedToReview(pr, me) && pr.verdictOf(me) == ReviewVerdict.NONE

    /** True when [pr] involves [me]: as its author, a reviewer, or a participant. */
    fun involves(pr: PullRequest, me: User): Boolean =
        pr.author.uuid == me.uuid || pr.reviewers.any { it.uuid == me.uuid } || pr.participants.any { it.user.uuid == me.uuid }

    /** New after the previous mark ([lastId], when there is one) and after the user last saw the pull request. */
    private fun isNew(id: Long, created: Instant, lastId: Long?, seenSince: Instant): Boolean =
        (lastId == null || id > lastId) && created.isAfter(seenSince)

    /** True when [me] wrote any comment of the thread [reply] is in, before it. */
    private fun tookPartInThread(reply: Comment, byId: Map<Long, Comment>, me: User): Boolean {
        val root = rootOf(reply, byId)
        return byId.values.any { other ->
            other.id != reply.id && other.author.uuid == me.uuid && !other.deleted && rootOf(other, byId).id == root.id && other.id < reply.id
        }
    }

    private fun rootOf(comment: Comment, byId: Map<Long, Comment>): Comment {
        var current = comment
        val seen = HashSet<Long>()
        while (seen.add(current.id)) current = current.parentId?.let(byId::get) ?: break
        return current
    }
}

private fun sameCommit(a: String?, b: String?): Boolean = if (a == null || b == null) a == b else CommitHashes.sameCommit(a, b)
