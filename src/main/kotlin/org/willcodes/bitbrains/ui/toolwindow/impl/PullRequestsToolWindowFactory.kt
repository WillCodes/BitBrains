package org.willcodes.bitbrains.ui.toolwindow.impl

import com.intellij.collaboration.ui.toolwindow.ReviewTabsComponentFactory
import com.intellij.collaboration.ui.toolwindow.dontHideOnEmptyContent
import com.intellij.collaboration.ui.toolwindow.manageReviewToolwindowTabs
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.ui.account.BitbucketSignIn
import org.willcodes.bitbrains.ui.list.PullRequestListUi
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.toolwindow.ContributedTabViewModel
import org.willcodes.bitbrains.ui.toolwindow.EmptyState
import org.willcodes.bitbrains.ui.toolwindow.PullRequestTabContentFactory
import org.willcodes.bitbrains.ui.toolwindow.PullRequestTabViewModel
import org.willcodes.bitbrains.ui.toolwindow.PullRequestsProjectViewModel
import org.willcodes.bitbrains.ui.toolwindow.ToolWindowTab
import org.willcodes.bitbrains.ui.toolwindow.ToolWindowTabViewModel
import org.willcodes.bitbrains.ui.toolwindow.UiToolwindowBundle
import org.willcodes.bitbrains.ui.toolwindow.UnsentWork
import java.awt.Component
import java.awt.Container
import java.util.Collections
import java.util.WeakHashMap
import javax.swing.JComponent

/** Creates the pull requests tool window: the list tab, one tab per opened pull request, and the empty states. */
@JvmDefaultWithoutCompatibility
public class PullRequestsToolWindowFactory : ToolWindowFactory, DumbAware {
    /**
     * Not offered until the project's remotes are known to include a Bitbucket remote; see
     * [ToolWindowAvailabilityActivity].
     */
    override fun shouldBeAvailable(project: Project): Boolean = false

    override fun init(toolWindow: ToolWindow) {
        toolWindow.stripeTitle = UiToolwindowBundle.message("toolwindow.stripe.title")
    }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val window = PullRequestsToolWindow.getInstance(project)
        val parent = window.contentScope
        val scope = parent.supervisedChildScope()
        Disposer.register(toolWindow.disposable) { scope.cancel() }
        toolWindow.dontHideOnEmptyContent()
        (ActionManager.getInstance().getAction(GEAR_ACTIONS_GROUP_ID) as? ActionGroup)?.let(toolWindow::setAdditionalGearActions)
        (ActionManager.getInstance().getAction(TOOLBAR_ACTIONS_GROUP_ID) as? ActionGroup)?.let { toolWindow.setTitleActions(listOf(it)) }
        val components = TabsComponents(project, toolWindow)
        val guard = CloseGuard(components::shownIn, { shown ->
            shown.userClosable(window.viewModel.tabsModel.tabs.value.tabs.keys, window.viewModel.projectVm.value)
        }) { confirmDiscard(project) }
        toolWindow.contentManager.addContentManagerListener(guard)
        Disposer.register(toolWindow.disposable) { if (!toolWindow.isDisposed) toolWindow.contentManager.removeContentManagerListener(guard) }
        manageReviewToolwindowTabs(scope, toolWindow, window.viewModel, components, UiToolwindowBundle.message("tab.list"))
    }
}

/** A tab's content as built: the tab it shows and the list view it was built for. */
internal data class ShownTab(val tab: ToolWindowTab, val projectVm: Any) {
    /**
     * Whether removing this content is the user closing the tab: the tabs model still has it ([openTabs]) and the
     * list view shown now ([shownVm]) is the one it was built for, rather than the tool window rebuilding its contents.
     */
    fun userClosable(openTabs: Set<ToolWindowTab>, shownVm: Any?): Boolean = tab in openTabs && shownVm === projectVm
}

/**
 * Asks before the user closes a tab that holds unsent work ([UnsentWork] anywhere in it). Only a tab the user closes
 * is asked about: [open] holds while the tabs model still has the tab and the list view it was built for is still
 * shown. A tab the model closed itself (a pull request created, another account chosen), or contents the tool window
 * rebuilds for a new list view, go without asking.
 */
