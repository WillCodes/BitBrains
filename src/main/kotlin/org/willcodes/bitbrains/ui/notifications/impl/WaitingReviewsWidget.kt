package org.willcodes.bitbrains.ui.notifications.impl

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.impl.status.widget.StatusBarWidgetsManager
import com.intellij.util.Consumer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.core.settings.NotificationSettings
import org.willcodes.bitbrains.core.sync.PollTarget
import org.willcodes.bitbrains.core.sync.PollingScheduler
import org.willcodes.bitbrains.ui.notifications.UiNotificationsBundle
import org.willcodes.bitbrains.ui.notifications.WaitingReviewsModel
import java.awt.Component
import java.awt.event.MouseEvent

/** Id of the status bar indicator of pull requests waiting for review. */
internal const val WAITING_REVIEWS_WIDGET_ID: String = "BitBrains.WaitingReviews"

/** The pull requests tool window, opened by a click on the indicator. */
internal const val PULL_REQUESTS_TOOL_WINDOW_ID: String = "BitBrains.PullRequests"

/** A coroutine scope that lives as long as its project, for the project's indicator. */
@Service(Service.Level.PROJECT)
internal class NotificationsProjectScope(val scope: CoroutineScope)

/** Offers the indicator while activity notifications are on and the settings say to show it; the status bar's own menu can hide it as well. */
internal class WaitingReviewsWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = WAITING_REVIEWS_WIDGET_ID

    override fun getDisplayName(): String = UiNotificationsBundle.message("widget.name")

    override fun isAvailable(project: Project): Boolean =
        FeatureSwitch.ACTIVITY_NOTIFICATIONS.isOn && NotificationSettings.getInstance().current.statusBarIndicator

    override fun createWidget(project: Project): StatusBarWidget = WaitingReviewsWidget(project)

    companion object {
        /** Shows or hides the indicator in every open project, after the setting changed. */
        fun settingChanged() {
            ProjectManager.getInstance().openProjects.filterNot { it.isDisposed }.forEach { project ->
                project.service<StatusBarWidgetsManager>().updateWidget(WaitingReviewsWidgetFactory::class.java)
            }
        }
    }
}

/**
 * "3 to review": how many pull requests wait for the user's review; a click opens the pull requests. Compiled without
 * the bridges to the interfaces' default methods, so it neither overrides nor calls the deprecated presentation by
 * platform type.
 */
@JvmDefaultWithoutCompatibility
internal class WaitingReviewsWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    private val scope = project.service<NotificationsProjectScope>().scope.supervisedChildScope()
    private val model = WaitingReviewsModel(
        scope,
        project.service<RepositoryResolver>().target.map { resolved -> resolved?.let { PollTarget(it.account, it.repository) } },
        service<PollingScheduler>().waiting,
        project.service<PullRequestSessions>(),
        { account -> service<AccountRegistry>().find(account)?.user },
    )

    override fun ID(): String = WAITING_REVIEWS_WIDGET_ID

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun install(statusBar: StatusBar) {
        scope.launch(Dispatchers.EDT) { model.count.collect { statusBar.updateWidget(ID()) } }
    }

    override fun getText(): String = model.count.value?.let { UiNotificationsBundle.message("widget.text", it) }.orEmpty()

    override fun getTooltipText(): String = model.count.value?.let { UiNotificationsBundle.message("widget.tooltip", it) }
        ?: UiNotificationsBundle.message("widget.tooltip.unknown")

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer {
        if (!project.isDisposed) ToolWindowManager.getInstance(project).getToolWindow(PULL_REQUESTS_TOOL_WINDOW_ID)?.activate(null)
    }

    override fun dispose() = scope.cancel()
}
