package org.willcodes.bitbrains.core.model

import java.time.Instant

internal enum class PullRequestState { OPEN, MERGED, DECLINED, SUPERSEDED }

/**
 * One side of a pull request: the repository, the branch and the head commit there.
 *
 * Source and destination each carry their own repository, so a pull request from a fork is representable.
 * [commitHash] holds the 12-character short hash Bitbucket reports here (any 7 to 40 hex characters are accepted);
 * compare it with other hashes only through [CommitHashes.sameCommit].
 */
internal data class BranchRef(val repository: RepoRef, val branch: String, val commitHash: String?) {
    init {
        require(branch.isNotBlank()) { "Branch name is required" }
        require(commitHash == null || CommitHashes.isValid(commitHash)) { "Invalid commit hash" }
    }
}

/**
 * A pull request, as listed and as shown in detail.
 *
 * One type serves both: the list is requested with reviewers and participants included, so the only
 * detail-only field is [descriptionHtml], which is null until the pull request has been loaded on its own.
 * [taskCount] counts unresolved tasks; [commentCount] excludes deleted and Bitbucket-pending comments.
 * [mergeCommitHash] is in the short form Bitbucket reports on pull requests.
 * [mergeStrategies] are the strategies the destination branch allows and [defaultMergeStrategy] the one its settings
 * choose, as Bitbucket reports them on the destination branch; empty and null when it does not report them.
 * [revision] is the server's version number of the pull request, sent back with changes so that a change made
 * meanwhile by someone else is refused as a conflict; null where the server does not number versions (Cloud).
 */
internal data class PullRequest(
    val id: PrId,
    val title: String,
    val description: String,
    val state: PullRequestState,
    val draft: Boolean,
    val author: User,
    val source: BranchRef,
    val destination: BranchRef,
    val reviewers: List<User>,
    val participants: List<Participant>,
    val commentCount: Int,
    val taskCount: Int,
    val closeSourceBranch: Boolean,
    val createdOn: Instant,
    val updatedOn: Instant,
    val webUrl: String,
    val descriptionHtml: String? = null,
    val closedBy: User? = null,
    val reason: String? = null,
    val mergeCommitHash: String? = null,
    val queued: Boolean = false,
    val mergeStrategies: List<MergeStrategy> = emptyList(),
    val defaultMergeStrategy: MergeStrategy? = null,
    val revision: Int? = null,
) {
    init {
        require(destination.repository == id.repo) { "A pull request belongs to its destination repository" }
        require(revision == null || revision >= 0) { "Revisions cannot be negative" }
        require(commentCount >= 0 && taskCount >= 0) { "Counts cannot be negative" }
        require(mergeCommitHash == null || CommitHashes.isValid(mergeCommitHash)) { "Invalid merge commit hash" }
    }

    val entityId: EntityId.PullRequest get() = EntityId.PullRequest(id)

    /** True when source and destination are different repositories. */
    val isFromFork: Boolean get() = source.repository != destination.repository

    /** The verdict of [user] on this pull request, by uuid. */
    fun verdictOf(user: User): ReviewVerdict =
        participants.firstOrNull { it.user.uuid == user.uuid }?.verdict ?: ReviewVerdict.NONE
}

/**
 * Git commit hashes as Bitbucket returns them: lower-case hex, sometimes full (40 characters, as on commits)
 * and sometimes abbreviated (12 characters, as on pull request branches, drafts and inline comments).
 */
internal object CommitHashes {
    private val HASH = Regex("""[0-9a-f]{7,40}""")

    /** True when [hash] is 7 to 40 lower-case hex characters, full or abbreviated. */
    fun isValid(hash: String): Boolean = HASH.matches(hash)

    /**
     * True when [a] and [b] name the same commit: both are valid and the shorter is a prefix of the longer.
     * Use this instead of `==` whenever either side may be abbreviated.
     */
    fun sameCommit(a: String?, b: String?): Boolean {
        if (a == null || b == null || !isValid(a) || !isValid(b)) return false
        return if (a.length <= b.length) b.startsWith(a) else a.startsWith(b)
    }
}
