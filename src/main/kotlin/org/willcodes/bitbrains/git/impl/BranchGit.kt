package org.willcodes.bitbrains.git.impl

import java.nio.file.Path

/** What one git step did. */
internal sealed interface GitStep {
    /** The step finished. */
    data object Done : GitStep

    /** The step failed; [output] is git's own message (outside text). */
    data class Failed(val output: String) : GitStep

    /** The step did not finish and git's integration has already told the user why (its own dialog or notification). */
    data object Reported : GitStep
}

/** What a local branch tracks, as its configuration says. */
internal sealed interface Tracking {
    /** Neither `branch.<name>.remote` nor `branch.<name>.merge` is set. */
    data object None : Tracking

    /** A branch of a remote, as `remote/branch`. */
    data class Remote(val upstream: String) : Tracking

    /** Anything else: a local branch, a ref outside `refs/heads/`, or half a configuration; [description] says what (outside text). */
    data class Other(val description: String) : Tracking
}

/** The commands the pull request branch operations run, plain git verbs. */
internal enum class GitVerb { REV_PARSE, CONFIG, MERGE_BASE, FETCH, WORKTREE }

/** The outcome of a git command run through a [GitRunner]: exit code and output. */
internal data class GitOutput(val exitCode: Int, val output: String, val error: String) {
    val success: Boolean get() = exitCode == 0
}

/** Runs local git commands in one repository; blocking, called off the UI thread. */
internal fun interface GitRunner {
    fun run(verb: GitVerb, arguments: List<String>): GitOutput
}

/**
 * The git work behind checking out and updating a pull request's branch, in one repository and towards one remote
 * ([remote], the Bitbucket remote). Every function blocks or suspends off the UI thread.
 *
 * Reading and small local steps go through [runner]; fetching from the remote, checking out and merging are open so
 * an implementation can use the IDE's own git operations (which handle local changes and conflicts with their usual
 * dialogs).
 */
internal abstract class BranchGit(val remote: String, private val runner: GitRunner) {
    /** Fetches [branch] from the remote into its remote-tracking branch. */
    abstract suspend fun fetch(branch: String): GitStep

    /** Checks out the existing local branch [local]. */
    abstract suspend fun checkout(local: String): GitStep

    /** Creates the local branch [local] at [startPoint] and checks it out. */
    abstract suspend fun checkoutNew(local: String, startPoint: String): GitStep

    /** Merges [reference] into the current branch, never rebasing and never pushing. */
    abstract suspend fun merge(reference: String): GitStep

    /**
     * The refspec that fetches [branch] from the remote into its remote-tracking branch, whatever fetch refspec the
     * remote is configured with (a single-branch clone, say). Like git's default refspec it may move the
     * remote-tracking branch to wherever the remote's branch now is; no local branch is touched.
     */
    fun fetchRefspec(branch: String): String = "+$HEADS$branch:${remoteRef(branch)}"

    /** `remote/branch`, as git names the upstream of a branch; for comparing and showing, see [remoteRef] for resolving. */
    fun remoteBranch(branch: String): String = "$remote/$branch"

    /**
     * The full name of the remote-tracking branch of [branch]. Every step that needs its commit names it so: git takes
     * the short `remote/branch` for a tag or local branch of that name first.
     */
    fun remoteRef(branch: String): String = "$REMOTES$remote/$branch"

    /** The current local branch, or null on a detached head. */
    fun currentBranch(): String? = fullName("HEAD")?.takeIf { it.startsWith(HEADS) }?.removePrefix(HEADS)

    /** The full name of the reference [name] stands for; never shortened, which depends on what else has that name. */
    private fun fullName(name: String): String? =
        runner.run(GitVerb.REV_PARSE, listOf("--symbolic-full-name", name)).takeIf { it.success }?.output?.trim()?.takeIf { it.isNotEmpty() }

    /** The full hash [reference], a full name, points at, or null when it does not exist. */
    fun hash(reference: String): String? =
        runner.run(GitVerb.REV_PARSE, listOf("--verify", "--quiet", "$reference^{commit}")).takeIf { it.success }?.output?.trim()?.takeIf { it.isNotEmpty() }

