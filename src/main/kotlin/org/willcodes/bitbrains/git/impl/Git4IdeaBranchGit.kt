package org.willcodes.bitbrains.git.impl

import com.intellij.openapi.application.EDT
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import git4idea.GitStandardRemoteBranch
import git4idea.branch.GitBrancher
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.repo.GitRemote
import git4idea.repo.GitRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * [BranchGit] on the IDE's git integration: commands run through its command runner (its git executable, its
 * environment), fetching through its fetch with its authentication, and checking out and merging through its own
 * operations, which handle local changes and conflicts with their usual dialogs and report their own failures.
 */
internal class Git4IdeaBranchGit(
    private val project: Project,
    private val repository: GitRepository,
    private val gitRemote: GitRemote,
) : BranchGit(gitRemote.name, runner(project, repository)) {
    override suspend fun fetch(branch: String): GitStep {
        val result = coroutineToIndicator { Git.getInstance().fetch(repository, gitRemote, emptyList(), fetchRefspec(branch)) }
        return if (result.success()) GitStep.Done else GitStep.Failed(result.errorOutputAsJoinedString.ifBlank { result.outputAsJoinedString })
    }

    override suspend fun checkout(local: String): GitStep {
        afterBrancher { brancher, done -> brancher.checkout(local, false, listOf(repository), done) }
        return if (withContext(Dispatchers.IO) { currentBranch() } == local) GitStep.Done else GitStep.Reported
    }

    override suspend fun checkoutNew(local: String, startPoint: String): GitStep {
        afterBrancher { brancher, done -> brancher.checkoutNewBranchStartingFrom(local, startPoint, listOf(repository), done) }
        return if (withContext(Dispatchers.IO) { currentBranch() } == local) GitStep.Done else GitStep.Reported
    }

    /** Starts the IDE's merge, which runs in its own background task and reports its own result. */
    override suspend fun merge(reference: String): GitStep {
        val branch = reference.removePrefix(remoteRef(""))
        withContext(Dispatchers.EDT) {
            GitBrancher.getInstance(project).merge(GitStandardRemoteBranch(gitRemote, branch), GitBrancher.DeleteOnMergeOption.NOTHING, listOf(repository))
        }
        return GitStep.Done
    }

    /** Starts a branch operation on the UI thread and waits until it has finished (its callback has run). */
    private suspend fun afterBrancher(start: (GitBrancher, Runnable) -> Unit) {
        withContext(Dispatchers.EDT) {
            suspendCancellableCoroutine { continuation ->
                start(GitBrancher.getInstance(project), Runnable { if (continuation.isActive) continuation.resume(Unit) })
            }
        }
    }

    private companion object {
        fun runner(project: Project, repository: GitRepository) = GitRunner { verb, arguments ->
            val handler = GitLineHandler(project, repository.root, command(verb))
            handler.setSilent(true)
            handler.addParameters(arguments)
            val result = Git.getInstance().runCommand(handler)
            GitOutput(result.exitCode, result.outputAsJoinedString, result.errorOutputAsJoinedString)
        }

        fun command(verb: GitVerb): GitCommand = when (verb) {
            GitVerb.REV_PARSE -> GitCommand.REV_PARSE
            GitVerb.CONFIG -> GitCommand.CONFIG
            GitVerb.MERGE_BASE -> GitCommand.MERGE_BASE
            GitVerb.FETCH -> GitCommand.FETCH
            GitVerb.WORKTREE -> GitCommand.WORKTREE
        }
    }
}
