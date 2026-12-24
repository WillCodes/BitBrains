package org.willcodes.bitbrains.ui.details.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.git.CurrentBranchState
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.comment.RepositoryPaths
import org.willcodes.bitbrains.ui.details.PullRequestDetailsDataKeys
import org.willcodes.bitbrains.ui.details.TreeMode
import org.willcodes.bitbrains.ui.details.UiDetailsBundle

/** Reads every part of the pull request shown in the details view again, bypassing the response cache. */
internal class RefreshDetailsAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val vm = e.getData(PullRequestDetailsDataKeys.VIEW_MODEL)
        e.presentation.isEnabledAndVisible = vm != null
        e.presentation.isEnabled = vm != null && !vm.refreshing.value
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(PullRequestDetailsDataKeys.VIEW_MODEL)?.refresh()
    }
}

/**
 * Marks the files selected in the changed-files tree viewed, or not viewed when all of them are, and is named after
 * what it will do; a file stays viewed until it changes.
 */
internal class ToggleFilesViewedAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        super.update(e)
        val marks = e.getData(PullRequestDetailsDataKeys.VIEWED_FILES)
        e.presentation.isVisible = marks != null
        e.presentation.text = if (isSelected(e)) UiDetailsBundle.message("action.mark.unread") else templatePresentation.text
        e.presentation.isEnabled = marks != null && marks.canMark && e.getData(PullRequestDetailsDataKeys.SELECTED_FILES).orEmpty().isNotEmpty()
    }

    override fun isSelected(e: AnActionEvent): Boolean {
        val marks = e.getData(PullRequestDetailsDataKeys.VIEWED_FILES) ?: return false
        val files = e.getData(PullRequestDetailsDataKeys.SELECTED_FILES).orEmpty()
        return files.isNotEmpty() && files.all(marks::isViewed)
    }

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        val marks = e.getData(PullRequestDetailsDataKeys.VIEWED_FILES) ?: return
        marks.setViewed(e.getData(PullRequestDetailsDataKeys.SELECTED_FILES).orEmpty(), state)
    }
}

/**
 * Opens the files selected in the changed-files tree in the editor, as the project has them checked out, like "Jump to
 * Source" in the Git tool window. Enabled when at least one of them is in the project's copy of the pull request's
 * repository; a file the pull request removes opens when the checkout still has it.
 */
internal class JumpToSourceAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun targets(e: AnActionEvent): List<VirtualFile> {
        val project = e.project ?: return emptyList()
        val key = e.getData(GitDataKeys.REVIEW_KEY) ?: return emptyList()
        val files = e.getData(PullRequestDetailsDataKeys.SELECTED_FILES).orEmpty()
        if (files.isEmpty()) return emptyList()
        return ChangedFileSources.localFiles(ChangedFileSources.root(project, key), files)
    }

    override fun update(e: AnActionEvent) {
        val inTree = e.getData(PullRequestDetailsDataKeys.SELECTED_FILES) != null
        e.presentation.isVisible = inTree
        e.presentation.isEnabled = inTree && targets(e).isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val files = targets(e)
        // The last one opened has the focus, so the first selected file is opened last.
        files.asReversed().forEachIndexed { index, file -> OpenFileDescriptor(project, file).navigate(index == files.lastIndex) }
    }
}

/** Where the files of a pull request are in the project's own checkout of its repository. */
internal object ChangedFileSources {
    /**
     * The git root of [key]'s repository in [project]: the root of the project's Bitbucket repository when that is the
     * pull request's repository, else null.
     */
    fun root(project: Project, key: ReviewKey): VirtualFile? {
        val target = project.service<RepositoryResolver>().target.value ?: return null
        if (target.remote.repository != key.pr.repo) return null
        val path = CurrentBranchState.getInstance(project).state.value?.rootPath ?: return null
        return LocalFileSystem.getInstance().findFileByPath(path)
    }

    /**
     * The files of [files] that exist under [root], in the same order: each at its new path, or at its old path for a
     * file the pull request removes (as the Git tool window does), when the checkout has it there. A path that leads
     * outside [root] opens nothing.
     */
    fun localFiles(root: VirtualFile?, files: List<ChangedFile>): List<VirtualFile> {
        if (root == null) return emptyList()
        return files.mapNotNull { file ->
            val path = (file.newPath ?: file.oldPath)?.trimStart('/')?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            RepositoryPaths.fileIn(root, path)
        }.distinct()
    }
}

/** Switches the changed-files tree between a flat list and files grouped by directory, for every pull request of the project. */
internal class GroupByDirectoryAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = e.getData(PullRequestDetailsDataKeys.VIEW_MODEL) != null
    }

    override fun isSelected(e: AnActionEvent): Boolean =
        e.getData(PullRequestDetailsDataKeys.VIEW_MODEL)?.treeMode?.value == TreeMode.GROUPED_BY_DIRECTORY

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        e.getData(PullRequestDetailsDataKeys.VIEW_MODEL)?.setTreeMode(if (state) TreeMode.GROUPED_BY_DIRECTORY else TreeMode.FLAT)
    }
}