internal class CloseGuard(
    private val shownIn: (Component) -> ShownTab?,
    private val open: (ShownTab) -> Boolean,
    private val confirm: () -> Boolean,
) : ContentManagerListener {
    override fun contentRemoveQuery(event: ContentManagerEvent) {
        if (!allowsClosing(event.content.component)) event.consume()
    }

    /** Whether the tab showing [component] may close: it holds no unsent work, or the user agreed to lose it. */
    fun allowsClosing(component: Component): Boolean {
        val shown = shownIn(component) ?: return true
        if (!open(shown)) return true
        val unsent = UIUtil.uiTraverser(component).filter(UnsentWork::class.java).any { it.holdsUnsentWork() }
        return !unsent || confirm()
    }
}

/** Asks whether to close a tab and lose what was typed in it. */
private fun confirmDiscard(project: Project): Boolean =
    MessageDialogBuilder.yesNo(UiToolwindowBundle.message("close.unsent.title"), UiToolwindowBundle.message("close.unsent.message"))
        .yesText(UiToolwindowBundle.message("close.unsent.discard"))
        .noText(UiToolwindowBundle.message("close.unsent.keep"))
        .ask(project)

/** The tool window's components: the list, a pull request's tab, and the state shown when there is no list. */
private class TabsComponents(private val project: Project, private val toolWindow: ToolWindow) :
    ReviewTabsComponentFactory<ToolWindowTabViewModel, PullRequestsProjectViewModel> {
    override fun createReviewListComponent(cs: CoroutineScope, projectVm: PullRequestsProjectViewModel): JComponent =
        PullRequestListUi.getInstance(project).createComponent(cs) { pr ->
            PullRequestsToolWindow.getInstance(project).viewModel.tabsModel.open(ReviewKey(projectVm.target.account, pr.id), pr.title)
        }

    /** The tab each tab component shows, and the list view it was built for. */
    private val tabs = Collections.synchronizedMap(WeakHashMap<JComponent, ShownTab>())

    /** What the content [component] (or the one it holds) shows; null for the list and the empty state. */
    fun shownIn(component: Component): ShownTab? =
        generateSequence(component) { (it as? Container)?.components?.singleOrNull() }.firstNotNullOfOrNull { tabs[it] }

    override fun createTabComponent(cs: CoroutineScope, projectVm: PullRequestsProjectViewModel, reviewTabVm: ToolWindowTabViewModel): JComponent {
        val component = when (reviewTabVm) {
            is PullRequestTabViewModel -> pullRequestTab(cs, projectVm, reviewTabVm)
            is ContributedTabViewModel -> reviewTabVm.content(cs)
        }
        tabs[component] = ShownTab(reviewTabVm.tab, projectVm)
        return component
    }

    private fun pullRequestTab(cs: CoroutineScope, projectVm: PullRequestsProjectViewModel, reviewTabVm: PullRequestTabViewModel): JComponent {
        val component = PullRequestTabContentFactory.EP_NAME.extensionList.firstOrNull()?.createContent(project, cs, reviewTabVm)
            ?: placeholder(reviewTabVm)
        followTitle(cs, projectVm, reviewTabVm, component)
        return component
    }

    /**
     * Keeps the caption and tooltip of the tab showing [component] in step with the tab's title, which a tab opened
     * from a link learns only once the pull request is read. The review framework sets both once, when it adds the tab.
     */
    private fun followTitle(cs: CoroutineScope, projectVm: PullRequestsProjectViewModel, tab: PullRequestTabViewModel, component: JComponent) {
        cs.launch(Dispatchers.EDT) {
            tab.titles.collect {
                val content = toolWindow.contentManager.contents.firstOrNull { it.component === component } ?: return@collect
                content.displayName = tab.displayName
                content.description = "${projectVm.projectName}: ${tab.description}"
            }
        }
    }

    override fun createEmptyTabContent(cs: CoroutineScope): JComponent {
        val panel = JBPanelWithEmptyText()
        cs.launch(Dispatchers.EDT) {
            combine(PullRequestsToolWindow.getInstance(project).viewModel.state, FeatureSwitch.DATA_CENTER.states, ::Pair).collect { (state, dataCenter) ->
                val empty = EmptyState.of(state, otherServers = dataCenter)
                panel.emptyText.clear()
                if (empty != null) {
                    panel.emptyText.appendText(empty.text)
                    empty.actionText?.let { action ->
                        panel.emptyText.appendSecondaryText(action, SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { BitbucketSignIn.signIn(project, panel) }
                    }
                }
                panel.repaint()
            }
        }
        return panel
    }

    /** What a pull request tab shows until a details view is available. */
    private fun placeholder(tab: PullRequestTabViewModel): JComponent =
        JBPanelWithEmptyText().apply { emptyText.appendText(tab.displayName + (tab.title?.let { " " + OutsideText.line(it) } ?: "")) }
}
