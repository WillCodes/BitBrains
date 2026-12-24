package org.willcodes.bitbrains.ui.notifications.impl

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.IdeFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.wm.ToolWindowManager
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.ReviewNavigator
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.core.sync.FocusRefresh
import org.willcodes.bitbrains.core.sync.PollResult
import org.willcodes.bitbrains.core.sync.PollTarget
import org.willcodes.bitbrains.core.sync.PollingScheduler
import org.willcodes.bitbrains.core.sync.ReviewBatch
import org.willcodes.bitbrains.ui.notifications.ListRefreshGate
import org.willcodes.bitbrains.ui.notifications.ReviewNotificationText
import org.willcodes.bitbrains.ui.toolwindow.ToolWindowTabs
import org.willcodes.bitbrains.ui.notifications.UiNotificationsBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import java.util.concurrent.atomic.AtomicBoolean

/** Id of the notification group of pull request activity. */
internal const val ACTIVITY_NOTIFICATION_GROUP: String = "BitBrains Activity"

/** Id of the notification group that answers "check now". */
internal const val CHECK_NOTIFICATION_GROUP: String = "BitBrains Activity Check"

/** The repository [project] shows, as polled; null when it shows none. */
internal fun pollTargetOf(project: Project): PollTarget? =
    project.service<RepositoryResolver>().target.value?.let { PollTarget(it.account, it.repository) }

/**
 * Shows what polls find as IDE notifications, one per poll, in a project that shows the repository (the focused one
 * when it does); each Open follows the plugin's navigation to the pull request, comment or task. An application
 * service: one for all windows, so each finding is shown once. While activity notifications are off nothing is shown
 * and nothing is checked; reading the pull request or the list in front again when the user comes back does not depend on that.
 */
@Service(Service.Level.APP)
internal class ReviewNotifier(private val scope: CoroutineScope) {
    private val started = AtomicBoolean(false)
    private val focusRefresh = FocusRefresh()
    private val listRefreshes = ListRefreshGate({ ApplicationManager.getApplication().isActive }, ::refreshShownLists)

    /** The IDE was activated: the lists whose pull requests changed while it was in the background are read again. */
    fun ideActivated() {
        scope.launch { listRefreshes.activated() }
    }

    /** Starts showing what polls find; later calls do nothing. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch { service<PollingScheduler>().batches.collect(::show) }
        scope.launch { service<PollingScheduler>().listChanges.collect { listRefreshes.changed(it) } }
        // Also while the Settings dialog is open, whose Apply changes it.
        scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { FeatureSwitch.ACTIVITY_NOTIFICATIONS.states.collect { WaitingReviewsWidgetFactory.settingChanged() } }
    }

    /**
     * Has the loaded pull request lists showing [target] read again, in the projects whose pull requests tool window is
     * visible; a hidden list is read again by the tool window when it is shown, so it is not read twice.
     */
    private suspend fun refreshShownLists(target: PollTarget) {
        val shown = withContext(Dispatchers.EDT) {
            ProjectManager.getInstance().openProjects.filter { project ->
                !project.isDisposed && pollTargetOf(project) == target &&
                    ToolWindowManager.getInstance(project).getToolWindow(PULL_REQUESTS_TOOL_WINDOW_ID)?.isVisible == true
            }
        }
        shown.forEach { project ->
            val list = project.serviceIfCreated<PullRequestListService>() ?: return@forEach
            if (list.list.value is LoadingState.Loaded) list.refresh(bypassCache = false)
        }
    }

    private fun show(found: ReviewBatch) {
        if (!FeatureSwitch.ACTIVITY_NOTIFICATIONS.isOn) return
        val capabilities = service<AccountRegistry>().find(found.target.account)?.capabilities ?: ServerCapabilities.CLOUD
        val batch = ReviewNotificationText.shownFrom(found, capabilities) ?: return
        val project = projectFor(batch.target) ?: return
        val content = ReviewNotificationText.of(batch)
        val notification = NotificationGroupManager.getInstance().getNotificationGroup(ACTIVITY_NOTIFICATION_GROUP)
            .createNotification(content.title, content.content, NotificationType.INFORMATION)
        content.actions.forEach { action ->
            notification.addAction(NotificationAction.createSimpleExpiring(action.text) { open(project, action.link) })
        }
        notification.notify(project)
    }

