package org.willcodes.bitbrains.git.impl

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import org.willcodes.bitbrains.git.GitIntegrationBundle
import org.willcodes.bitbrains.ui.text.OutsideText

/** The git integration's balloons. Every text is shown literally: names and git's output are never read as markup. */
internal object GitNotifications {
    const val GROUP: String = "BitBrains Git"
    const val PUSH_GROUP: String = "BitBrains Push"

    /** A notification action: its [text] and what it does. */
    class Offer(val text: String, val run: () -> Unit)

    /** Shows [text] (plain, possibly several lines) in [group], with [offers] as its actions. */
    fun show(project: Project, text: String, type: NotificationType, offers: List<Offer> = emptyList(), group: String = GROUP): Notification {
        val content = OutsideText.block(text).lines().joinToString("<br>") { OutsideText.htmlFragment(it) }
        val notification = NotificationGroupManager.getInstance().getNotificationGroup(group)
            .createNotification(GitIntegrationBundle.message("notification.title"), content, type)
        for (offer in offers) {
            notification.addAction(NotificationAction.createSimpleExpiring(offer.text) { offer.run() })
        }
        notification.notify(project)
        return notification
    }
}
