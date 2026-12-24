package org.willcodes.bitbrains.ui.create.impl

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.ServerRemoteUrls
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.model.BitbucketRemote
import org.willcodes.bitbrains.core.model.Branch
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.ui.create.LocalBranch
import org.willcodes.bitbrains.ui.create.LocalBranchSource
import org.willcodes.bitbrains.ui.create.LocalBranches
import javax.swing.JComponent
import kotlin.time.Duration.Companion.milliseconds

/**
 * The local branches of the project's git repository that has [remote]: the remote of that name whose address points
 * at the same repository on [server], which may also be over ssh on one of [sshHosts]. Reads git's own state only (no
 * fetch); pushing goes through the IDE's push dialog, opened from [component] so the dialog belongs to the create
 * view's window.
 */
internal class GitLocalBranchSource(
    private val project: Project,
    private val remote: BitbucketRemote,
    private val component: () -> JComponent?,
    private val server: ServerAddress = ServerAddress.Cloud,
    private val sshHosts: List<SshHost> = emptyList(),
) : LocalBranchSource {
    override suspend fun read(): LocalBranches? = withContext(Dispatchers.IO) {
        val repository = repository() ?: return@withContext null
        val gitRemote = repository.remotes.firstOrNull { it.name == remote.remoteName } ?: return@withContext null
        val branches = repository.branches
        val current = repository.currentBranchName
        val locals = branches.localBranches.map { localBranch ->
            val tracked = repository.getBranchTrackInfo(localBranch.name)?.takeIf { it.remote == gitRemote }?.remoteBranch
            val remoteName = tracked?.nameForRemoteOperations ?: localBranch.name
            val remoteRef = tracked ?: branches.remoteBranches.firstOrNull { it.remote == gitRemote && it.nameForRemoteOperations == localBranch.name }
            val head = branches.getHash(localBranch)?.asString()
            val remoteHead = remoteRef?.let { branches.getHash(it)?.asString() }
            LocalBranch(
                name = localBranch.name,
                remoteName = remoteName,
                onRemote = remoteRef != null,
                headHash = head,
                remoteHash = remoteHead,
                // Asked of git for the checked-out branch only: it is the only one the push dialog would push.
                ahead = if (localBranch.name == current && head != null && remoteHead != null && head != remoteHead) isAncestor(repository, remoteHead, head) else null,
            )
        }
        val onRemote = branches.remoteBranches
            .filter { it.remote == gitRemote && it.nameForRemoteOperations != "HEAD" }
            .map { Branch(it.nameForRemoteOperations, branches.getHash(it)?.asString()) }
        LocalBranches(current, locals.sortedBy { it.name }, onRemote.sortedBy { it.name }, repository.root.path)
    }

    /** Changes of this repository only, once for a burst of events (a commit or fetch sends several), and once at first. */
    @OptIn(FlowPreview::class)
    override val changes: Flow<Unit> = callbackFlow {
        val connection = project.messageBus.connect()
        connection.subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { changed -> if (isTheRepository(changed)) trySend(Unit) })
        // What changed before now was told to nobody.
        trySend(Unit)
        awaitClose { connection.disconnect() }
    }.debounce(CHANGE_QUIET_TIME)

    override fun offerPush(branch: LocalBranch) {
        ApplicationManager.getApplication().invokeLater {
            val action = ActionManager.getInstance().getAction(PUSH_ACTION_ID) ?: return@invokeLater
            ActionManager.getInstance().tryToExecute(action, null, component(), ActionPlaces.UNKNOWN, true)
        }
    }

    private fun isTheRepository(repository: GitRepository): Boolean =
        repository.remotes.any { isTheRemote(it.name, it.urls, remote, server, sshHosts) }

    private fun repository(): GitRepository? = GitRepositoryManager.getInstance(project).repositories.firstOrNull(::isTheRepository)

    /** True when [ancestor] is an ancestor of [descendant]; null when git could not say. */
    private fun isAncestor(repository: GitRepository, ancestor: String, descendant: String): Boolean? {
        val handler = GitLineHandler(project, repository.root, GitCommand.MERGE_BASE).apply {
            addParameters("--is-ancestor", ancestor, descendant)
            setSilent(true)
        }
        return when (Git.getInstance().runCommand(handler).exitCode) {
            0 -> true
            1 -> false
            else -> null
        }
    }

    companion object {
        /**
         * True when the git remote [name] with [urls] is [remote]: that name, pointing at that repository on [server] or, over
         * ssh, on one of [sshHosts].
         */
        internal fun isTheRemote(name: String, urls: List<String>, remote: BitbucketRemote, server: ServerAddress, sshHosts: Collection<SshHost> = emptyList()): Boolean =
            name == remote.remoteName && urls.any { ServerRemoteUrls.repositoryOn(it, server, sshHosts) == remote.repository }

        /** The IDE's push action, which shows what would be pushed and pushes only once the user confirms. */
        private const val PUSH_ACTION_ID = "Vcs.Push"

        /** Git changes closer together than this are read once. */
        private val CHANGE_QUIET_TIME = 500.milliseconds
    }
}
