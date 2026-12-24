package org.willcodes.bitbrains.core.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.unsupportedOperation
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.BitbucketRemote
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.LOCAL_REFUSAL_FIELD_PREFIX
import org.willcodes.bitbrains.core.model.MergeCheck
import org.willcodes.bitbrains.core.model.MergeConflict
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User

/** The field error key of the refusal of a change to a closed pull request; its value is the reason, worded for display. */
internal const val CLOSED_PULL_REQUEST_FIELD: String = LOCAL_REFUSAL_FIELD_PREFIX + "state"

/** The field error key of a refusal of blank comment or task text; its value is the reason, worded for display. */
internal const val CONTENT_FIELD: String = LOCAL_REFUSAL_FIELD_PREFIX + "content"

/** The field error key of a refusal of a reply given its own position; its value is the reason, worded for display. */
internal const val ANCHOR_FIELD: String = LOCAL_REFUSAL_FIELD_PREFIX + "anchor"

/**
 * The status of the `Unexpected` failure of a merge whose outcome Bitbucket had not reported by the deadline
 * (like HTTP 202: accepted, not known to be finished). Its message, worded for display, says the merge may still
 * complete.
 */
internal const val MERGE_OUTCOME_UNKNOWN_STATUS: Int = 202

/**
 * The status of the `Unexpected` failure of a merge the server accepted without merging the pull request (like HTTP
 * 102: taken, still being worked on). The server may merge it later by itself.
 */
internal const val MERGE_ACCEPTED_STATUS: Int = 102

/** True when this error is a merge the server accepted but has not carried out yet; nothing about it is unclear or wrong. */
internal val BitbucketError.isAcceptedMerge: Boolean
    get() = this is BitbucketError.Unexpected && status == MERGE_ACCEPTED_STATUS

/** Quick filters of the pull request list, relative to the signed-in user. */
internal enum class QuickFilter {
    ASSIGNED_TO_ME,
    CREATED_BY_ME,

    /**
     * Pull requests I review and have not approved (including those where I requested changes), and my own with
     * open tasks, a failed build or an unresolved inline thread (a thread on general comments does not count).
     * Only open pull requests need attention: closed ones are left out whatever the state filter asks for. The
     * other filters still apply; author and reviewer filters are replaced by this one.
     */
    NEEDS_MY_ATTENTION,
}

/**
 * The pull request list's search and filters; users are given by uuid. A [quickFilter] replaces the author or
 * reviewer filter it implies: "created by me" replaces [authorUuid], "assigned to me" replaces [reviewerUuid],
 * and "needs my attention" replaces both.
 */
internal data class PullRequestFilter(
    val states: Set<PullRequestState> = setOf(PullRequestState.OPEN),
    val draftOnly: Boolean = false,
    val authorUuid: String? = null,
    val reviewerUuid: String? = null,
    val destinationBranch: String? = null,
    val search: String? = null,
    val quickFilter: QuickFilter? = null,
)

/** The loaded part of the list for [repository]; [hasMore] is true while further pages exist. */
internal data class PullRequestList(val repository: RepoRef, val items: List<PullRequest>, val hasMore: Boolean)

/**
 * What the list shows, mapped from the project's resolved repository target: [remote] is the first of the
 * project's Bitbucket remotes, read through [account], the account chosen for it (whatever its sign-in status);
 * [candidates] are all of them, so the list can say which one it shows when there are several.
 */
internal data class ListTarget(val account: AccountId, val remote: BitbucketRemote, val candidates: List<BitbucketRemote>) {
    init {
        require(remote in candidates) { "The chosen remote must be one of the candidates" }
    }

    val repository: RepoRef get() = remote.repository

    /** True when the project has more than one Bitbucket remote, so the choice is worth showing. */
    val isChoice: Boolean get() = candidates.size > 1
}

/**
 * The project's pull request list. A project service.
 *
 * - Failures appear as [LoadingState.Failed] in [list], keeping the rows already shown.
 * - While there is no [target], [list] stays in its initial state ([LoadingState.INITIAL]); views show the
 *   missing repository or account instead of the list.
 * - When the target's account needs to sign in again, [list] fails with `Unauthorized` and keeps no rows; it
 *   loads again once the account is usable; the target stays on that account meanwhile. When the account signs
 *   out (is removed), the target moves to another account, or becomes null when none is left.
 */