    /** True when the local branch [local] exists. */
    fun localBranchExists(local: String): Boolean = hash(HEADS + local) != null

    /**
     * What [local] tracks, read from the branch's configuration (`branch.<local>.remote` and `branch.<local>.merge`)
     * rather than resolved, so it is known even when the remote's fetch refspec does not cover the branch.
     */
    fun tracking(local: String): Tracking {
        val upstreamRemote = config("branch.$local.remote")
        val merge = config("branch.$local.merge")
        return when {
            upstreamRemote == null && merge == null -> Tracking.None
            upstreamRemote != null && upstreamRemote != "." && merge != null && merge.startsWith(HEADS) && merge.length > HEADS.length ->
                Tracking.Remote("$upstreamRemote/${merge.removePrefix(HEADS)}")
            upstreamRemote == "." && merge != null -> Tracking.Other(merge.removePrefix(HEADS))
            else -> Tracking.Other(listOfNotNull(upstreamRemote, merge).joinToString(" "))
        }
    }

    private fun config(key: String): String? =
        runner.run(GitVerb.CONFIG, listOf("--get", key)).takeIf { it.success }?.output?.trim()?.takeIf { it.isNotEmpty() }

    /** True when [ancestor] is reachable from [descendant]. */
    fun isAncestor(ancestor: String, descendant: String): Boolean =
        runner.run(GitVerb.MERGE_BASE, listOf("--is-ancestor", ancestor, descendant)).exitCode == 0

    /**
     * Makes [local] track [branch] on the remote, writing the branch's configuration as `git branch --set-upstream-to`
     * does, but also when the remote's fetch refspec does not cover the branch (where that command refuses). Only a
     * branch that tracks nothing is changed: when it already tracks [branch] this does nothing, and when it tracks
     * anything else it fails without writing. Both keys are written or neither.
     */
    fun setUpstream(local: String, branch: String): GitStep {
        when (val current = tracking(local)) {
            Tracking.None -> Unit
            is Tracking.Remote -> return if (current.upstream == remoteBranch(branch)) GitStep.Done else GitStep.Failed(current.upstream)
            is Tracking.Other -> return GitStep.Failed(current.description)
        }
        val remoteSet = runner.run(GitVerb.CONFIG, listOf("branch.$local.remote", remote))
        if (!remoteSet.success) return remoteSet.toStep()
        val mergeSet = runner.run(GitVerb.CONFIG, listOf("branch.$local.merge", HEADS + branch))
        if (!mergeSet.success) runner.run(GitVerb.CONFIG, listOf("--unset", "branch.$local.remote"))
        return mergeSet.toStep()
    }

    /**
     * Moves the local branch [local], which is not checked out here, forward to [remoteRef]. Git refuses anything
     * that is not a fast-forward and any branch checked out in another worktree, so no commit is ever dropped.
     */
    fun fastForward(local: String, remoteRef: String): GitStep =
        runner.run(GitVerb.FETCH, listOf(".", "$remoteRef:$HEADS$local")).toStep()

    /** Adds a worktree at [path] on the existing local branch [local]. */
    fun addWorktree(path: Path, local: String): GitStep =
        runner.run(GitVerb.WORKTREE, listOf("add", path.toString(), local)).toStep()

    /** Adds a worktree at [path] on a new local branch [local] created at [startPoint]. */
    fun addWorktreeWithNewBranch(path: Path, local: String, startPoint: String): GitStep =
        runner.run(GitVerb.WORKTREE, listOf("add", "-b", local, path.toString(), startPoint)).toStep()

    /**
     * The repository's main branch on the remote, as the remote's `HEAD` names it, or null when the clone does not
     * record one.
     */
    fun remoteHead(): String? =
        fullName(remoteRef("HEAD"))?.takeIf { it.startsWith(remoteRef("")) }?.removePrefix(remoteRef(""))?.takeIf { it != "HEAD" }

    private companion object {
        const val HEADS = "refs/heads/"
        const val REMOTES = "refs/remotes/"
    }

    private fun GitOutput.toStep(): GitStep = if (success) GitStep.Done else GitStep.Failed(error.ifBlank { output })
}
