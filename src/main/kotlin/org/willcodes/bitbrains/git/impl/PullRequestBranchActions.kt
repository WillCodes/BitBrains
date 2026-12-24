package org.willcodes.bitbrains.git.impl

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.buttonName
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.git.GitIntegrationBundle
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.JComponent

/** An action on the pull request named by [GitDataKeys.REVIEW_KEY] in its context; hidden without one. */
internal abstract class ReviewKeyAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && keyOf(e) != null
        if (e.isFromActionToolbar) e.presentation.text = templatePresentation.text?.let(::buttonName)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val key = keyOf(e) ?: return
        perform(project, key)
    }

    /** The pull request the action applies to. */
    protected open fun keyOf(e: AnActionEvent): ReviewKey? = e.getData(GitDataKeys.REVIEW_KEY)

    protected abstract fun perform(project: Project, key: ReviewKey)
}

/** Checks out the pull request's source branch as a local tracking branch. */
internal class CheckoutBranchAction : ReviewKeyAction() {
    override fun perform(project: Project, key: ReviewKey) = PullRequestBranchService.getInstance(project).checkout(key)
}

/** Opens the pull request's source branch in a new worktree, in a folder the user picks. */
internal class OpenInWorktreeAction : ReviewKeyAction() {
    override fun perform(project: Project, key: ReviewKey) {
        val dialog = WorktreeDialog(project, defaultWorktreePath(project, key))
        if (!dialog.showAndGet()) return
        val path = dialog.chosenPath() ?: return
        PullRequestBranchService.getInstance(project).openInWorktree(key, path)
    }
}

/**
 * Merges the pull request's target branch into its checked-out source branch: the pull request in the context, or
 * else the newest open pull request of the current branch.
 */
internal class UpdateFromTargetAction : ReviewKeyAction() {
    /** Shown for a pull request in the context, or when the current branch's pull request is already known (no request is made). */
    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null &&
            (e.getData(GitDataKeys.REVIEW_KEY) != null || CurrentBranchPullRequests.getInstance(project).knownForProject()?.isNotEmpty() == true)
    }

    override fun keyOf(e: AnActionEvent): ReviewKey? = e.getData(GitDataKeys.REVIEW_KEY) ?: e.project?.let(::currentBranchKey)

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val key = keyOf(e)
        if (key == null) {
            GitNotifications.show(project, GitIntegrationBundle.message("outcome.no.pull.request"), NotificationType.INFORMATION)
            return
        }
        perform(project, key)
    }

    override fun perform(project: Project, key: ReviewKey) = PullRequestBranchService.getInstance(project).updateFromTarget(key)

    private fun currentBranchKey(project: Project): ReviewKey? {
        val target = project.service<RepositoryResolver>().target.value ?: return null
        val newest = CurrentBranchPullRequests.getInstance(project).knownForProject()?.let(BranchWidgetText::newestFirst)?.firstOrNull() ?: return null
        return ReviewKey(target.account, newest.id)
    }
}

/** The default worktree folder: beside the project's folder, named after it and the pull request's number. */
internal fun defaultWorktreePath(project: Project, key: ReviewKey): Path? {
    val dir = project.guessProjectDir() ?: return null
    return try {
        val projectPath = Path.of(dir.path)
        val parent = projectPath.parent ?: return null
        parent.resolve("${projectPath.fileName}-pr-${key.pr.number}")
    } catch (_: InvalidPathException) {
        null
    }
}

/** Asks for the worktree folder, prefilled with [initial]. */
internal class WorktreeDialog(project: Project, initial: Path?) : DialogWrapper(project) {
    private val folder = TextFieldWithBrowseButton().apply {
        text = initial?.toString().orEmpty()
        addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle(GitIntegrationBundle.message("worktree.dialog.title")))
    }

    init {
        title = GitIntegrationBundle.message("worktree.dialog.title")
        init()
    }

    // Public so the dialog's content can be had without its window.
    public override fun createCenterPanel(): JComponent = panel {
        row(GitIntegrationBundle.message("worktree.dialog.folder")) { cell(folder).align(AlignX.FILL).focused() }
    }

    override fun doValidate(): ValidationInfo? =
        if (chosenPath() == null) ValidationInfo(GitIntegrationBundle.message("worktree.dialog.folder.required"), folder) else null

    /** The chosen folder as an absolute path, or null when the text is not one. */
    fun chosenPath(): Path? = try {
        folder.text.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }?.takeIf { it.isAbsolute }
    } catch (_: InvalidPathException) {
        null
    }
}