internal interface PullRequestListService {
    /** What the list shows, or null when the project has no Bitbucket remote or no account has been added. */
    val target: StateFlow<ListTarget?>

    /** The user signed in to the target's account, or null while unknown; quick filters are relative to this user. */
    val currentUser: StateFlow<User?>

    val filter: StateFlow<PullRequestFilter>

    val list: StateFlow<LoadingState<PullRequestList>>

    /** Replaces the filter and reloads from the first page. */
    fun setFilter(filter: PullRequestFilter)

    /** Reloads from the first page, bypassing the response cache when [bypassCache] is true (manual refresh). */
    suspend fun refresh(bypassCache: Boolean = true)

    /**
     * Shows [pullRequest], as a change made by [account] left it, in its row and in its place; does nothing when it is not listed.
     * It stays listed even when the filter would now leave it out, until the next load. A load already running, which
     * may have been answered before the change, starts again.
     */
    fun show(account: AccountId, pullRequest: PullRequest) {}

    /** Appends the next page; does nothing on the last page. */
    suspend fun loadMore()

    /**
     * The combined build state ([combinedBuildState]) of open pull requests in [list], filled only for those asked
     * for with [requestBuildStates]. A pull request without builds, or whose builds could not be read, has no entry.
     * Cleared with the list when the target changes or its account stops being usable.
     */
    val buildStates: StateFlow<Map<PrId, BuildState>> get() = NO_BUILD_STATES

    /**
     * Reads the build states of the open pull requests among [visible] that are in [list], a few at a time and off
     * the calling thread; returns at once. A pull request is read again only when its source commit has changed,
     * or after a refresh that bypasses the cache. Pull requests not in the list, and closed ones, are ignored.
     */
    fun requestBuildStates(visible: Set<PrId>) {}
}

private val NO_BUILD_STATES: StateFlow<Map<PrId, BuildState>> = MutableStateFlow<Map<PrId, BuildState>>(emptyMap()).asStateFlow()

/**
 * The state a pull request's builds add up to, for one line or icon: failed when any build failed, otherwise
 * running when any still runs, otherwise stopped when any was stopped, successful when all succeeded, and unknown
 * for any other mix. Null without builds. When [commitHash] is given only builds of that commit count, so builds of
 * an earlier push are not shown as the current state; hashes compare by prefix, since Bitbucket reports both short
 * and full ones.
 */
internal fun combinedBuildState(statuses: List<BuildStatus>, commitHash: String? = null): BuildState? {
    val counted = if (commitHash == null) statuses else statuses.filter { it.commitHash.startsWith(commitHash) || commitHash.startsWith(it.commitHash) }
    if (counted.isEmpty()) return null
    val states = counted.map { it.state }.toSet()
    return when {
        BuildState.FAILED in states -> BuildState.FAILED
        BuildState.INPROGRESS in states -> BuildState.INPROGRESS
        BuildState.STOPPED in states -> BuildState.STOPPED
        states == setOf(BuildState.SUCCESSFUL) -> BuildState.SUCCESSFUL
        else -> BuildState.UNKNOWN
    }
}

/** A comment as views show it: published on Bitbucket, or a local draft. */
internal sealed interface ReviewComment {
    val entityId: EntityId

    data class Published(val comment: Comment) : ReviewComment {
        override val entityId: EntityId get() = comment.entityId
    }

    data class Drafted(val draft: Draft) : ReviewComment {
        override val entityId: EntityId get() = draft.entityId
    }
}

/** The drafts of [drafts] for which [isOnGoneComment] holds. */
internal fun draftsOnGoneComments(drafts: List<Draft>, comments: List<ReviewComment>?, cutShort: Boolean): List<Draft> {
    if (comments == null) return emptyList()
    val isDeleted = HashMap<Long, Boolean>()
    for (item in comments) if (item is ReviewComment.Published) isDeleted[item.comment.id] = item.comment.deleted
    return drafts.filter { draft ->
        val parent = draft.parent
        // One posted already has only to become a task: what it was posted on no longer matters.
        draft.postedComment == null && parent is EntityId.Comment && (isDeleted[parent.commentId] ?: !cutShort)
    }
}

