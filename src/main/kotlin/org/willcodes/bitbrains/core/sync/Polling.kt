package org.willcodes.bitbrains.core.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.settings.NotificationEvent
import java.time.Instant

/** A repository polled through one account. Projects showing the same repository through the same account share one. */
internal data class PollTarget(val account: AccountId, val repository: RepoRef) {
    override fun toString(): String = "$account:$repository"
}

/**
 * Something that happened on a pull request that the user takes part in, found by a poll and not yet told: never the
 * user's own action, never something the user has seen already, and only of a kind switched on in the settings.
 *
 * - [item] is what to open: the comment for a comment or reply, the task for a task (its comment, where a task is one),
 *   the pull request otherwise.
 * - [actor] is who did it; null for a build result.
 * - [title] is the pull request's title as Bitbucket reported it: outside text, to be shown escaped.
 * - [build] names the build and how it finished, for [NotificationEvent.BUILD_RESULT] only.
 */
internal data class ReviewEvent(
    val kind: NotificationEvent,
    val key: ReviewKey,
    val title: String,
    val item: EntityId,
    val actor: User? = null,
    val at: Instant? = null,
    val build: BuildResult? = null,
) {
    init {
        require(item.pr == key.pr) { "The item belongs to the event's pull request" }
        require((kind == NotificationEvent.BUILD_RESULT) == (build != null)) { "Only a build result names a build" }
    }

    val pr: PrId get() = key.pr
}

/** A finished build: its name as the build reported it (outside text) and how it ended. */
internal data class BuildResult(val name: String, val state: BuildState)

/** What one poll found for [target] to tell the user, in the order found; told together, as one notification. */
internal data class ReviewBatch(val target: PollTarget, val events: List<ReviewEvent>) {
    init {
        require(events.isNotEmpty()) { "A batch holds at least one event" }
    }
}

/**
 * At most this many requests are made per poll for reading single pull requests (comments, tasks, builds, activity),
 * on top of the list pages; the pull requests left over keep their marks and are read first by the next poll.
 */
internal const val POLL_REQUEST_BUDGET: Int = 40

/** How a poll ended. */
internal sealed interface PollResult {
    /** The poll ran; [events] is what it found to tell (possibly nothing), already shown as a batch when not empty. */
    data class Done(val events: List<ReviewEvent>) : PollResult

    /** The poll could not run to its end; nothing it found was told, and it is looked for again next time. */
    data class Failed(val error: BitbucketError) : PollResult

    /**
     * No poll ran to its end: no open project shows the repository through its account, or the poll was stopped
     * part-way because that changed or the account stopped being usable.
     */
    data object NotPolled : PollResult
}

/**
 * Background polling of the repositories of open projects, an application service.
 *
 * - Each repository shown by an open project is polled through the project's account at the interval set in the
 *   settings, once for all the projects showing it; never while polling is switched off or the account is signed
 *   out or must sign in again. The first poll comes shortly after a project starts showing the repository.
 * - A poll reads the repository's open pull requests the user wrote or reviews and, for those that changed, what
 *   changed, within a fixed number of requests per poll; what is left over is read by the next polls. While the IDE
 *   is active, the same reads keep the open views of those pull requests current.
 * - After a failure the next poll waits longer, doubling up to a limit, and never sooner than a rate limit asks.
 *   Without a network the poll is tried again after a short fixed wait, and when the IDE is next activated.
 * - What a poll finds is compared with what was told before (remembered across restarts) and with what the user has
 *   seen in the IDE, so nothing is told twice and nothing the user saw or did is told at all.
 */
internal interface PollingScheduler {
    /** What polls found to tell, one batch per poll that found something. Not replayed. */
    val batches: SharedFlow<ReviewBatch>

    /**
     * The open pull requests of each polled repository that wait for the user's review, as of its latest poll: the user
     * is a reviewer, not the author, has given no verdict yet, and the pull request is not a draft.
     */
    val waiting: StateFlow<Map<PollTarget, Set<PrId>>>

    /** Repositories whose open pull requests changed in a poll, so the lists showing them may be read again. Not replayed. */
    val listChanges: SharedFlow<PollTarget>

    /** Tells polling the IDE was activated: a repository whose last poll failed for want of a network is polled now. */
    fun ideActivated()


    /**
     * Polls the repository [target] names (null: the project names none) while [scope] lives, following each new value.
     * Returns at once.
     */
    fun follow(target: Flow<PollTarget?>, scope: CoroutineScope)

    /**
     * Polls [target] now, whatever the interval, the back-off or the polling switch say, and returns how it ended; a
     * poll already running ends first. [PollResult.NotPolled] when no project follows [target], and `Unauthorized`
     * while its account cannot be used.
     */
    suspend fun checkNow(target: PollTarget): PollResult
}
