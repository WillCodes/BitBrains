package org.willcodes.bitbrains.ui.review

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.SessionHolder
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.data.usable
import org.willcodes.bitbrains.core.drafts.DraftPublisher
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.links.ReviewNavigator
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.review.impl.DraftTriagePanel
import org.willcodes.bitbrains.ui.review.impl.DraftTriageViewModelImpl
import org.willcodes.bitbrains.ui.review.impl.SessionCodeReader
import org.willcodes.bitbrains.ui.tasks.TaskWritings
import org.willcodes.bitbrains.ui.toolwindow.ContributedTab
import org.willcodes.bitbrains.ui.toolwindow.ContributedTabViewModel
import org.willcodes.bitbrains.ui.toolwindow.ToolWindowTabs
import javax.swing.JComponent

/** The kind of a draft triage tab in the pull requests tool window; the pull request's number follows it. */
internal const val TRIAGE_TAB_KIND: String = "draft-triage"

/** The notification group the review component reports through. */
internal const val REVIEW_NOTIFICATION_GROUP: String = "BitBrains Review"

/**
 * Opens the triage view of a pull request's drafts as a tab of the pull requests tool window, one tab per pull
 * request: opening it again selects the open tab. The view follows the pull request's session (a newer one after
 * signing in again) and its drafts as long as the tab is open. A project service.
 */
@Service(Service.Level.PROJECT)
internal class DraftTriageTabs(private val project: Project) {
    /**
     * Opens (or selects) the triage of [key]'s drafts. When the tool window shows no list for its repository, says so
     * in a notification and returns false. On the UI thread.
     */
    fun open(key: ReviewKey): Boolean {
        val tab = ContributedTab("$TRIAGE_TAB_KIND-${key.pr.number}", key.account, key.pr.repo)
        val view = ContributedTabViewModel(
            tab,
            UiReviewBundle.message("triage.tab.name", key.pr.number),
            UiReviewBundle.message("triage.tab.description", key.pr.number),
        ) { scope -> content(key, scope) }
        if (ToolWindowTabs.getInstance(project).open(view)) return true
        NotificationGroupManager.getInstance().getNotificationGroup(REVIEW_NOTIFICATION_GROUP)
            .createNotification(UiReviewBundle.message("triage.open.failed"), NotificationType.WARNING)
            .notify(project)
        return false
    }

    private fun content(key: ReviewKey, tabScope: CoroutineScope): JComponent {
        val scope = tabScope.supervisedChildScope()
        val sessions = project.service<PullRequestSessions>()
        val holder = SessionHolder(scope, key, { owner -> sessions.acquire(key, owner) }, sessions.open, service<AccountRegistry>().usable(key.account))
        val session = holder.session.value
        val writing = ReviewWritings.getInstance(project).adopt(key, scope, session)
        val tasks = TaskWritings.getInstance(project).adopt(key, scope, session)
        val model = DraftTriageViewModelImpl(
            scope = scope,
            key = key,
            writing = writing,
            tasks = tasks,
            store = { service<DraftStore>() },
            publisher = { project.service<DraftPublisher>() },
            codeReader = SessionCodeReader,
            onPostedElsewhere = { tellPostedElsewhere(project) },
            navigate = { link -> project.service<ReviewNavigator>().navigate(link) },
        )
        return DraftTriagePanel.create(scope, project, model)
    }

    companion object {
        fun getInstance(project: Project): DraftTriageTabs = project.service()
    }
}