/**
 * Whether this draft is still to be posted on a published comment that [comments] no longer list, or list as deleted, so
 * it cannot go there; not known, and so false, while they were not read (null), and for a comment not listed when the
 * list was [cutShort].
 */
internal fun Draft.isOnGoneComment(comments: List<ReviewComment>?, cutShort: Boolean): Boolean =
    draftsOnGoneComments(listOf(this), comments, cutShort).isNotEmpty()

/** A task as views show it: published on Bitbucket, or a local draft. */
internal sealed interface ReviewTask {
    val entityId: EntityId

    data class Published(val task: PrTask) : ReviewTask {
        override val entityId: EntityId get() = task.entityId
    }

    data class Drafted(val draft: Draft) : ReviewTask {
        override val entityId: EntityId get() = draft.entityId
    }
}

/** What stands between a pull request and a merge: Bitbucket's checks and the conflicting files. */
internal data class MergeReadiness(val checks: List<MergeCheck>, val conflicts: List<MergeConflict>) {
    /** True when no blocking check failed. */
    val canMerge: Boolean get() = checks.none { it.blocking && !it.passed }
}

/** The largest file [PullRequestSession.fileContent] reads, in bytes. */
internal const val MAX_FILE_CONTENT_BYTES: Int = 2 * 1024 * 1024

/**
 * The largest diff of one file (a diff read with a path) the session reads, in bytes; a larger one fails with an
 * error for which [isTooLargeRead] is true.
 */
internal const val MAX_FILE_DIFF_BYTES: Int = 2 * MAX_FILE_CONTENT_BYTES

/** True when this error is a read stopped at its size limit, such as a diff of one file over [MAX_FILE_DIFF_BYTES]. */
internal val BitbucketError.isTooLargeRead: Boolean
    get() = this is BitbucketError.Unexpected && status == ReadOptions.TOO_LARGE_STATUS

/** The files a comparison or a commit changed, [cutShort] when the server may have more files than it lists. */
internal data class FileChanges(val files: List<ChangedFile>, val cutShort: Boolean = false)

/** A pull request's commits (newest first) and changed files, [filesCutShort] when the server may have more files than it lists. */
internal data class PullRequestChanges(val commits: List<Commit>, val files: List<ChangedFile>, val filesCutShort: Boolean = false)

/** The parts of a session that can be refreshed separately. */
internal enum class SessionPart { DETAILS, COMMENTS, TASKS, STATUSES, MERGE_READINESS, CHANGES, ACTIVITY }

/** The flow of [part]'s state. */
internal fun PullRequestSession.stateOf(part: SessionPart): StateFlow<LoadingState<*>> = when (part) {
    SessionPart.DETAILS -> details
    SessionPart.COMMENTS -> comments
    SessionPart.TASKS -> tasks
    SessionPart.STATUSES -> statuses
    SessionPart.MERGE_READINESS -> mergeReadiness
    SessionPart.CHANGES -> changes
    SessionPart.ACTIVITY -> activity
}

/**
 * Has [part] loaded ([PullRequestSession.load]) and waits until no load of it is running. Use this rather than
 * waiting on a part's flow alone: a part never asked for shows `Loading` with no value for good, so waiting for it to
 * settle without asking never ends. Waits without limit (a disposed session loads nothing), so callers that must not
 * wait for good bound the wait.
 */
internal suspend fun PullRequestSession.loaded(part: SessionPart) {
    load(setOf(part))
    stateOf(part).first { it !is LoadingState.Loading }
}

