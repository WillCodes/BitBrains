package org.willcodes.bitbrains.ui.toolwindow.impl

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.ui.settings.BitbucketSettingsConfigurable
import org.willcodes.bitbrains.ui.toolwindow.NavigationNotice
import org.willcodes.bitbrains.ui.toolwindow.UiToolwindowBundle

/** Id of the notification group that tells what following a link could not open. */
internal const val LINKS_NOTIFICATION_GROUP: String = "BitBrains Links"

/** Tells the user what following a link could not do: an item that is gone, or an account that must sign in. */
internal object NavigationNotifications {
    /** The notification's text for [notice]. Plain text. */
    @Nls
    fun text(notice: NavigationNotice): String = when (notice) {
        is NavigationNotice.ItemMissing -> notice.item.message(notice.key.pr.number)
        is NavigationNotice.SignInNeeded -> UiToolwindowBundle.message("link.sign.in.needed", notice.repository.fullName)
    }

    /** Shows [notice] in [project]; a needed sign-in offers to open the accounts. */
    fun show(project: Project, notice: NavigationNotice) {
        if (project.isDisposed) return
        val notification = NotificationGroupManager.getInstance().getNotificationGroup(LINKS_NOTIFICATION_GROUP)
            .createNotification(text(notice), NotificationType.WARNING)
        if (notice is NavigationNotice.SignInNeeded) {
            notification.addAction(
                NotificationAction.createSimpleExpiring(UiToolwindowBundle.message("link.sign.in")) {
                    if (!project.isDisposed) ShowSettingsUtil.getInstance().showSettingsDialog(project, BitbucketSettingsConfigurable::class.java)
                },
            )
        }
        notification.notify(project)
    }
}
