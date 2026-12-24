package org.willcodes.bitbrains.core.api

import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.MergeCheck
import org.willcodes.bitbrains.core.model.MergeConflict
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.NewPullRequest
import org.willcodes.bitbrains.core.model.Participant
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.RepoRef

/**
 * Which pull requests to list. Empty fields do not filter. Users are given by uuid.
 * [titleContains] matches title text; [sourceBranch] finds the pull request of a branch. [newestUpdatedFirst] asks
 * Bitbucket to order them by last update, newest first, instead of its own order. [involvesUuid] keeps those the user
 * wrote, reviews or took part in; Bitbucket may refuse to filter on participants (Rejected).
 */
internal data class PullRequestQuery(
    val states: Set<PullRequestState> = setOf(PullRequestState.OPEN),
    val authorUuid: String? = null,
    val reviewerUuid: String? = null,
    val sourceBranch: String? = null,
    val destinationBranch: String? = null,
    val titleContains: String? = null,
    val draft: Boolean? = null,
    val newestUpdatedFirst: Boolean = false,
    val involvesUuid: String? = null,
)

/**
 * Changes to a pull request; null fields are left as they are. [reviewerUuids] replaces the whole reviewer list.
 * [revision] is the [PullRequest.revision] the change was made against, when known; a server that numbers
 * versions refuses the change with `Conflict` when the pull request has moved on. Ignored where versions are not
 * numbered (Cloud).
 */
internal data class PullRequestUpdate(
    val title: String? = null,
    val description: String? = null,
    val reviewerUuids: List<String>? = null,
    val draft: Boolean? = null,
    val destinationBranch: String? = null,
    val revision: Int? = null,
)

/**
 * A merge request: strategy, optional commit message, and whether to delete the source branch afterwards.
 * [revision] is used as in [PullRequestUpdate].
 */
internal data class MergeRequest(
    val strategy: MergeStrategy,
    val message: String? = null,
    val closeSourceBranch: Boolean = false,
    val revision: Int? = null,
)

/** A started merge to poll with [PullRequestsApi.mergeStatus]; [taskId] is Bitbucket's task id. */
internal data class MergeTask(val pullRequest: PrId, val taskId: String)

/** Progress of a merge. */
internal sealed interface MergeStatus {
    data object Pending : MergeStatus

    /**
     * Merged. [sourceBranchKept] says why the source branch is still there although the merge was asked to delete it;
     * null when it was deleted, was not to be, or the server does not tell.
     */
    data class Merged(val pullRequest: PullRequest, val sourceBranchKept: BitbucketError? = null) : MergeStatus

    data class Failed(val error: BitbucketError) : MergeStatus

    /**
     * The server took the merge without a complaint, but the pull request is still open: the server merges it later by
     * itself, as from a queue, or not at all. Its source branch was left alone.
     */
    data object Accepted : MergeStatus

    /**
     * The answer to the merge request was lost or unreadable, and the pull request is still open or could not be read:
     * the server may still be merging. Asked again some time later, a merge that did not happen is no longer known.
     */
    data object Unanswered : MergeStatus
}

/**
 * Pull request endpoints. Every function returns a [BitbucketResult]; see [BitbucketApi] for conventions.
 * Approve and request-changes exclude each other per user: setting one clears the other on Bitbucket.
 */
internal interface PullRequestsApi {
    /** Lists pull requests of [repo] matching [query], with reviewers and participants included. */
    suspend fun list(repo: RepoRef, query: PullRequestQuery, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<PullRequest>>

    /** Reads one pull request with its rendered description; `NotFound` when it does not exist. */
    suspend fun get(id: PrId, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<PullRequest>

    /** Creates a pull request in [repo]; `Rejected` with field errors when Bitbucket refuses the input. */
    suspend fun create(repo: RepoRef, request: NewPullRequest): BitbucketResult<PullRequest>

    /** Updates title, description, reviewers, draft flag or destination; returns the updated pull request. */
    suspend fun update(id: PrId, update: PullRequestUpdate): BitbucketResult<PullRequest>

    /** Approves as the current user; returns the user's participant entry. */
    suspend fun approve(id: PrId): BitbucketResult<Participant>

    /** Withdraws the current user's approval; `NotFound` when there was none. */
    suspend fun removeApproval(id: PrId): BitbucketResult<Unit>

    /** Requests changes as the current user; returns the user's participant entry. */
    suspend fun requestChanges(id: PrId): BitbucketResult<Participant>

    /** Withdraws the current user's change request; `NotFound` when there was none. */
    suspend fun removeChangeRequest(id: PrId): BitbucketResult<Unit>

    /**
     * Declines with an optional [reason]; `Rejected` when the pull request is already closed. [revision] is used as
     * in [PullRequestUpdate].
     */
    suspend fun decline(id: PrId, reason: String? = null, revision: Int? = null): BitbucketResult<PullRequest>

    /**
     * Reopens a declined pull request and returns it as it is then. [revision] is used as in [PullRequestUpdate].
     * `Rejected` when it is not declined, and, without a request, on a server that cannot reopen one (Bitbucket Cloud).
     */
    suspend fun reopen(id: PrId, revision: Int? = null): BitbucketResult<PullRequest> = BitbucketResult.failure(unsupportedOperation())

    /**
     * Starts an asynchronous merge; poll [mergeStatus] until it is no longer pending. `Rejected` when it cannot merge,
     * including, without a request, for a strategy the server does not offer.
     */
    suspend fun merge(id: PrId, request: MergeRequest): BitbucketResult<MergeTask>

    /**
     * Reads the progress of a merge started by [merge]. A merge Bitbucket finished at once reads as merged once,
     * through any client of the same account, within a few minutes; after that it is `NotFound`.
     */
    suspend fun mergeStatus(task: MergeTask): BitbucketResult<MergeStatus>

    /** Reads Bitbucket's pre-merge checks (state, permission, conflicts). */
    suspend fun mergeabilityChecks(id: PrId, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<List<MergeCheck>>

    /** Lists files that conflict between source and destination. */
    suspend fun conflicts(id: PrId, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<List<MergeConflict>>

    /** Reads the activity feed, newest first as Bitbucket returns it. */
    suspend fun activity(id: PrId, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<ActivityEvent>>

    /** Lists the pull request's commits, newest first. */
    suspend fun commits(id: PrId, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<Commit>>

    /**
     * Reads the unified diff, of the files at [paths] only when some are given (both paths of a renamed file keep the
     * rename; one alone shows an add or a delete); following Bitbucket's redirect is the client's job.
     */
    suspend fun diff(id: PrId, paths: List<String> = emptyList(), options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<String>

    /** Lists changed files with line counts. */
    suspend fun diffstat(id: PrId, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<ChangedFile>>

    /** Lists build statuses of the pull request's source commit. */
    suspend fun statuses(id: PrId, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<BuildStatus>>
}