/**
 * Everything about one open pull request as seen through one account, shared by every view and by the agent
 * tools so they always agree.
 *
 * - Each part is its own flow with loading, value and error states. The details load when the session is created;
 *   every other part loads on first demand ([load], or a [refresh] or [readAgain] of it) and shows `Loading` with
 *   no value until then.
 * - [comments] and [tasks] merge published items with this IDE's local drafts for the same [key].
 * - Mutations are suspend functions returning a [BitbucketResult]; on success the affected flows update
 *   before the function returns, on failure the flows keep their state and the caller shows the error.
 *   Every mutation can fail with `Unauthorized`, `Forbidden`, `RateLimited`, `Network` or `Server`; the
 *   failures particular to one mutation are named on it.
 * - Revision reads ([diff], [diffBetween], [changesBetween], [commitDiff], [commitChanges], [diffAsOf],
 *   [fileContent]) go to the source
 *   repository, so commits that exist only in a fork resolve. Revisions are commit hashes, short or full.
 * - A closed pull request is refused before calling Bitbucket: `Rejected` whose field errors hold
 *   [CLOSED_PULL_REQUEST_FIELD] with a reason worded for display. So is input that cannot be sent at all (see
 *   [postComment] and [createTask]). Every other refusal is Bitbucket's own answer.
 * - [comments] and [tasks] show local drafts even while the published items have not loaded or failed to load.
 * - [activity] is in time order, oldest first. Comment and task counts in [details] are adjusted locally by
 *   mutations until the next read of the details brings Bitbucket's own.
 * - While the account needs to sign in again, every call fails with `Unauthorized`; a refresh after signing in
 *   loads the parts again.
 * - Where a task is a comment with a flag ([ServerCapabilities.tasksAreComments]), it is in both [comments] (with its
 *   [Comment.task] set) and [tasks], under one id; every change and refresh of the session keeps the two in step.
 * - Where the server numbers versions ([PullRequest.revision]), changes of the pull request are sent with the
 *   version shown. A change refused because the pull request moved on fails with `Conflict`, after the details have
 *   been read again once; nothing is sent again by itself.
 */
internal interface PullRequestSession {
    val key: ReviewKey
    val id: PrId get() = key.pr

    /** What the server of the session's account offers. */
    val capabilities: ServerCapabilities get() = ServerCapabilities.CLOUD

    /**
     * How many requests the session's reads have made so far beyond the one each page of a list usually takes; for
     * callers that keep to a number of requests. The difference between two answers is what the reads between them cost.
     */
    fun extraRequests(): Long = 0

    /** The user signed in to the session's account, or null while unknown; verdicts and authorship are relative to this user. */
    val currentUser: StateFlow<User?>

    val details: StateFlow<LoadingState<PullRequest>>
    val comments: StateFlow<LoadingState<List<ReviewComment>>>

    /** True when the server ended the [comments] at a limit of its own: one not among them may still be there. */
    val commentsCutShort: Boolean get() = false
    val tasks: StateFlow<LoadingState<List<ReviewTask>>>
    val statuses: StateFlow<LoadingState<List<BuildStatus>>>
    val mergeReadiness: StateFlow<LoadingState<MergeReadiness>>
    val changes: StateFlow<LoadingState<PullRequestChanges>>
    val activity: StateFlow<LoadingState<List<ActivityEvent>>>

    /**
     * Has [parts] loaded when they have not been yet: each part's first load starts on its first demand, once the
     * details have loaded (or at once, when they already have), and later demands do nothing. Parts held back
     * because the pull request cannot be seen keep showing that failure. Returns at once.
     */
    fun load(parts: Set<SessionPart>)

    /**
     * The parts whose first load has started: those some view, the drafts or a refresh asked for. A part that was
     * never asked for is not among them.
     */
    fun startedParts(): Set<SessionPart>

    /**
     * Reloads [parts]; bypasses the response cache when [bypassCache] is true. Returns when the reloads finish.
     * On a disposed session the parts fail with `Unauthorized` instead.
     */
    suspend fun refresh(parts: Set<SessionPart> = SessionPart.entries.toSet(), bypassCache: Boolean = true)

    /**
     * Reads [parts] again from Bitbucket, bypassing the response cache, with requests sent after this call: unlike
     * [refresh], it never returns the result of a load already running when it was called (such a load reads once
     * more instead). Returns when the reads finish. For checks that must know their reads are newer than something
     * they saw; other callers use [refresh]. On a disposed session the parts fail with `Unauthorized` instead.
     */
    suspend fun readAgain(parts: Set<SessionPart>) = refresh(parts, bypassCache = true)