    /** Follows [link] in [project], as a link to it would. */
    fun open(project: Project, link: BitBrainsLink) {
        scope.launch { if (!project.isDisposed) project.service<ReviewNavigator>().navigate(link) }
    }

    /** Polls [project]'s repository now and says so when nothing was found or the check failed. */
    fun checkNow(project: Project) {
        if (!FeatureSwitch.ACTIVITY_NOTIFICATIONS.isOn) return
        val target = pollTargetOf(project)
        if (target == null) {
            tell(project, UiNotificationsBundle.message("check.no.repository"), NotificationType.INFORMATION)
            return
        }
        scope.launch {
            val name = OutsideText.htmlFragment(target.repository.fullName)
            when (val result = service<PollingScheduler>().checkNow(target)) {
                is PollResult.Done -> if (result.events.isEmpty()) tell(project, UiNotificationsBundle.message("check.nothing.new", name), NotificationType.INFORMATION)
                is PollResult.Failed -> if (result.error is BitbucketError.Unauthorized) {
                    tell(project, UiNotificationsBundle.message("check.sign.in", name), NotificationType.WARNING)
                } else {
                    tell(project, UiNotificationsBundle.message("check.failed", name, OutsideText.htmlFragment(ErrorText.message(result.error))), NotificationType.WARNING)
                }
                PollResult.NotPolled -> tell(project, UiNotificationsBundle.message("check.no.repository"), NotificationType.INFORMATION)
            }
        }
    }

    /**
     * Has the pull request of the selected tab of [project]'s pull requests tool window read again, when the tool
     * window is visible and it was not read a moment ago. On the UI thread.
     */
    fun refreshViews(project: Project) {
        val sessions = project.serviceIfCreated<PullRequestSessions>() ?: return
        val window = ToolWindowManager.getInstance(project).getToolWindow(PULL_REQUESTS_TOOL_WINDOW_ID) ?: return
        if (!window.isVisible) return
        val selected = ToolWindowTabs.getInstance(project).selectedPullRequest.value ?: return
        if (selected !in service<LocalStateStore>().viewing.value) return
        scope.launch { focusRefresh.refresh(listOf(selected), sessions) }
    }

    private fun tell(project: Project, @Nls text: String, type: NotificationType) {
        // Turned off while the check ran: its answer is no longer wanted.
        if (project.isDisposed || !FeatureSwitch.ACTIVITY_NOTIFICATIONS.isOn) return
        NotificationGroupManager.getInstance().getNotificationGroup(CHECK_NOTIFICATION_GROUP).createNotification(text, type).notify(project)
    }

    /** A project showing [target]'s repository through its account: the focused one when it does, else the first. */
    private fun projectFor(target: PollTarget): Project? {
        val showing = ProjectManager.getInstance().openProjects.filter { !it.isDisposed && pollTargetOf(it) == target }
        val focused = IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project
        return showing.firstOrNull { it == focused } ?: showing.firstOrNull()
    }

    companion object {
        fun getInstance(): ReviewNotifier = service()
    }
}

/** Starts showing notifications once a project opens. */
internal class ReviewNotifierStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) = ReviewNotifier.getInstance().start()
}

/** Polls the project's repository now, whatever the interval. */
internal class CheckNowAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = FeatureSwitch.ACTIVITY_NOTIFICATIONS.isOn && project != null && pollTargetOf(project) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ReviewNotifier.getInstance().checkNow(project)
    }
}

/** When the IDE regains focus: polls again what found no network, and reads the pull request in front again. */
@JvmDefaultWithoutCompatibility
internal class RefreshViewsOnActivation : ApplicationActivationListener {
    override fun applicationActivated(ideFrame: IdeFrame) {
        service<PollingScheduler>().ideActivated()
        ReviewNotifier.getInstance().ideActivated()
        val project = ideFrame.project ?: return
        if (project.isDisposed) return
        ReviewNotifier.getInstance().refreshViews(project)
    }
}
