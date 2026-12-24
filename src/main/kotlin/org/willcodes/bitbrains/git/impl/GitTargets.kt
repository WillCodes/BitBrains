package org.willcodes.bitbrains.git.impl

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import git4idea.repo.GitRemote
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.account.ServerRemoteUrls
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.RepoRef

/** A Bitbucket repository as git sees it in this project: the git root and the remote that point at it. */
internal class GitTarget(val account: AccountId, val repository: RepoRef, val gitRepository: GitRepository, val remote: GitRemote)

/** Finds the git root and remote of the project's Bitbucket repositories. Cheap: reads what git has already loaded. */
internal object GitTargets {
    /** The project's own Bitbucket repository and account, as resolved from its remotes; null when there is none. */
    fun forProject(project: Project): GitTarget? {
        val target = project.service<RepositoryResolver>().target.value ?: return null
        return locate(project, target.account, target.repository, target.remote.remoteName)
    }

    /** Where [repository] lives in [project], read through [account]; null when no remote points at it. */
    fun forRepository(project: Project, account: AccountId, repository: RepoRef): GitTarget? {
        val preferred = project.service<RepositoryResolver>().target.value?.takeIf { it.repository == repository }?.remote?.remoteName
        return locate(project, account, repository, preferred)
    }

    /** The project's Bitbucket repository when [gitRepository] is where it lives, else null. */
    fun forGitRepository(project: Project, gitRepository: GitRepository): GitTarget? =
        forProject(project)?.takeIf { it.gitRepository == gitRepository }

    private fun locate(project: Project, account: AccountId, repository: RepoRef, preferredRemote: String?): GitTarget? {
        val registry = service<AccountRegistry>()
        val server = registry.find(account)?.server ?: return null
        val repositories = GitRepositoryManager.getInstance(project).repositories
        val remotes = repositories.flatMap { repo -> repo.remotes.map { RootRemote(repo.root.path, it.name, it.urls) } }
        val found = BitbucketRemotes.locate(remotes, repository, server, preferredRemote, ServerRemoteUrls.sshHostsOf(server, registry.accounts.value)) ?: return null
        val gitRepository = repositories.firstOrNull { it.root.path == found.root } ?: return null
        val remote = gitRepository.remotes.firstOrNull { it.name == found.name } ?: return null
        return GitTarget(account, repository, gitRepository, remote)
    }
}
