package org.willcodes.bitbrains.git.impl

import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import git4idea.actions.GitInit
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import org.willcodes.bitbrains.git.GitIntegrationBundle

/**
 * [ShareGit] on the IDE's git integration, for the folder [folder] of [project]: commands run through its command
 * runner, and the push through its push, which asks for HTTPS credentials itself when the remote wants them.
 */
internal class Git4IdeaShareGit(private val project: Project, private val folderFile: VirtualFile) : ShareGit {
    override val folder: Path = folderFile.toNioPath()

    /** The accepted repository root; null until [root] found one or [init] made the folder one. */
    @Volatile private var acceptedRoot: VirtualFile? = null

    /** The repository the IDE maps for the folder, if any. */
    private fun repository(): GitRepository? = GitRepositoryManager.getInstance(project).getRepositoryForFileQuick(folderFile)

    /** The IDE's repository for the folder when its root is the accepted root; null otherwise. */
    private fun acceptedRepository(): GitRepository? = repository()?.takeIf { ShareRoots.isAcceptedRoot(it.root.toNioPath(), acceptedRoot?.toNioPath()) }

    override suspend fun root(): Path? = withContext(Dispatchers.IO) {
        val mapped = repository()?.root
        val topLevel = if (mapped == null) runIn(folderFile, GitCommand.REV_PARSE, "--show-toplevel").takeIf { it.success }?.output?.trim()?.takeIf { it.isNotEmpty() } else null
        val accepted = ShareRoots.accepted(folder, topLevel?.let { Path.of(it) }, mapped?.toNioPath())
        acceptedRoot = when {
            accepted == null -> null
            mapped != null -> mapped
            else -> folderFile
        }
        accepted
    }

    override suspend fun init(): GitStep = withContext(Dispatchers.IO) {
        val result = Git.getInstance().init(project, folderFile)
        if (!result.success()) return@withContext GitStep.Failed(result.errorOutputAsJoinedString.ifBlank { result.outputAsJoinedString })
        acceptedRoot = folderFile
        GitInit.refreshAndConfigureVcsMappings(project, folderFile, folderFile.path)
        GitStep.Done
    }

    override suspend fun remoteNames(): Set<String>? = withContext(Dispatchers.IO) {
        val listed = run(GitCommand.REMOTE)
        if (listed.success) listed.output.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet() else null
    }

    override suspend fun remoteUrl(name: String): String? = withContext(Dispatchers.IO) {
        run(GitCommand.REMOTE, "get-url", name).takeIf { it.success }?.output?.trim()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun addRemote(name: String, url: String): GitStep = changeRemote(url, "add", name)

    override suspend fun setRemoteUrl(name: String, url: String): GitStep = changeRemote(url, "set-url", name)

    private suspend fun changeRemote(url: String, action: String, name: String): GitStep = withContext(Dispatchers.IO) {
        if (!CloneUrls.isSafeForGit(url)) return@withContext GitStep.Failed(GitIntegrationBundle.message("git.address.refused"))
        val changed = run(GitCommand.REMOTE, action, name, url)
        acceptedRepository()?.update()
        if (changed.success) GitStep.Done else GitStep.Failed(changed.error.ifBlank { changed.output })
    }

    override suspend fun head(): GitHead = withContext(Dispatchers.IO) {
        // Without a commit HEAD can only name a branch still to be born; with one, it names a branch or, detached, just HEAD.
        if (!run(GitCommand.REV_PARSE, "--verify", "--quiet", "HEAD^{commit}").success) return@withContext GitHead.NoCommits
        val branch = run(GitCommand.REV_PARSE, "--abbrev-ref", "HEAD").output.trim()
        if (branch.isEmpty() || branch == "HEAD") GitHead.Detached else GitHead.OnBranch(branch)
    }

    override suspend fun push(remote: String, branch: String): GitStep {
        val at = acceptedRoot ?: return GitStep.Failed("")
        // The IDE's repository only when it is the accepted root itself; otherwise the handler at the accepted root.
        val repository = withContext(Dispatchers.IO) { acceptedRepository()?.also { it.update() } }
        val url = repository?.remotes?.firstOrNull { it.name == remote }?.firstUrl
            ?: withContext(Dispatchers.IO) { run(GitCommand.REMOTE, "get-url", remote).output.trim() }
        // A plain refspec, without '+': git refuses anything that is not a fast-forward.
        val spec = "refs/heads/$branch:refs/heads/$branch"
        // The push blocks its thread while git runs: an I/O thread, not one of the few computation threads.
        val result = withContext(Dispatchers.IO) { coroutineToIndicator {
            if (repository != null) {
                Git.getInstance().push(repository, remote, url, spec, true)
            } else {
                // A repository the IDE does not track yet: the same push, through a handler given the URL so the
                // IDE's credential handling still answers git.
                val handler = GitLineHandler(project, at, GitCommand.PUSH)
                handler.setUrl(url)
                handler.addParameters("--set-upstream", remote, spec)
                Git.getInstance().runCommand(handler)
            }
        } }
        repository?.update()
        return if (result.success()) GitStep.Done else GitStep.Failed(result.errorOutputAsJoinedString.ifBlank { result.outputAsJoinedString })
    }

    /** Runs a command in the accepted root; refused without running anything while there is none. */
    private fun run(command: GitCommand, vararg arguments: String): GitOutput {
        val at = acceptedRoot ?: return GitOutput(NO_ROOT, "", "")
        return runIn(at, command, *arguments)
    }

    private fun runIn(at: VirtualFile, command: GitCommand, vararg arguments: String): GitOutput {
        val handler = GitLineHandler(project, at, command)
        handler.setSilent(true)
        handler.addParameters(*arguments)
        val result = Git.getInstance().runCommand(handler)
        return GitOutput(result.exitCode, result.outputAsJoinedString, result.errorOutputAsJoinedString)
    }

    private companion object {
        /** The exit code reported for a command that was not run because there is no accepted root. */
        const val NO_ROOT = -1
    }
}
