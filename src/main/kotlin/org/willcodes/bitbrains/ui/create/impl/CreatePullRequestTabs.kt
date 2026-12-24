package org.willcodes.bitbrains.ui.create.impl

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.ServerRemoteUrls
import org.willcodes.bitbrains.core.account.RepositoryTarget
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.ReviewNavigator
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.ui.create.ErrorMessage
import org.willcodes.bitbrains.ui.create.LocalBranchSource
import org.willcodes.bitbrains.ui.create.UiCreateBundle
import org.willcodes.bitbrains.ui.list.PullRequestListUi
import org.willcodes.bitbrains.ui.list.RefreshTrigger
import org.willcodes.bitbrains.ui.toolwindow.ContributedTab
import org.willcodes.bitbrains.ui.toolwindow.ContributedTabViewModel
import org.willcodes.bitbrains.ui.toolwindow.ToolWindowTabs
import org.willcodes.bitbrains.ui.toolwindow.UnsentWork
import java.awt.BorderLayout
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JComponent
import javax.swing.JPanel

private val LOG = logger<CreatePullRequestTabs>()

/** The kind of the create view's tab in the pull requests tool window. */
internal const val CREATE_TAB_KIND: String = "create-pull-request"

/**
 * Opens the create view as a tab of the pull requests tool window, one tab per account and repository: opening it
 * again selects the open tab. The form lives as long as its tab. When a pull request is created the tab closes, the
 * new pull request opens in the tool window and the list refreshes; a create request still running when its tab
 * closes is reported all the same. A project service.
 */
@Service(Service.Level.PROJECT)
internal class CreatePullRequestTabs(
    private val project: Project,
    private val scope: CoroutineScope,
    private val localBranches: (RepositoryTarget, () -> JComponent?) -> LocalBranchSource,
) {
    constructor(project: Project, scope: CoroutineScope) : this(project, scope, { target, component ->
        val registry = service<AccountRegistry>()
        val server = registry.find(target.account)?.server ?: ServerAddress.Cloud
        GitLocalBranchSource(project, target.remote, component, server, ServerRemoteUrls.sshHostsOf(server, registry.accounts.value))
    })

    /** The form of an open tab and the scope everything it reads runs in. */
    private class Form(val scope: CoroutineScope, val viewModel: CreatePullRequestViewModelImpl, var component: () -> JComponent? = { null })

    private val forms = ConcurrentHashMap<ContributedTab, Form>()

    /**
     * Opens (or selects) the create view for [target]'s account and repository in the pull requests tool window.
     * Returns false when the tool window shows no list for them. On the UI thread.
     */
    fun open(target: RepositoryTarget): Boolean {
        val tab = tabOf(target)
        val view = ContributedTabViewModel(tab, UiCreateBundle.message("tab.title"), UiCreateBundle.message("tab.tooltip")) { cs -> content(target, cs) }
        return ToolWindowTabs.getInstance(project).open(view)
    }

    /** The tab's content over [target]'s form; the form and the panel end with [tabScope], when the tab closes. */
    fun content(target: RepositoryTarget, tabScope: CoroutineScope): JComponent {
        var panel: CreatePullRequestPanel? = null
        val form = form(target, tabScope) { panel?.component }
        val view = CreatePullRequestPanel(project, form.scope.supervisedChildScope(), form.viewModel).also { panel = it }.component
        return UnsentFormPanel(form.viewModel).apply { add(view, BorderLayout.CENTER) }
    }

    /**
     * The form of [target]'s tab, made on first use in a child of [tabScope] and ended with it; [component] gives the
     * component dialogs opened from the form belong to.
     */
    fun viewModel(target: RepositoryTarget, tabScope: CoroutineScope, component: () -> JComponent?): CreatePullRequestViewModelImpl =
        form(target, tabScope, component).viewModel

    /** The scope of the form of [target]'s tab; null when no tab of it is open. */
    fun formScope(target: RepositoryTarget): CoroutineScope? = forms[tabOf(target)]?.scope?.takeIf { it.isActive }

    private fun form(target: RepositoryTarget, tabScope: CoroutineScope, component: () -> JComponent?): Form {
        val tab = tabOf(target)
        val form = checkNotNull(forms.compute(tab) { _, existing -> existing?.takeIf { it.scope.isActive } ?: newForm(target, tab, tabScope) })
        form.component = component
        return form
    }

    private fun tabOf(target: RepositoryTarget) = ContributedTab(CREATE_TAB_KIND, target.account, target.repository)

    private fun newForm(target: RepositoryTarget, tab: ContributedTab, tabScope: CoroutineScope): Form {
        val formScope = tabScope.supervisedChildScope()
        lateinit var form: Form
        val viewModel = CreatePullRequestViewModelImpl(
            scope = formScope,
            account = target.account,
            repository = target.repository,
            service = service<RepositoryService>(),
            local = localBranches(target) { form.component() },
            author = { service<AccountRegistry>().find(target.account)?.user },
            onCreated = { created(target, it, formScope) },
            onOpen = { show(it) },
            onCreateFailed = { error -> if (!formScope.isActive) notifyFailed(error) },
            // A create request outlives its tab: its result is still reported.
            requestScope = scope,
            capabilities = service<AccountRegistry>().find(target.account)?.capabilities ?: ServerCapabilities.CLOUD,
        )
        form = Form(formScope, viewModel)
        formScope.coroutineContext.job.invokeOnCompletion { forms.remove(tab, form) }
        return form
    }

    /**
     * Closes the tab of the form in [from] and shows the new [pullRequest] in the tool window, with the list refreshed.
     * A tab opened again since, with a form of its own, stays open.
     */
    fun created(target: RepositoryTarget, pullRequest: PullRequest, from: CoroutineScope) {
        scope.launch {
            withContext(Dispatchers.EDT) {
                val tab = tabOf(target)
                if (from.isActive && forms[tab]?.scope === from) ToolWindowTabs.getInstance(project).close(tab)
            }
            PullRequestListUi.getInstance(project).refresh(RefreshTrigger.MANUAL)
            openPullRequest(pullRequest)
        }
    }

    /** Says that creating failed after its tab closed, with Bitbucket's reason as plain text. */
    private fun notifyFailed(error: ErrorMessage) {
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(
                UiCreateBundle.message("notification.create.failed.title"),
                StringUtil.escapeXmlEntities(error.message),
                NotificationType.ERROR,
            )
            .notify(project)
    }

    /** Shows [pullRequest] in the pull requests tool window. */
    fun show(pullRequest: PullRequest) {
        scope.launch { openPullRequest(pullRequest) }
    }

    private suspend fun openPullRequest(pullRequest: PullRequest) {
        val outcome = project.service<ReviewNavigator>().navigate(BitBrainsLink.PullRequest(pullRequest.id))
        LOG.debug("Opening the new pull request in the tool window: $outcome")
    }

    /** The create tab's content: asks before closing while the form holds text not yet sent. */
    private class UnsentFormPanel(private val viewModel: CreatePullRequestViewModelImpl) : JPanel(BorderLayout()), UnsentWork {
        override fun holdsUnsentWork(): Boolean = viewModel.holdsUnsentText()
    }

    companion object {
        const val NOTIFICATION_GROUP: String = "BitBrains Create"

        fun getInstance(project: Project): CreatePullRequestTabs = project.service()
    }
}