    /**
     * Reads the unified diff of the whole pull request, or of the files at [paths] only (at most
     * [MAX_FILE_DIFF_BYTES]); a renamed file is read with both its paths, as one alone loses the rename.
     */
    suspend fun diff(paths: List<String> = emptyList()): BitbucketResult<String>

    /**
     * Reads the unified diff straight from commit [from] to commit [to] (not from their merge base, so it stays
     * right after a force-push), of the files at [paths] only when some are given; used to show what changed since
     * a review and to re-map anchors. `NotFound` when either commit is unknown.
     */
    suspend fun diffBetween(from: String, to: String, paths: List<String> = emptyList()): BitbucketResult<String>

    /** Lists the files changed straight from commit [from] to commit [to], as [diffBetween] compares them. */
    suspend fun changesBetween(from: String, to: String): BitbucketResult<FileChanges>

    /** Reads the unified diff of [commit] against its first parent, of the files at [paths] only when some are given. */
    suspend fun commitDiff(commit: String, paths: List<String> = emptyList()): BitbucketResult<String>

    /** Lists the files [commit] changed against its first parent. */
    suspend fun commitChanges(commit: String): BitbucketResult<FileChanges>

    /**
     * Reads the unified diff the pull request showed when its source was at commit [source] and its destination at
     * commit [destination]: from their merge base to [source], of the files at [paths] only when some are given.
     * Used to show a comment on the code it was written on. `NotFound` when either commit is unknown.
     */
    suspend fun diffAsOf(source: String, destination: String, paths: List<String> = emptyList()): BitbucketResult<String>

    /**
     * Reads the file at [path] as it is at commit [revision], at most [MAX_FILE_CONTENT_BYTES]: its text, or
     * [FileContent.Binary], or [FileContent.TooLarge] for a larger file. `NotFound` when the commit or the file
     * does not exist there.
     */
    suspend fun fileContent(revision: String, path: String): BitbucketResult<FileContent>

    /**
     * Reads which commit the pull request's source branch is at in its repository, bypassing the response cache. For a
     * moment after a push that is newer than the one the pull request itself says it is at. Null when the branch is not
     * there any more or its commit is not told. This default, for stand-ins, knows none.
     */
    suspend fun sourceTip(): BitbucketResult<String?> = BitbucketResult.Success(null)

    /**
     * Posts a general comment, an inline comment at [anchor], or a reply to the published comment [parentId].
     * An inline comment records the pull request's current source and destination commits as its revisions.
     * `NotFound` when the parent was deleted; `Rejected` when the anchor's lines are not in the diff.
     * Blank [text] is refused before calling Bitbucket (`Rejected` on [CONTENT_FIELD]), as is an [anchor] together
     * with a [parentId] (`Rejected` on [ANCHOR_FIELD]); a reply takes its parent's position.
     */
    suspend fun postComment(text: String, anchor: CommentAnchor? = null, parentId: Long? = null): BitbucketResult<Comment>

    /** Replaces a published comment's text; `Forbidden` when the signed-in user did not write it. */
    suspend fun editComment(commentId: Long, text: String): BitbucketResult<Comment>

    /**
     * [editComment] for a user who began from the text [begunFrom]: where the server numbers versions, `Conflict`,
     * changing nothing, when the comment no longer has that text ([commentText] tells which it has). Elsewhere, and in
     * this default for stand-ins, the same as the other.
     */
    suspend fun editComment(commentId: Long, text: String, begunFrom: String): BitbucketResult<Comment> = editComment(commentId, text)

    /** The text the comment (or, where tasks are comments, the task) [commentId] has now, read from the server. */
    suspend fun commentText(commentId: Long): BitbucketResult<String> = BitbucketResult.Failure(unsupportedOperation())

    /**
     * Makes the published comment [commentId] a task ([task]), or a plain comment again; only where a task is a comment
     * with a flag ([ServerCapabilities.tasksAreComments]), refused elsewhere. `NotFound` when the comment is gone.
     */
    suspend fun setTask(commentId: Long, task: Boolean): BitbucketResult<Comment> = BitbucketResult.Failure(unsupportedOperation())

