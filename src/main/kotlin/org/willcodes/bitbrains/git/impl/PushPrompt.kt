package org.willcodes.bitbrains.git.impl

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import git4idea.push.GitPushListener
import git4idea.push.GitPushRepoResult
import git4idea.repo.GitRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.account.ServerRemoteUrls
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.git.GitActionIds
import org.willcodes.bitbrains.git.GitIntegrationBundle

private val LOG = logger<PushPromptService>()

/** Hears every finished push of the project's git repositories and hands successful branch pushes on, to [ReadAfterPush] whatever is set. */
internal class PushPromptListener(private val project: Project) : GitPushListener {
    override fun onCompleted(repository: GitRepository, pushResult: GitPushRepoResult) {
        if (pushResult.type !in PUSHED) return
        val remote = pushResult.targetRemote
        val prefix = "refs/remotes/$remote/"
        val target = pushResult.targetBranch
        if (!target.startsWith(prefix) || target.length == prefix.length) return
        val branch = target.removePrefix(prefix)
        project.service<ReadAfterPush>().pushed(branch)
        PushPromptService.getInstance(project).pushed(repository, remote, branch)
    }

    private companion object {
        val PUSHED = setOf(GitPushRepoResult.Type.SUCCESS, GitPushRepoResult.Type.NEW_BRANCH, GitPushRepoResult.Type.FORCED)
    }
}

/**
 * After a push to the project's Bitbucket repository, offers to view the branch's open pull request or to create one
 * (through the create action, when it is registered). Not for other remotes, the main branch, a head already offered,
 * or with the setting off. A project service.
 */
@Service(Service.Level.PROJECT)
internal class PushPromptService(private val project: Project, private val scope: CoroutineScope) {
    private val rules = PushPromptRules()

    /** Considers a successful push of [branch] (its name on [remoteName]) from [repository]; returns at once. */
    fun pushed(repository: GitRepository, remoteName: String, branch: String) {
        scope.launch(Dispatchers.IO) {
            val remote = repository.remotes.firstOrNull { it.name == remoteName } ?: return@launch
            val projectTarget = project.service<RepositoryResolver>().target.value
            val git = Git4IdeaBranchGit(project, repository, remote)
            val push = PushedBranch(
                remoteRepository = projectTarget?.let { target -> service<AccountRegistry>().find(target.account)?.server }
                    ?.let { RootRemote(repository.root.path, remote.name, remote.urls).repositoryOn(it, ServerRemoteUrls.sshHostsOf(it, service<AccountRegistry>().accounts.value)) },
                projectRepository = projectTarget?.repository,
                branch = branch,
                mainBranch = git.remoteHead(),
                head = if (BranchNames.isSafe(branch)) git.hash("refs/remotes/$remoteName/$branch") else null,
            )
            val skip = rules.skip(push, GitIntegrationSettings.getInstance().pushPrompt)
            if (skip != null || projectTarget == null) {
                LOG.debug("No prompt after push: $skip")
                return@launch
            }
            val result = service<RepositoryService>().pullRequestsForBranch(
                projectTarget.account, projectTarget.repository, branch, setOf(PullRequestState.OPEN), sourceRepo = projectTarget.repository,
            )
            val open = when (result) {
                is BitbucketResult.Success -> result.value.items
                is BitbucketResult.Failure -> return@launch.also { LOG.debug("No prompt after push: pull requests could not be read") }
            }
            val create = createAction()
            when (val offer = rules.offer(push, open, canCreate = create != null)) {
                is PushOffer.View -> GitNotifications.show(
                    project,
                    GitIntegrationBundle.message("push.view", branch, BranchWidgetText.number(offer.pullRequest), BranchWidgetText.shortTitle(offer.pullRequest.title)),
                    NotificationType.INFORMATION,
                    listOf(
                        GitNotifications.Offer(GitIntegrationBundle.message("action.view.pull.request", BranchWidgetText.number(offer.pullRequest))) {
                            openInToolWindow(project, offer.pullRequest)
                        },
                        dontShowAgain(),
                    ),
                    GitNotifications.PUSH_GROUP,
                )
                is PushOffer.Create -> GitNotifications.show(
                    project,
                    GitIntegrationBundle.message("push.create", branch),
                    NotificationType.INFORMATION,
                    listOf(GitNotifications.Offer(GitIntegrationBundle.message("action.create.pull.request")) { invokeCreate() }, dontShowAgain()),
                    GitNotifications.PUSH_GROUP,
                )
                null -> Unit
            }
        }
    }

    private fun dontShowAgain() = GitNotifications.Offer(GitIntegrationBundle.message("action.dont.show.again")) {
        GitIntegrationSettings.getInstance().pushPrompt = false
    }

    private fun createAction(): AnAction? = ActionManager.getInstance().getAction(GitActionIds.CREATE_PULL_REQUEST)

    /** Runs the create action when its own update enables it; otherwise says that creating is not possible now. */
    private fun invokeCreate() {
        val action = createAction()
        if (action != null) {
            val event = AnActionEvent.createEvent(
                action, SimpleDataContext.getProjectContext(project), action.templatePresentation.clone(), ActionPlaces.NOTIFICATION, ActionUiKind.NONE, null,
            )
            ActionUtil.updateAction(action, event)
            if (event.presentation.isEnabled) {
                ActionUtil.performAction(action, event)
                return
            }
        }
        GitNotifications.show(project, GitIntegrationBundle.message("push.create.unavailable"), NotificationType.INFORMATION, group = GitNotifications.PUSH_GROUP)
    }

    companion object {
        fun getInstance(project: Project): PushPromptService = project.service()
    }
}
