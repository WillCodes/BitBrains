package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.model.CommitHashes

/** Asks git, through the IDE's git integration, whether one commit is an ancestor of another; off the UI thread. */
internal class GitCommitAncestry(private val project: Project) : CommitAncestry {
    override suspend fun isAncestor(rootPath: String, ancestor: String, descendant: String): Boolean? {
        // Only commit hashes reach git: nothing that could be read as an option.
        if (!CommitHashes.isValid(ancestor) || !CommitHashes.isValid(descendant)) return null
        return withContext(Dispatchers.IO) {
            val root = LocalFileSystem.getInstance().findFileByPath(rootPath) ?: return@withContext null
            val handler = GitLineHandler(project, root, GitCommand.MERGE_BASE)
            handler.setSilent(true)
            handler.addParameters("--is-ancestor", ancestor, descendant)
            when (Git.getInstance().runCommand(handler).exitCode) {
                0 -> true
                1 -> false
                else -> null
            }
        }
    }
}