    /** Deletes a published comment; `Forbidden` when the signed-in user may not, `NotFound` when already gone. */
    suspend fun deleteComment(commentId: Long): BitbucketResult<Unit>

    /** Resolves the thread rooted at [commentId]; `Conflict` when it is already resolved. */
    suspend fun resolveThread(commentId: Long): BitbucketResult<Unit>

    /** Reopens the resolved thread rooted at [commentId]; `NotFound` or `Conflict` when it is not resolved. */
    suspend fun reopenThread(commentId: Long): BitbucketResult<Unit>

    /**
     * Creates a task on the pull request, or on the published comment [commentId]; `NotFound` when that comment is
     * gone. Blank [text] is refused before calling Bitbucket (`Rejected` on [CONTENT_FIELD]).
     */
    suspend fun createTask(text: String, commentId: Long? = null): BitbucketResult<PrTask>

    /** Replaces a task's text; `Forbidden` when the signed-in user may not edit it. */
    suspend fun editTask(taskId: Long, text: String): BitbucketResult<PrTask>

    /** [editTask] for a user who began from the text [begunFrom], as the [editComment] that takes one. */
    suspend fun editTask(taskId: Long, text: String, begunFrom: String): BitbucketResult<PrTask> = editTask(taskId, text)

    /** Marks a task resolved; `NotFound` when the task is gone. */
    suspend fun resolveTask(taskId: Long): BitbucketResult<PrTask>

    /** Marks a task unresolved; `NotFound` when the task is gone. */
    suspend fun reopenTask(taskId: Long): BitbucketResult<PrTask>

    /** Deletes a task; `Forbidden` when the signed-in user may not, `NotFound` when already gone. */
    suspend fun deleteTask(taskId: Long): BitbucketResult<Unit>

    /** Approves as the signed-in user, the author included (clearing a change request); `Rejected` when it is closed. */
    suspend fun approve(): BitbucketResult<Unit>

    /** Withdraws the signed-in user's approval; `NotFound` when there was none. */
    suspend fun removeApproval(): BitbucketResult<Unit>

    /** Requests changes as the signed-in user, the author included (clearing an approval); `Rejected` when it is closed. */
    suspend fun requestChanges(): BitbucketResult<Unit>

    /** Withdraws the signed-in user's change request; `NotFound` when there was none. */
    suspend fun removeChangeRequest(): BitbucketResult<Unit>

    /**
     * Changes the title and/or description; null leaves a field unchanged, and with both null the details are
     * read afresh and returned. The reviewers are read afresh just before and sent with the change, so it keeps
     * them, also one added since the details were last read; when that read fails nothing is sent and its error is
     * returned. `Rejected` when Bitbucket refuses the input.
     */
    suspend fun updateDetails(title: String? = null, description: String? = null): BitbucketResult<PullRequest>

    /**
     * Changes the title and/or description (null leaves a field unchanged) and replaces the reviewers with the users
     * [reviewerUuids]. The session sends this as one update. This default, for stand-ins, makes two calls (the
     * details, then the reviewers), so a failure between them leaves the details changed and the reviewers not.
     * `Rejected` when Bitbucket refuses the input or a reviewer.
     */
    suspend fun updateDetails(title: String?, description: String?, reviewerUuids: List<String>): BitbucketResult<PullRequest> =
        when (val result = updateDetails(title, description)) {
            is BitbucketResult.Failure -> result
            is BitbucketResult.Success -> setReviewers(reviewerUuids)
        }

    /**
     * As [updateDetails] with the reviewers, for a change the user began from [begunFrom], the pull request's
     * [PullRequest.revision] they were shown (null where the server has none). It is sent with that revision, not with
     * the one read last, so a server that keeps revisions refuses it with `Conflict` when the pull request moved on
     * since. With title and description null only the reviewers are changed. This default, for stand-ins, does not
     * compare.
     */
    suspend fun updateDetails(title: String?, description: String?, reviewerUuids: List<String>, begunFrom: Int?): BitbucketResult<PullRequest> =
        if (title == null && description == null) setReviewers(reviewerUuids) else updateDetails(title, description, reviewerUuids)

    /** Replaces the reviewers with the users [reviewerUuids]; `Rejected` when Bitbucket refuses one (such as the author). */
    suspend fun setReviewers(reviewerUuids: List<String>): BitbucketResult<PullRequest>

