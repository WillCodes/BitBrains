package org.willcodes.bitbrains.git.impl

import java.nio.file.Files
import java.nio.file.Path

/** How a local branch stands against its remote-tracking branch. */
internal enum class BranchRelation { SAME, BEHIND, AHEAD, DIVERGED }

/** What checking out, updating or opening a pull request branch came to; every case is told to the user. */
internal sealed interface BranchOutcome {
    /** The branch name cannot be passed to git safely, so nothing ran. */
    data object UnsafeName : BranchOutcome

    /** A git step failed with [output]; nothing after it ran. */
    data class Failed(val output: String) : BranchOutcome

    /** The IDE's git integration stopped the step and has already said why. */
    data object Reported : BranchOutcome

    /** [branch] does not exist on the remote (deleted, or not pushed yet). */
    data class RemoteBranchMissing(val branch: String) : BranchOutcome

    /**
     * The local branch of the same name tracks nothing and has commits the remote branch does not, and the remote has
     * commits it does not: it may be another branch of the user's own, so it was left alone and given no upstream.
     */
    data class UnrelatedLocalBranch(val local: String) : BranchOutcome

    /** The local branch of the same name tracks [upstream], another branch, so it was left alone. */
    data class TracksOtherBranch(val local: String, val upstream: String) : BranchOutcome

    /** The branch is already checked out; [upToDate] is false when the remote has commits it does not. */
    data class AlreadyOnBranch(val local: String, val upToDate: Boolean) : BranchOutcome

    /**
     * The branch is checked out: [created] when the local branch was new; [updated] when it was moved forward to the
     * remote; [notUpdated] when it and the remote have both moved on, so it was checked out as it was; [upstreamSet]
     * when an existing local branch that tracked nothing now tracks [upstream], the remote branch.
     */
    data class CheckedOut(
        val local: String,
        val created: Boolean,
        val updated: Boolean,
        val notUpdated: Boolean,
        val upstreamSet: Boolean = false,
        val upstream: String? = null,
    ) : BranchOutcome

    /** A worktree was added at [path] on [local]; [upstreamSet] and [upstream] as for [CheckedOut]. */
    data class WorktreeAdded(
        val local: String,
        val path: Path,
        val created: Boolean,
        val notUpdated: Boolean,
        val upstreamSet: Boolean = false,
        val upstream: String? = null,
    ) : BranchOutcome

    /** The worktree folder [path] exists and is not empty. */
    data class FolderNotEmpty(val path: Path) : BranchOutcome

    /** The current branch is not the pull request's source branch, so the target was not merged. */
    data class NotOnBranch(val branch: String, val current: String?) : BranchOutcome

    /** [reference] was merged into the current branch, or already was in it ([alreadyMerged]). */
    data class Merged(val local: String, val reference: String, val alreadyMerged: Boolean) : BranchOutcome
}

/**
 * Checks out, opens in a worktree and updates a pull request's source branch through [git]. Never forces, never
 * resets and never pushes: a local branch is only ever created, fast-forwarded or merged into, and anything git would
 * have to force is reported instead.
 */
internal class PullRequestBranchFlow(private val git: BranchGit) {
    /**
     * Fetches [branch] and checks it out as a local branch of the same name that tracks it: created when missing,
     * fast-forwarded when only behind. When it is already the current branch, says so instead.
     */
    suspend fun checkout(branch: String): BranchOutcome {
        if (!BranchNames.isSafe(branch)) return BranchOutcome.UnsafeName
        failure(git.fetch(branch))?.let { return it }
        val remoteBranch = git.remoteBranch(branch)
        val remoteRef = git.remoteRef(branch)
        if (git.hash(remoteRef) == null) return BranchOutcome.RemoteBranchMissing(branch)
        val current = git.currentBranch()
        if (current != null && isBranchOf(current, branch)) {
            return BranchOutcome.AlreadyOnBranch(current, relation(current, remoteRef).let { it == BranchRelation.SAME || it == BranchRelation.AHEAD })
        }
        if (!git.localBranchExists(branch)) {
            failure(git.checkoutNew(branch, remoteRef))?.let { return it }
            failure(git.setUpstream(branch, branch))?.let { return it }
            return BranchOutcome.CheckedOut(branch, created = true, updated = false, notUpdated = false)
        }
        otherUpstream(branch, remoteBranch)?.let { return it }
        val relation = relation(branch, remoteRef)
        val noUpstream = git.tracking(branch) == Tracking.None
        if (noUpstream && relation == BranchRelation.DIVERGED) return BranchOutcome.UnrelatedLocalBranch(branch)
        val (updated, notUpdated) = when (relation) {
            BranchRelation.BEHIND -> failure(git.fastForward(branch, remoteRef))?.let { return it } ?: (true to false)
            BranchRelation.DIVERGED -> false to true
            else -> false to false
        }
        failure(git.checkout(branch))?.let { return it }
        if (noUpstream) failure(git.setUpstream(branch, branch))?.let { return it }
        return BranchOutcome.CheckedOut(
            branch, created = false, updated = updated, notUpdated = notUpdated, upstreamSet = noUpstream, upstream = remoteBranch.takeIf { noUpstream },
        )
    }

