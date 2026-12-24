package org.willcodes.bitbrains.git.impl

import com.intellij.ide.impl.ProjectUtil
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.git.GitIntegrationBundle
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private val LOG = logger<PullRequestBranchService>()

/**
 * Runs the pull request branch operations of a project: each reads the pull request through the data layer, does the
 * git work off the UI thread under a cancellable background progress, and tells the user how it ended.
 */
@Service(Service.Level.PROJECT)
internal class PullRequestBranchService(private val project: Project, private val scope: CoroutineScope) {
    /** Checks out the source branch of [key] as a local tracking branch. */
    fun checkout(key: ReviewKey) = launch(GitIntegrationBundle.message("progress.checkout")) {
        val (pullRequest, git) = prepare(key) ?: return@launch
        report(key, withContext(Dispatchers.IO) { PullRequestBranchFlow(git).checkout(pullRequest.source.branch) })
    }

    /** Merges the remote source branch of [key] into the checked-out branch. */
    fun updateBranch(key: ReviewKey) = launch(GitIntegrationBundle.message("progress.update.branch")) {
        val (pullRequest, git) = prepare(key) ?: return@launch
        report(key, withContext(Dispatchers.IO) { PullRequestBranchFlow(git).updateCurrent(pullRequest.source.branch) })
    }

    /** Merges the target branch of [key] into its checked-out source branch. */
    fun updateFromTarget(key: ReviewKey) = launch(GitIntegrationBundle.message("progress.update.target")) {
        val (pullRequest, git) = prepare(key) ?: return@launch
        report(key, withContext(Dispatchers.IO) { PullRequestBranchFlow(git).updateFromTarget(pullRequest.source.branch, pullRequest.destination.branch) })
    }

    /** Adds a worktree for the source branch of [key] at [path], then offers to open it. */
    fun openInWorktree(key: ReviewKey, path: Path) = launch(GitIntegrationBundle.message("progress.worktree")) {
        val (pullRequest, git) = prepare(key) ?: return@launch
        report(key, withContext(Dispatchers.IO) { PullRequestBranchFlow(git).openInWorktree(pullRequest.source.branch, path) })
    }

    /** The pull request of [key], read through the data layer; null (after telling the user) when it cannot be read. */
    suspend fun pullRequest(key: ReviewKey): PullRequest? {
        val state = withTimeoutOrNull(READ_TIMEOUT) {
            project.service<PullRequestSessions>().withSession(key) { session -> session.details.first { it !is LoadingState.Loading } }
        }
        return when (state) {
            is LoadingState.Loaded -> state.value
            is LoadingState.Failed -> null.also { tell(GitIntegrationBundle.message("outcome.pull.request.failed", ErrorText.message(state.error)), NotificationType.ERROR) }
            else -> null.also { tell(GitIntegrationBundle.message("outcome.pull.request.failed", GitIntegrationBundle.message("outcome.timed.out")), NotificationType.ERROR) }
        }
    }

    private fun launch(title: String, body: suspend CoroutineScope.() -> Unit) {
        scope.launch {
            withBackgroundProgress(project, title, true) { body() }
        }
    }

    private suspend fun prepare(key: ReviewKey): Pair<PullRequest, Git4IdeaBranchGit>? {
        val pullRequest = pullRequest(key) ?: return null
        if (pullRequest.isFromFork) {
            tell(GitIntegrationBundle.message("outcome.fork"), NotificationType.WARNING)
            return null
        }
        val target = GitTargets.forRepository(project, key.account, key.repo)
        if (target == null) {
            tell(GitIntegrationBundle.message("outcome.no.repository", key.repo.fullName), NotificationType.WARNING)
            return null
        }
        return pullRequest to Git4IdeaBranchGit(project, target.gitRepository, target.remote)
    }