    /**
     * Marks the pull request as draft or ready for review, keeping the reviewers as Bitbucket has them (read afresh
     * just before; a failed read refuses the change with its error). `Rejected` when it is closed.
     */
    suspend fun setDraft(draft: Boolean): BitbucketResult<PullRequest>

    /**
     * Merges and follows Bitbucket's asynchronous merge until it finishes; returns the merged pull request.
     * `Rejected` when a blocking check fails or the strategy is not allowed; `Conflict` when the pull request
     * changed meanwhile. Unanswered polls are retried for a few minutes; if Bitbucket has still not reported an
     * outcome then, the result is `Unexpected` with status [MERGE_OUTCOME_UNKNOWN_STATUS] and a message worded for
     * display: the merge may yet complete, and details and merge readiness have been read again. When the server
     * accepted the merge but the pull request is still open, the result is a failure for which [isAcceptedMerge] is
     * true, after the same reads; the source branch is left alone then.
     */
    suspend fun merge(strategy: MergeStrategy, message: String? = null, closeSourceBranch: Boolean = false): BitbucketResult<PullRequest>

    /** Declines with an optional [reason]; `Rejected` when it is already closed. */
    suspend fun decline(reason: String? = null): BitbucketResult<PullRequest>

    /**
     * Reopens a declined pull request and returns it open. `Rejected` when it is not declined, or when the server
     * cannot reopen one (see `ServerCapabilities.reopenDeclined`). This default, for stand-ins, refuses.
     */
    suspend fun reopen(): BitbucketResult<PullRequest> = BitbucketResult.Failure(BitbucketError.Rejected())

    /**
     * Why the source branch is still there although the last merge of this session was asked to delete it; null until
     * a merge left it, and again once another merge starts.
     */
    val sourceBranchKept: StateFlow<BitbucketError?> get() = MutableStateFlow(null)

    /**
     * Asks Bitbucket again about the last merge of this session whose outcome was unknown when [merge] returned. A
     * merged answer is stored as the details; [UnfinishedMerge.None] when there is no such merge or Bitbucket no
     * longer knows its task.
     */
    suspend fun checkUnfinishedMerge(): UnfinishedMerge = UnfinishedMerge.None
}

/** What Bitbucket says now about a merge whose outcome was unknown. */
internal sealed interface UnfinishedMerge {
    /** There is no such merge, or Bitbucket no longer knows its task: it will not finish. */
    data object None : UnfinishedMerge

    /** Bitbucket is still merging. */
    data object Pending : UnfinishedMerge

    /** The answer to the merge was lost, and it may still complete although the pull request is open. */
    data object Unanswered : UnfinishedMerge

    data class Merged(val pullRequest: PullRequest) : UnfinishedMerge

    data class Failed(val error: BitbucketError) : UnfinishedMerge

    /** Bitbucket could not be asked. */
    data class Unreadable(val error: BitbucketError) : UnfinishedMerge
}

/**
 * The registry of open pull request sessions, keyed by account and pull request. A project service.
 * A session lives while any holder is active, plus a short grace period, and is then disposed. When the
 * account behind a key signs out, its sessions are disposed at once; while it only needs to sign in again, the
 * sessions stay. A disposed session's key leaves [open]: holders then acquire a new session for the key.
 */
internal interface PullRequestSessions {
    /** The keys that currently have a session. A session is disposed before its key leaves this set. */
    val open: StateFlow<Set<ReviewKey>>

    /** The comments' confirmations of these sessions, one per session shared by all who hold it. */
    val confirmations: CommentsConfirmations

    /** The open session of [key], or null when there is none; neither creates one nor keeps it alive. */
    fun find(key: ReviewKey): PullRequestSession?

    /** Returns the session for [key], creating it on first use, and keeps it alive until [holder] completes. */
    fun acquire(key: ReviewKey, holder: CoroutineScope): PullRequestSession

    /** Runs [block] with the session for [key] held for the block's duration, and returns its result. */
    suspend fun <T> withSession(key: ReviewKey, block: suspend (PullRequestSession) -> T): T
}
