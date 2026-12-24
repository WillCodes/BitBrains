package org.willcodes.bitbrains.ui.editor.impl

import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.PullRequest

/**
 * The checked-out branch of the project's Bitbucket repository as git shows it: the git root it lives in
 * ([rootPath]), the account the repository is read through, the open pull requests whose source is this branch (null
 * while not known yet) and the commit checked out ([localHead], null when unknown).
 */
internal data class BranchState(
    val rootPath: String,
    val account: AccountId,
    val pullRequests: List<PullRequest>?,
    val localHead: String?,
)

/** How the commit checked out relates to a pull request's source commit. */
internal enum class HeadRelation {
    /** The same commit. */
    SAME,

    /** The pull request's source commit is an ancestor of the local one: there are local commits not pushed yet. */
    AHEAD,

    /** The local commit is an ancestor of the pull request's source commit: the branch has not been updated. */
    BEHIND,

    /** Neither is an ancestor of the other. */
    DIVERGED,

    /** Not known: a commit is missing locally, or git could not tell. */
    UNKNOWN,
    ;

    /**
     * True when the editor can show the pull request's review: the local code is its source commit, or that commit
     * with local commits on top. Positions are then mapped from the pull request's text to the editor's.
     */
    val reviewable: Boolean get() = this == SAME || this == AHEAD
}

/** Tells whether one commit is an ancestor of (or the same as) another in a git root; null when git cannot tell. */
internal fun interface CommitAncestry {
    suspend fun isAncestor(rootPath: String, ancestor: String, descendant: String): Boolean?
}

/** The pull request that applies to the checked-out branch, and how the local commit relates to it. */
internal data class BranchMatch(val pullRequest: PullRequest, val relation: HeadRelation)

/** Decides which open pull request of the checked-out branch the editor reviews. */
internal object BranchMatching {
    /** How [localHead] relates to [sourceHead] in [rootPath], asking [ancestry] only when they are not the same commit. */
    suspend fun relation(rootPath: String, localHead: String?, sourceHead: String?, ancestry: CommitAncestry): HeadRelation {
        if (localHead == null || sourceHead == null || !CommitHashes.isValid(localHead) || !CommitHashes.isValid(sourceHead)) return HeadRelation.UNKNOWN
        if (CommitHashes.sameCommit(localHead, sourceHead)) return HeadRelation.SAME
        val ahead = ancestry.isAncestor(rootPath, sourceHead, localHead)
        if (ahead == true) return HeadRelation.AHEAD
        val behind = ancestry.isAncestor(rootPath, localHead, sourceHead)
        return when {
            behind == true -> HeadRelation.BEHIND
            ahead == false && behind == false -> HeadRelation.DIVERGED
            else -> HeadRelation.UNKNOWN
        }
    }

    /**
     * The pull request of [state]'s branch to review, or null when the branch has none (or they are not known yet).
     * With several (one branch can be the source of pull requests into different targets), the one whose source
     * commit is the local commit wins, then one the local commit is ahead of, then the others; among equals the most
     * recently updated, then the highest number.
     */
    suspend fun choose(state: BranchState, ancestry: CommitAncestry): BranchMatch? {
        val candidates = state.pullRequests.orEmpty().filter { !it.isFromFork }
        if (candidates.isEmpty()) return null
        val related = candidates.map { BranchMatch(it, relation(state.rootPath, state.localHead, it.source.commitHash, ancestry)) }
        return related.sortedWith(
            compareBy<BranchMatch> { it.relation.ordinal }
                .thenByDescending { it.pullRequest.updatedOn }
                .thenByDescending { it.pullRequest.id.number },
        ).first()
    }
}
