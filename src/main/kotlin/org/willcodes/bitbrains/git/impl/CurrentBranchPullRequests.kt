package org.willcodes.bitbrains.git.impl

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.text.StringUtil
import git4idea.branch.GitBranchSyncStatus
import git4idea.branch.GitBranchUtil
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.ui.branch.GitCurrentBranchPresenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.ReviewNavigator
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.git.GitIntegrationBundle
import org.willcodes.bitbrains.ui.text.inlineLabelText
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon

/**
 * The open pull requests of the current branch of the project's Bitbucket repository, for the branch widget and its
 * popup. Read through the data layer in the background and cached per branch; read again when the branch changes to
 * one not seen yet, when the project's repository or account changes (forgetting what was known), and whenever the
 * pull request list reloads (showing what was known until the new answer arrives).
 * Readers never wait and never cause a request of their own beyond the first for a branch. A project service.
 */
@Service(Service.Level.PROJECT)
internal class CurrentBranchPullRequests(private val project: Project, private val scope: CoroutineScope) {
    private val started = AtomicBoolean()

    // Before the cache, whose changes count here.
    private val answers = MutableStateFlow(0L)

    /** Counts the lookups that changed what is known, so a reader can read [pullRequests] again when it moves. */
    val changes: StateFlow<Long> = answers.asStateFlow()

    private val cache = BranchPullRequestCache(scope, ::lookup, ::presentationChanged)

    /** The open pull requests of [repository]'s current branch when known; null while unknown or not a Bitbucket branch. */
    fun pullRequests(repository: GitRepository): List<PullRequest>? {
        start()
        val key = keyOf(repository) ?: return null
        cache.request(key)
        return cache.cached(key)
    }

    /** The open pull requests of the current branch of the project's Bitbucket repository, when known. */
    fun forProject(): List<PullRequest>? = GitTargets.forProject(project)?.let { pullRequests(it.gitRepository) }

    /** Opens [pullRequest] in the pull requests tool window, from this service's scope. */
    fun open(pullRequest: PullRequest) {
        scope.launch { project.service<ReviewNavigator>().navigate(BitBrainsLink.PullRequest(pullRequest.id)) }
    }

    /** What is known about the current branch of the project's Bitbucket repository, without starting any lookup. */
    fun knownForProject(): List<PullRequest>? =
        GitTargets.forProject(project)?.let { keyOf(it.gitRepository) }?.let(cache::cached)

    private fun keyOf(repository: GitRepository): BranchKey? {
        val target = GitTargets.forGitRepository(project, repository) ?: return null
        val local = repository.currentBranchName ?: return null
        val tracked = repository.getBranchTrackInfo(local)?.remoteBranch
        // A branch that tracks a branch on another remote (a fork, say) is not the Bitbucket repository's branch.
        if (tracked != null && tracked.remote.name != target.remote.name) return null
        val upstream = tracked?.let { "${it.remote.name}/${it.nameForRemoteOperations}" }
        return BranchKey(repository.root.path, target.repository, BitbucketRemotes.branchOnRemote(local, upstream, target.remote.name))
    }

    private suspend fun lookup(key: BranchKey): List<PullRequest>? {
        val target = project.service<RepositoryResolver>().target.value?.takeIf { it.repository == key.repository } ?: return null
        if (!BranchNames.isSafe(key.branch)) return emptyList()
        val result = service<RepositoryService>().pullRequestsForBranch(
            target.account, key.repository, key.branch, setOf(PullRequestState.OPEN), sourceRepo = key.repository, limit = MAX_SHOWN,
        )
        return (result as? BitbucketResult.Success)?.value?.items
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun start() {
        if (!started.compareAndSet(false, true)) return
        project.messageBus.connect(scope).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { repository ->
            keyOf(repository)?.let(cache::request)
        })
        val target = project.service<RepositoryResolver>().target
        scope.launch {
            target.map { it?.account to it?.repository }.distinctUntilChanged().drop(1).collect { cache.clear() }
        }
        scope.launch {
            target.map { it != null }.distinctUntilChanged().flatMapLatest { resolved ->
                if (resolved) project.service<PullRequestListService>().list.filterIsInstance<LoadingState.Loaded<*>>().map { it.value }.distinctUntilChanged { a, b -> a === b }.drop(1)
                else emptyFlow()
            }.collect {
                cache.invalidateAll()
                forProject()
            }
        }
    }

    private fun presentationChanged() {
        answers.update { it + 1 }
        scope.launch(Dispatchers.EDT) {
            if (!project.isDisposed) project.messageBus.syncPublisher(GitCurrentBranchPresenter.PRESENTATION_UPDATED).presentationUpdated()
        }
    }

    companion object {
        /** The most pull requests of one branch read and shown. */
        const val MAX_SHOWN: Int = 5

        fun getInstance(project: Project): CurrentBranchPullRequests = project.service()

        /** The icon shown with a branch that has a pull request. */
        val ICON: Icon by lazy { IconLoader.getIcon("/icons/bitbrains/pullRequests.svg", CurrentBranchPullRequests::class.java) }
    }
}

/** Shows the current branch's open pull request in the branch widget: its number after the branch, details in the tooltip. */
internal class BitbucketBranchPresenter : GitCurrentBranchPresenter {
    override fun getPresentation(repository: GitRepository): GitCurrentBranchPresenter.Presentation? {
        val pullRequests = CurrentBranchPullRequests.getInstance(repository.project).pullRequests(repository) ?: return null
        val tooltip = BranchWidgetText.tooltip(pullRequests) ?: return null
        // A branch name may contain `<`; the widget's label must never read it as markup.
        val branch = inlineLabelText(StringUtil.escapeMnemonics(GitBranchUtil.getDisplayableBranchText(repository)))
        return BranchPresentation(
            CurrentBranchPullRequests.ICON,
            BranchWidgetText.widgetText(branch, pullRequests),
            tooltip,
            GitBranchSyncStatus.calcForCurrentBranch(repository),
        )
    }
}

/** The branch widget's presentation of a branch with a pull request; [description] is its tooltip, HTML. */
private class BranchPresentation(
    override val icon: Icon,
    override val text: String,
    override val description: String,
    override val syncStatus: GitBranchSyncStatus,
) : GitCurrentBranchPresenter.Presentation

/** The branch popup's entries: one per open pull request of the current branch, each opening it in the tool window. */
internal class CurrentBranchPullRequestsGroup : ActionGroup(), DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun getChildren(e: AnActionEvent?): Array<AnAction> {
        val project = e?.project ?: return EMPTY_ARRAY
        val pullRequests = CurrentBranchPullRequests.getInstance(project).forProject() ?: return EMPTY_ARRAY
        return BranchWidgetText.newestFirst(pullRequests).map { OpenPullRequestAction(it) }.toTypedArray()
    }
}

/** Opens [pullRequest] in the pull requests tool window. */
internal class OpenPullRequestAction(private val pullRequest: PullRequest) : DumbAwareAction() {
    init {
        templatePresentation.setText(BranchWidgetText.openActionText(pullRequest), false)
        templatePresentation.description = GitIntegrationBundle.message("action.open.pull.request.description")
        templatePresentation.icon = CurrentBranchPullRequests.ICON
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        openInToolWindow(project, pullRequest)
    }
}

/** Opens [pullRequest] in [project]'s pull requests tool window. */
internal fun openInToolWindow(project: Project, pullRequest: PullRequest) {
    CurrentBranchPullRequests.getInstance(project).open(pullRequest)
}