    private fun report(key: ReviewKey, outcome: BranchOutcome) {
        val update = GitNotifications.Offer(GitIntegrationBundle.message("action.update")) { updateBranch(key) }
        when (outcome) {
            BranchOutcome.UnsafeName -> tell(GitIntegrationBundle.message("outcome.unsafe.name"), NotificationType.ERROR)
            BranchOutcome.Reported -> Unit
            is BranchOutcome.Failed -> tell(GitIntegrationBundle.message("outcome.failed", GitOutputText.redact(outcome.output).trim()), NotificationType.ERROR)
            is BranchOutcome.RemoteBranchMissing -> tell(GitIntegrationBundle.message("outcome.remote.branch.missing", outcome.branch), NotificationType.WARNING)
            is BranchOutcome.UnrelatedLocalBranch -> tell(GitIntegrationBundle.message("outcome.unrelated.local", outcome.local), NotificationType.WARNING)
            is BranchOutcome.TracksOtherBranch -> tell(GitIntegrationBundle.message("outcome.tracks.other", outcome.local, outcome.upstream), NotificationType.WARNING)
            is BranchOutcome.AlreadyOnBranch ->
                if (outcome.upToDate) tell(GitIntegrationBundle.message("outcome.already.on.branch.current", outcome.local), NotificationType.INFORMATION)
                else tell(GitIntegrationBundle.message("outcome.already.on.branch.behind", outcome.local), NotificationType.INFORMATION, listOf(update))
            is BranchOutcome.CheckedOut -> {
                val text = when {
                    outcome.notUpdated -> GitIntegrationBundle.message("outcome.checked.out.not.updated", outcome.local)
                    outcome.created -> GitIntegrationBundle.message("outcome.checked.out.created", outcome.local)
                    outcome.updated -> GitIntegrationBundle.message("outcome.checked.out.updated", outcome.local)
                    else -> GitIntegrationBundle.message("outcome.checked.out", outcome.local)
                }
                val type = if (outcome.notUpdated) NotificationType.WARNING else NotificationType.INFORMATION
                tell(withUpstream(text, outcome.local, outcome.upstream), type, if (outcome.notUpdated) listOf(update) else emptyList())
            }
            is BranchOutcome.WorktreeAdded -> {
                val key = if (outcome.notUpdated) "outcome.worktree.not.updated" else "outcome.worktree.added"
                val open = GitNotifications.Offer(GitIntegrationBundle.message("action.open.worktree")) { openProject(outcome.path) }
                tell(withUpstream(GitIntegrationBundle.message(key, outcome.local, outcome.path.toString()), outcome.local, outcome.upstream), NotificationType.INFORMATION, listOf(open))
            }
            is BranchOutcome.FolderNotEmpty -> tell(GitIntegrationBundle.message("outcome.folder.not.empty", outcome.path.toString()), NotificationType.WARNING)
            is BranchOutcome.NotOnBranch -> {
                val checkout = GitNotifications.Offer(GitIntegrationBundle.message("action.check.out")) { checkout(key) }
                val text = outcome.current?.let { GitIntegrationBundle.message("outcome.not.on.branch", outcome.branch, it) }
                    ?: GitIntegrationBundle.message("outcome.not.on.branch.detached", outcome.branch)
                tell(text, NotificationType.WARNING, listOf(checkout))
            }
            // A merge that ran is reported by the IDE's own merge, which also handles its conflicts.
            is BranchOutcome.Merged ->
                if (outcome.alreadyMerged) tell(GitIntegrationBundle.message("outcome.already.merged", outcome.local, outcome.reference), NotificationType.INFORMATION)
        }
        LOG.debug("Pull request branch operation ended: ${outcome::class.simpleName}")
    }

    /** [text] followed by the sentence saying that [local] now tracks [upstream], when it was given one. */
    private fun withUpstream(text: String, local: String, upstream: String?): String =
        if (upstream == null) text else text + "\n" + GitIntegrationBundle.message("outcome.upstream.set", local, upstream)

    private fun openProject(path: Path) {
        scope.launch { ProjectUtil.openOrImportAsync(path) }
    }

    private fun tell(text: String, type: NotificationType, offers: List<GitNotifications.Offer> = emptyList()) {
        GitNotifications.show(project, text, type, offers)
    }

    companion object {
        private val READ_TIMEOUT = 60.seconds

        fun getInstance(project: Project): PullRequestBranchService = project.service()
    }
}
