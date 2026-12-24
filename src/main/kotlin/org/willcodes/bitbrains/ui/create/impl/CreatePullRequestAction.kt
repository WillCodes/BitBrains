package org.willcodes.bitbrains.ui.create.impl

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.model.buttonName
import org.willcodes.bitbrains.ui.create.UiCreateBundle

/**
 * Opens the create view, as a tab of the pull requests tool window, for the project's Bitbucket repository and account.
 * Shown wherever the project has a Bitbucket remote; enabled once an account is resolved for it.
 */
internal class CreatePullRequestAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val target = project?.service<RepositoryResolver>()?.target?.value
        e.presentation.isEnabledAndVisible = target != null
        if (e.isFromActionToolbar) e.presentation.text = templatePresentation.text?.let(::buttonName)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val target = project.service<RepositoryResolver>().target.value ?: return
        if (CreatePullRequestTabs.getInstance(project).open(target)) return
        // The pull requests tool window shows no list for the repository yet (its account is still being read).
        NotificationGroupManager.getInstance().getNotificationGroup(CreatePullRequestTabs.NOTIFICATION_GROUP)
            .createNotification(UiCreateBundle.message("notification.create.unavailable"), NotificationType.WARNING)
            .notify(project)
    }
}