    /** Merges the fetched remote [branch] into the current branch, which must be that branch. */
    suspend fun updateCurrent(branch: String): BranchOutcome = mergeInto(branch, branch)

    /**
     * Merges the pull request's target [target] into its source [branch], which must be checked out: fetches the
     * target first, then merges its remote-tracking branch. Nothing is pushed.
     */
    suspend fun updateFromTarget(branch: String, target: String): BranchOutcome = mergeInto(branch, target)

    /**
     * Fetches [branch] and adds a worktree for it at [path] (which must not exist or be empty): on the local branch
     * of the same name when there is one (fast-forwarded when only behind), else on a new local branch tracking it.
     */
    suspend fun openInWorktree(branch: String, path: Path): BranchOutcome {
        if (!BranchNames.isSafe(branch)) return BranchOutcome.UnsafeName
        if (Files.exists(path) && (!Files.isDirectory(path) || Files.list(path).use { it.findAny().isPresent })) {
            return BranchOutcome.FolderNotEmpty(path)
        }
        failure(git.fetch(branch))?.let { return it }
        val remoteBranch = git.remoteBranch(branch)
        val remoteRef = git.remoteRef(branch)
        if (git.hash(remoteRef) == null) return BranchOutcome.RemoteBranchMissing(branch)
        if (!git.localBranchExists(branch)) {
            failure(git.addWorktreeWithNewBranch(path, branch, remoteRef))?.let { return it }
            failure(git.setUpstream(branch, branch))?.let { return it }
            return BranchOutcome.WorktreeAdded(branch, path, created = true, notUpdated = false)
        }
        otherUpstream(branch, remoteBranch)?.let { return it }
        val relation = relation(branch, remoteRef)
        val noUpstream = git.tracking(branch) == Tracking.None
        if (noUpstream && relation == BranchRelation.DIVERGED) return BranchOutcome.UnrelatedLocalBranch(branch)
        val current = git.currentBranch() == branch
        val notUpdated = when (relation) {
            BranchRelation.BEHIND -> if (current) true else { failure(git.fastForward(branch, remoteRef))?.let { return it }; false }
            BranchRelation.DIVERGED -> true
            else -> false
        }
        failure(git.addWorktree(path, branch))?.let { return it }
        if (noUpstream) failure(git.setUpstream(branch, branch))?.let { return it }
        return BranchOutcome.WorktreeAdded(
            branch, path, created = false, notUpdated = notUpdated, upstreamSet = noUpstream, upstream = remoteBranch.takeIf { noUpstream },
        )
    }

    private suspend fun mergeInto(branch: String, from: String): BranchOutcome {
        if (!BranchNames.isSafe(branch) || !BranchNames.isSafe(from)) return BranchOutcome.UnsafeName
        val current = git.currentBranch()
        if (current == null || !isBranchOf(current, branch)) return BranchOutcome.NotOnBranch(branch, current)
        failure(git.fetch(from))?.let { return it }
        val shown = git.remoteBranch(from)
        val reference = git.remoteRef(from)
        val referenceHash = git.hash(reference) ?: return BranchOutcome.RemoteBranchMissing(from)
        if (git.isAncestor(referenceHash, "HEAD")) return BranchOutcome.Merged(current, shown, alreadyMerged = true)
        failure(git.merge(reference))?.let { return it }
        return BranchOutcome.Merged(current, shown, alreadyMerged = false)
    }

    /** True when the local branch [local] is the pull request's [branch]: the same name, or tracking it. */
    private fun isBranchOf(local: String, branch: String): Boolean = when (val tracking = git.tracking(local)) {
        Tracking.None -> local == branch
        is Tracking.Remote -> tracking.upstream == git.remoteBranch(branch)
        is Tracking.Other -> false
    }

    /** Null when [local] tracks nothing or [remoteBranch]; otherwise what it tracks, so it is left unchanged. */
    private fun otherUpstream(local: String, remoteBranch: String): BranchOutcome? = when (val tracking = git.tracking(local)) {
        Tracking.None -> null
        is Tracking.Remote -> if (tracking.upstream == remoteBranch) null else BranchOutcome.TracksOtherBranch(local, tracking.upstream)
        is Tracking.Other -> BranchOutcome.TracksOtherBranch(local, tracking.description)
    }

    private fun relation(local: String, remoteRef: String): BranchRelation {
        val localHash = git.hash("refs/heads/$local")
        val remoteHash = git.hash(remoteRef)
        return when {
            localHash == null || remoteHash == null -> BranchRelation.DIVERGED
            localHash == remoteHash -> BranchRelation.SAME
            git.isAncestor(localHash, remoteHash) -> BranchRelation.BEHIND
            git.isAncestor(remoteHash, localHash) -> BranchRelation.AHEAD
            else -> BranchRelation.DIVERGED
        }
    }

    private fun failure(step: GitStep): BranchOutcome? = when (step) {
        GitStep.Done -> null
        GitStep.Reported -> BranchOutcome.Reported
        is GitStep.Failed -> BranchOutcome.Failed(step.output)
    }
}
