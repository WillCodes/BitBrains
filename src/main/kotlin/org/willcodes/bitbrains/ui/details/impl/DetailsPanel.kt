package org.willcodes.bitbrains.ui.details.impl

import com.intellij.collaboration.ui.CollaborationToolsUIUtil
import com.intellij.collaboration.ui.SingleValueModel
import com.intellij.collaboration.ui.codereview.changes.CodeReviewChangeListComponentFactory
import com.intellij.collaboration.ui.codereview.details.CodeReviewDetailsStatusComponentFactory
import com.intellij.collaboration.ui.codereview.details.CodeReviewDetailsTitleComponentFactory
import com.intellij.collaboration.ui.onHyperlinkActivated
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionWrapper
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.compat.collab.bindChild
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.LoggedFailure
import org.willcodes.bitbrains.core.model.ParticipantRole
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.map
import org.willcodes.bitbrains.git.CurrentBranchState
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.comment.BodyPane
import org.willcodes.bitbrains.ui.comment.CommentAvatars
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.SafeLinks
import org.willcodes.bitbrains.ui.comment.ShrinkingRow
import org.willcodes.bitbrains.ui.details.BuildRow
import org.willcodes.bitbrains.ui.details.BuildsSummary
import org.willcodes.bitbrains.ui.details.ChangedFileMarkers
import org.willcodes.bitbrains.ui.details.ChangedFilesContent
import org.willcodes.bitbrains.ui.details.CollapsibleSection
import org.willcodes.bitbrains.ui.details.DetailsAvailability
import org.willcodes.bitbrains.ui.details.DetailsHeader
import org.willcodes.bitbrains.ui.details.DetailsPart
import org.willcodes.bitbrains.ui.details.DetailsSection
import org.willcodes.bitbrains.ui.details.DetailsSlot
import org.willcodes.bitbrains.ui.details.DetailsSlotContext
import org.willcodes.bitbrains.ui.details.DisplayState
import org.willcodes.bitbrains.ui.details.EditState
import org.willcodes.bitbrains.ui.details.FoldingSection
import org.willcodes.bitbrains.ui.details.HangingLayout
import org.willcodes.bitbrains.ui.details.HangingLayout.Companion.hangingInMargin
import org.willcodes.bitbrains.ui.details.PartError
import org.willcodes.bitbrains.ui.details.PullRequestDetailsDataKeys
import org.willcodes.bitbrains.ui.details.ViewedFileMarks
import org.willcodes.bitbrains.ui.details.PullRequestDetailsSlotProvider
import org.willcodes.bitbrains.ui.details.PullRequestDetailsViewModel
import org.willcodes.bitbrains.ui.details.PullRequestEditor
import org.willcodes.bitbrains.ui.details.ReviewerRow
import org.willcodes.bitbrains.ui.details.SectionStatus
import org.willcodes.bitbrains.ui.details.UiDetailsBundle
import org.willcodes.bitbrains.ui.icons.ReviewIcons
import org.willcodes.bitbrains.ui.text.ErrorPanel
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.toolwindow.UnsentWork
import org.willcodes.bitbrains.ui.text.inlineLabelText
import org.willcodes.bitbrains.ui.text.plainLabel
import org.willcodes.bitbrains.ui.text.tooltipText
import java.awt.BorderLayout
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.util.Date
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants

private val LOG = Logger.getInstance("bitbrains.ui.details")

/** Id of the action that reads a pull request's details again. */
internal const val REFRESH_ACTION_ID: String = "BitBrains.Details.Refresh"

/** Id of the action that switches the changed-files tree between flat and grouped by directory. */
internal const val GROUP_BY_DIRECTORY_ACTION_ID: String = "BitBrains.Details.GroupByDirectory"

private const val AVATAR_SIZE = 20

/** Id of the action, registered by the timeline, that opens the timeline of the pull request shown. */
private const val OPEN_TIMELINE_ACTION_ID = "BitBrains.Timeline.Open"

/** Id of the action that opens the pull request shown in the browser. */
private const val OPEN_IN_BROWSER_ACTION_ID = "BitBrains.Actions.OpenInBrowser"

/** The space between the view's sections. */
private const val SECTION_GAP = 12

/** The key under which the divider between details and changed files is remembered, per arrangement. */
private const val SPLITTER_KEY = "BitBrains.Details.Splitter"

/** What the details view uses besides the view model; replaced in tests. */
internal class DetailsViewContext(
    val avatars: CommentAvatars,
    val comments: CommentViewContext,
    val markers: ChangedFileMarkers = ChangedFileMarkers.NONE,
) {
    companion object {
        /** The context for a pull request seen through [account], whose server's images count as its own. */
        fun default(account: AccountId, markers: ChangedFileMarkers = ChangedFileMarkers.NONE): DetailsViewContext =
            DetailsViewContext(CommentAvatars.PICTURES, CommentViewContext.default(account = account), markers)
    }
}

/**
 * The details view's root: provides the project, the view model through [PullRequestDetailsDataKeys.VIEW_MODEL], and
 * the pull request's review key ([GitDataKeys.REVIEW_KEY]) to actions inside it.
 */
internal class DetailsRootPanel(private val project: Project, val viewModel: PullRequestDetailsViewModel) : JPanel(BorderLayout()), UiDataProvider, UnsentWork {
    /** Editing the title, description and reviewers in place; set when the view is built. */
    @Volatile
    var editor: PullRequestEditor? = null

    /** Changes being edited in place would be lost with the tab. */
    override fun holdsUnsentWork(): Boolean = editor?.holdsChanges() == true

    override fun uiDataSnapshot(sink: DataSink) {
        editor?.let { sink[PullRequestDetailsDataKeys.EDITOR] = it }
        sink[CommonDataKeys.PROJECT] = project
        sink[PullRequestDetailsDataKeys.VIEW_MODEL] = viewModel
        sink[PullRequestDetailsDataKeys.COMMIT_SELECTION] = viewModel.commitSelection.value
        sink[GitDataKeys.REVIEW_KEY] = viewModel.key
    }
}

/** The changed-files part of the view; provides the files selected in its current tree to the actions inside it. */
internal class ChangedFilesPanel : JPanel(BorderLayout()), UiDataProvider {
    @Volatile
    var model: ChangeListModel? = null

    /** The files' viewed marks, when they can be changed. */
    @Volatile
    var viewed: ViewedFileMarks? = null

    override fun uiDataSnapshot(sink: DataSink) {
        sink[PullRequestDetailsDataKeys.SELECTED_FILES] = model?.selectedFiles.orEmpty()
        viewed?.let { sink[PullRequestDetailsDataKeys.VIEWED_FILES] = it }
    }
}

/**
 * Builds the details view of one pull request. Components only render the view model's state and forward the
 * user's input; every part shows its own loading state and error, and the parts appear as their data arrives.
 */
internal object DetailsPanel {
    fun create(project: Project, cs: CoroutineScope, slots: DetailsSlotContext, context: DetailsViewContext): DetailsRootPanel {
        val vm = slots.viewModel
        val root = DetailsRootPanel(project, vm)
        val editor = editor(cs, slots)
        root.editor = editor
        val content = content(project, cs, slots, context, editor)
        val unavailable = JBPanelWithEmptyText()
        val holder = Wrapper(content)
        root.add(holder, BorderLayout.CENTER)
        cs.bind(vm.availability) { availability ->
            unavailable.emptyText.clear()
            when (availability) {
                DetailsAvailability.AVAILABLE -> holder.setContent(content)
                DetailsAvailability.NOT_FOUND, DetailsAvailability.FORBIDDEN -> {
                    val text = if (availability == DetailsAvailability.NOT_FOUND) UiDetailsBundle.message("unavailable.not.found")
                    else UiDetailsBundle.message("unavailable.forbidden")
                    unavailable.emptyText.appendText(text)
                    unavailable.emptyText.appendSecondaryText(UiDetailsBundle.message("unavailable.retry"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                        vm.retry(DetailsSection.HEADER)
                    }
                    holder.setContent(unavailable)
                }
            }
            holder.revalidate()
            holder.repaint()
        }
        return root
    }

    /** The in-place editor of [slots]' pull request: members come from its workspace, the signed-in user from its account. */
    private fun editor(cs: CoroutineScope, slots: DetailsSlotContext): PullRequestEditor {
        val key = slots.key
        return PullRequestEditor(
            cs,
            slots.session,
            members = { service<RepositoryService>().members(key.account, key.pr.repo.workspace) },
            me = { service<AccountRegistry>().find(key.account)?.user },
            find = if (slots.session.capabilities.searchesUsers) {
                { query -> service<RepositoryService>().findUsers(key.account, key.pr.repo, query, PullRequestEditor.MOST_FOUND) }
            } else {
                null
            },
        )
    }

    private fun content(project: Project, cs: CoroutineScope, slots: DetailsSlotContext, context: DetailsViewContext, editor: PullRequestEditor): JComponent {
        val vm = slots.viewModel
        // The header and reviewers, or in their place the editor while editing.
        val shown = section(cs, vm.header, { vm.retry(DetailsSection.HEADER) }) { scope, header -> header(scope, slots, header, context) }
        val reviewers = section(cs, vm.reviewers, { vm.retry(DetailsSection.REVIEWERS) }, hangs = true) { scope, rows -> reviewers(scope, rows, context) }
        val editable = Wrapper(shown).apply { isOpaque = false }
        cs.bindChild(editor.state.map { it is EditState.Editing }.distinctUntilChanged(), editable) { scope, editing ->
            reviewers.isVisible = !editing
            if (editing) EditPanel.create(scope, editor, context) else shown
        }
        val info = DetailsContentPanel(HangingLayout(SECTION_GAP)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(10, HangingLayout.MARGIN)
            add(editable)
            add(reviewers)
            if (vm.showsBuilds) add(section(cs, vm.builds, { vm.retry(DetailsSection.BUILDS) }, hangs = true) { scope, builds -> builds(scope, builds) })
            slotComponents(cs, slots, DetailsSlot.MERGE_CHECKS).forEach(::add)
        }
        val top = JBScrollPane(info, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
            border = JBUI.Borders.empty()
            viewportBorder = null
        }
        val changes = JPanel(VerticalLayout(4)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, 12)
            add(section(cs, vm.commits, { vm.retry(DetailsSection.COMMITS) }) { scope, _ -> commits(scope, vm) })
        }
        val files = section(cs, vm.files, { vm.retry(DetailsSection.FILES) }) { scope, content -> filesTree(project, scope, vm, content, context) }
        val bottom = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(changes, BorderLayout.NORTH)
            add(files, BorderLayout.CENTER)
        }
        val splitter = DetailsSplitter(SPLITTER_KEY).apply {
            firstComponent = top
            secondComponent = bottom
            setHonorComponentsMinimumSize(false)
        }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            add(splitter, BorderLayout.CENTER)
            add(bottomBar(slotComponents(cs, slots, DetailsSlot.BOTTOM_ACTIONS)), BorderLayout.SOUTH)
        }
    }

    /** The client property marking the bar at the bottom of the view, for finding it. */
    const val BOTTOM_BAR_PROPERTY: String = "bitbrains.details.bottom.bar"

    /**
     * The bar at the bottom of the view with [actions] at its right, set off from the changed files by a line in the
     * theme's border colour; shown only while one of them is visible. In a view too narrow for them they get the
     * whole width, and shorten themselves as they can.
     */
    fun bottomBar(actions: List<JComponent>): JComponent {
        val row = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            // One that takes any width there is has its own room at the left.
            if (actions.none { it.maximumSize.width >= Short.MAX_VALUE }) add(Box.createHorizontalGlue())
            actions.forEach(::add)
        }
        val bar = JPanel(BorderLayout()).apply {
            isOpaque = false
            putClientProperty(BOTTOM_BAR_PROPERTY, true)
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(6, 12))
            add(row, BorderLayout.CENTER)
        }
        fun follow() {
            bar.isVisible = actions.any { it.isVisible }
            bar.revalidate()
        }
        val listener = object : ComponentAdapter() {
            override fun componentShown(e: ComponentEvent) = follow()
            override fun componentHidden(e: ComponentEvent) = follow()
        }
        actions.forEach { it.addComponentListener(listener) }
        follow()
        return bar
    }

    /**
     * The header's actions, all icons with their names as tooltips: the timeline, when that action is registered, edit,
     * open in the browser and refresh. A spinner shows while a refresh runs; its room is kept while idle, so the row never shifts.
     */
    private fun headerActions(cs: CoroutineScope, vm: PullRequestDetailsViewModel): JComponent {
        val actions = ActionManager.getInstance()
        val group = DefaultActionGroup(listOfNotNull(timelineAction(), actions.getAction(PullRequestDetailsDataKeys.EDIT_ACTION), actions.getAction(OPEN_IN_BROWSER_ACTION_ID), actions.getAction(REFRESH_ACTION_ID)))
        val toolbar = actions.createActionToolbar(ActionPlaces.TOOLWINDOW_CONTENT, group, true)
        val spinner = AnimatedIcon.Default()
        val progress = JBLabel(EmptyIcon.ICON_16)
        cs.bind(vm.refreshing) { progress.icon = if (it) spinner else EmptyIcon.ICON_16 }
        return JPanel(HorizontalLayout(2, SwingConstants.CENTER)).apply {
            isOpaque = false
            toolbar.targetComponent = this
            toolbar.component.isOpaque = false
            toolbar.component.border = JBUI.Borders.empty()
            add(progress)
            add(toolbar.component)
        }
    }

    /**
     * The registered action that opens the timeline, as a toolbar icon like the others in its row, named in its
     * tooltip; null when no such action is registered.
     */
    fun timelineAction(): AnAction? {
        val action = ActionManager.getInstance().getAction(OPEN_TIMELINE_ACTION_ID) ?: return null
        return AnActionWrapper(action).apply {
            templatePresentation.text = UiDetailsBundle.message("header.timeline")
        }
    }

    /** The badge naming [header]'s state, coloured by it; rebuilt when the state changes. */
    private fun stateBadge(cs: CoroutineScope, header: StateFlow<DetailsHeader>): JComponent {
        val holder = Wrapper().apply { isOpaque = false }
        cs.bindChild(header.map { it.state }.distinctUntilChanged(), holder) { _, state -> stateTag(state) }
        return holder
    }

    /** A badge with [state]'s text in its colour. */
    fun stateTag(state: DisplayState): JComponent {
        val colors = StateColor.of(state)
        return CollaborationToolsUIUtil.createTagLabel(SingleValueModel<String?>(state.text), colors.foreground, colors.background)
    }

    // ---- header ----

    private fun header(cs: CoroutineScope, slots: DetailsSlotContext, header: StateFlow<DetailsHeader>, context: DetailsViewContext): JComponent {
        val vm = slots.viewModel
        val title = CodeReviewDetailsTitleComponentFactory.create(cs, TitleModel(vm), UiDetailsBundle.message("header.open.in.browser"), DefaultActionGroup(), ::htmlPane)
        // The badge follows the title's text, the actions stay at the right; see TitleRowLayout for narrow views.
        val titleRow = JPanel(TitleRowLayout()).apply {
            isOpaque = false
            add(title)
            add(stateBadge(cs, header))
            add(headerActions(cs, vm))
        }

        val branches = BranchNames()
        val branchRow = ShrinkingRow(JBUI.scale(6), listOf(branches.component) + slotComponents(cs, slots, DetailsSlot.BRANCH_ACTIONS), shrinking = listOf(branches.component))
        val author = SimpleColoredComponent()
        cs.bind(header) { value ->
            branches.show(value.sourceRepository, value.sourceBranch, value.targetBranch)

            author.clear()
            author.icon = context.avatars.icon(value.author, AVATAR_SIZE)
            author.append(UiDetailsBundle.message("header.author.prefix") + " ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            author.append(OutsideText.line(value.author.displayName), SimpleTextAttributes.REGULAR_ATTRIBUTES)
            if (value.authorIsCurrentUser) author.append(" " + UiDetailsBundle.message("user.you"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
            author.append("  " + DateFormatUtil.formatPrettyDateTime(Date.from(value.createdOn)), SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }

        val description = DescriptionPanel()
        cs.bindChild(header.map { it.description to it.author }.distinctUntilChanged(), description) { scope, (text, writer) ->
            if (text.isBlank()) {
                JBLabel(UiDetailsBundle.message("description.empty")).apply { foreground = UIUtil.getContextHelpForeground() }
            } else {
                val reviewers = vm.reviewers.value.value.orEmpty().map { it.user }
                CommentComponents.body(scope, text, MentionDirectory.of(listOf(writer) + reviewers), context.comments, EntityId.PullRequest(vm.key.pr))
            }
        }

        // Title, branches and author read as one block; review actions and the description follow at section spacing.
        val identity = JPanel(VerticalLayout(4)).apply {
            isOpaque = false
            add(titleRow)
            add(branchRow)
            slotComponents(cs, slots, DetailsSlot.ISSUES).forEach(::add)
            add(author)
        }
        return JPanel(VerticalLayout(SECTION_GAP)).apply {
            isOpaque = false
            add(identity)
            slotComponents(cs, slots, DetailsSlot.REVIEW_ACTIONS).forEach(::add)
            add(description)
        }
    }

    /**
     * From which branch, with its repository where that is another one, into which: where there is little room the source
     * is cut first and the target last, and both are named in full when pointed at.
     */
    private class BranchNames {
        private val repository = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        private val source = plainLabel().apply { font = JBUI.Fonts.label().asBold() }
        private val arrow = plainLabel("\u2192").apply { foreground = UIUtil.getContextHelpForeground() }
        private val target = plainLabel().apply { font = JBUI.Fonts.label().asBold() }
        val component: JComponent = ShrinkingRow(JBUI.scale(4), listOf(repository, source, arrow, target), shrinking = listOf(source, repository, target))

        fun show(sourceRepository: String?, sourceBranch: String, targetBranch: String) {
            repository.isVisible = sourceRepository != null
            repository.text = sourceRepository?.let { OutsideText.line(it) + ":" }.orEmpty()
            source.text = OutsideText.line(sourceBranch)
            target.text = OutsideText.line(targetBranch)
            val names = tooltipText(repository.text + sourceBranch, targetBranch) { (from, into) -> UiDetailsBundle.message("header.branches.tooltip", from, into) }
            listOf(component, repository, source, arrow, target).forEach { it.toolTipText = names }
            // For screen readers, which would otherwise read the names in pieces.
            component.getAccessibleContext().accessibleName =
                UiDetailsBundle.message("header.branches.tooltip", repository.text + source.text, target.text)
        }
    }

    /** An HTML pane that opens links only through [SafeLinks], in the browser. */
    private fun htmlPane(): JEditorPane = BodyPane.create().apply {
        onHyperlinkActivated { event -> openLink(event.description ?: event.url?.toString()) }
    }

    /** Opens [address] in the browser when it is an http or https address; does nothing otherwise. */
    fun openLink(address: String?) {
        SafeLinks.httpUrl(address)?.let(BrowserUtil::browse)
    }

    // ---- reviewers ----

    private fun reviewers(cs: CoroutineScope, rows: StateFlow<List<ReviewerRow>>, context: DetailsViewContext): JComponent {
        val empty = JBLabel(UiDetailsBundle.message("reviewers.empty")).apply { foreground = UIUtil.getContextHelpForeground() }
        val states = rows.map { list -> list.associateWithTo(LinkedHashMap()) { it.verdict } }
        val list = CodeReviewDetailsStatusComponentFactory.createReviewersReviewStateComponent(
            cs,
            states,
            { row, _ -> reviewerText(row) },
            { _, verdict -> verdictIcon(verdict) },
            { row, _ -> context.avatars.icon(row.user, AVATAR_SIZE) },
            { _, _ -> null },
        )
        val section = CollapsibleSection(FoldingSection.REVIEWERS, UiDetailsBundle.message("reviewers.title"))
        section.setContent(JPanel(VerticalLayout(2)).apply {
            isOpaque = false
            add(empty)
            add(list)
        })
        cs.bind(rows) {
            empty.isVisible = it.isEmpty()
            section.describe(it.size, reviewersStatus(it))
        }
        return section.component
    }

    /**
     * What the header of the reviewers says: how many requested changes, which its details name, then how many approved,
     * with the icon the list has for the first of these. Null while nobody did either.
     */
    fun reviewersStatus(rows: List<ReviewerRow>): SectionStatus? {
        val against = rows.filter { it.verdict == ReviewVerdict.CHANGES_REQUESTED }
        val approved = rows.count { it.verdict == ReviewVerdict.APPROVED }
        val counts = listOfNotNull(
            against.size.takeIf { it > 0 }?.let { UiDetailsBundle.message("reviewers.changes.requested", it) },
            approved.takeIf { it > 0 }?.let { UiDetailsBundle.message("reviewers.approved", it) },
        )
        if (counts.isEmpty()) return null
        return SectionStatus(
            text = counts.joinToString(", "),
            icon = verdictIcon(if (against.isNotEmpty()) ReviewVerdict.CHANGES_REQUESTED else ReviewVerdict.APPROVED),
            severity = if (against.isNotEmpty()) SectionStatus.Severity.ERROR else SectionStatus.Severity.NORMAL,
            details = against.map { UiDetailsBundle.message("reviewer.changes.requested", it.user.displayName) },
        )
    }

    /** A reviewer's line: name (shown literally), whether it is the current user, role and verdict. */
    @Nls
    fun reviewerText(row: ReviewerRow): String {
        val name = inlineLabelText(OutsideText.line(row.user.displayName))
        val who = if (row.isCurrentUser) UiDetailsBundle.message("reviewer.name.you", name) else name
        return when (row.verdict) {
            ReviewVerdict.APPROVED -> UiDetailsBundle.message("reviewer.approved", who)
            ReviewVerdict.CHANGES_REQUESTED -> UiDetailsBundle.message("reviewer.changes.requested", who)
            ReviewVerdict.NONE -> if (row.role == ParticipantRole.REVIEWER) UiDetailsBundle.message("reviewer.waiting", who) else UiDetailsBundle.message("reviewer.participant", who)
        }
    }

    private fun verdictIcon(verdict: ReviewVerdict): Icon = when (verdict) {
        ReviewVerdict.APPROVED -> ReviewIcons.APPROVED
        ReviewVerdict.CHANGES_REQUESTED -> ReviewIcons.CHANGES_REQUESTED
        ReviewVerdict.NONE -> AllIcons.RunConfigurations.TestNotRan
    }

    // ---- builds ----

    private fun builds(cs: CoroutineScope, builds: StateFlow<BuildsSummary>): JComponent {
        val section = CollapsibleSection(FoldingSection.BUILDS, UiDetailsBundle.message("builds.title"))
        cs.bind(builds.map { it.rows }.distinctUntilChanged()) { rows ->
            section.describe(rows.size, buildsStatus(rows))
            section.setContent(
                if (rows.isEmpty()) JBLabel(UiDetailsBundle.message("builds.empty")).apply { foreground = UIUtil.getContextHelpForeground() }
                else JPanel(VerticalLayout(2)).apply {
                    isOpaque = false
                    rows.forEach { add(buildRow(it)) }
                },
            )
        }
        return section.component
    }

    /**
     * What the header of the builds says: how many of the latest push's builds are in each state, the worst first, with
     * the icon and colour of the worst; the builds of earlier pushes are only counted, whatever became of them. Its
     * details name the builds that failed or were stopped. Null without any builds.
     */
    fun buildsStatus(rows: List<BuildRow>): SectionStatus? {
        if (rows.isEmpty()) return null
        val current = rows.filter { it.current }.groupBy { it.state }
        val states = listOf(BuildState.FAILED, BuildState.STOPPED, BuildState.INPROGRESS, BuildState.UNKNOWN, BuildState.SUCCESSFUL).filter { it in current }
        val counts = states.map { state ->
            val key = when (state) {
                BuildState.FAILED -> "builds.failed"
                BuildState.STOPPED -> "builds.stopped"
                BuildState.INPROGRESS -> "builds.in.progress"
                BuildState.UNKNOWN -> "builds.unknown"
                BuildState.SUCCESSFUL -> "builds.passed"
            }
            UiDetailsBundle.message(key, current.getValue(state).size)
        }
        val earlier = rows.count { !it.current }
        val worst = states.firstOrNull()
        return SectionStatus(
            text = (counts + listOfNotNull(earlier.takeIf { it > 0 }?.let { UiDetailsBundle.message("builds.earlier", it) })).joinToString(", "),
            icon = worst?.let(ReviewIcons::of),
            severity = when (worst) {
                BuildState.FAILED -> SectionStatus.Severity.ERROR
                BuildState.STOPPED -> SectionStatus.Severity.WARNING
                else -> SectionStatus.Severity.NORMAL
            },
            details = listOf(BuildState.FAILED, BuildState.STOPPED).flatMap { state ->
                current[state].orEmpty().map { UiDetailsBundle.message("builds.detail", it.name, buildStateText(state)) }
            },
        )
    }

    /** One build: state icon, name and description shown literally, and its link when it is an http or https address. */
    fun buildRow(row: BuildRow): JComponent {
        val text = SimpleColoredComponent().apply {
            icon = ReviewIcons.of(row.state)
            append(row.name, if (row.current) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
            // In the colour the header names it in; a build of an earlier push is no trouble now.
            val failed = row.current && row.state == BuildState.FAILED
            append("  " + buildStateText(row.state), if (failed) SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, NamedColorUtil.getErrorForeground()) else SimpleTextAttributes.GRAYED_ATTRIBUTES)
            row.description?.let { append("  $it", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
            if (!row.current) append("  " + UiDetailsBundle.message("builds.earlier.push"), SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
        return JPanel(HorizontalLayout(6)).apply {
            isOpaque = false
            add(text)
            row.url?.let { url ->
                add(ActionLink(UiDetailsBundle.message("builds.open")) { openLink(url) }.apply { toolTipText = tooltipText(url) { (shown) -> shown } })
            }
        }
    }

    @Nls
    fun buildStateText(state: BuildState): String = when (state) {
        BuildState.SUCCESSFUL -> UiDetailsBundle.message("build.state.successful")
        BuildState.FAILED -> UiDetailsBundle.message("build.state.failed")
        BuildState.INPROGRESS -> UiDetailsBundle.message("build.state.in.progress")
        BuildState.STOPPED -> UiDetailsBundle.message("build.state.stopped")
        BuildState.UNKNOWN -> UiDetailsBundle.message("build.state.unknown")
    }

    // ---- commits and files ----

    private fun commits(cs: CoroutineScope, vm: PullRequestDetailsViewModel): JComponent =
        CommitsChooser.create(cs, CommitsModel(cs, vm), vm)

    /** What to say when the tree does not show every changed file: the view's own limit, or the server's. */
    private fun filesNotice(value: ChangedFilesContent): @Nls String? = when {
        value.truncated -> UiDetailsBundle.message("files.truncated", value.files.size, value.total)
        value.cutShort -> UiDetailsBundle.message("files.cut.short", value.total)
        else -> null
    }

    private fun filesTree(project: Project, cs: CoroutineScope, vm: PullRequestDetailsViewModel, content: StateFlow<ChangedFilesContent>, context: DetailsViewContext): JComponent {
        val actions = ActionManager.getInstance()
        val group = actions.getAction(PullRequestDetailsDataKeys.CHANGED_FILES_TOOLBAR) as? ActionGroup ?: DefaultActionGroup()
        val toolbar = actions.createActionToolbar(PullRequestDetailsDataKeys.CHANGED_FILES_PLACE, group, true)
        val panel = ChangedFilesPanel().apply { viewed = context.markers as? ViewedFileMarks }
        // Starts following the project's checkout, so opening a selected file in the editor finds it at once.
        CurrentBranchState.getInstance(project).state
        val notice = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        val grouping = vm.treeMode.map(ChangeListModel::groupingOf).stateIn(cs, SharingStarted.Eagerly, ChangeListModel.groupingOf(vm.treeMode.value))
        val treeHolder = Wrapper()
        // The framework's tree takes a new grouping silently, so the tree is built again when the layout changes.
        cs.bindChild(combine(content, vm.treeMode, ::Pair), treeHolder) { scope, (value, _) ->
            val limited = filesNotice(value)
            notice.text = limited.orEmpty()
            notice.toolTipText = limited
            notice.isVisible = limited != null
            val model = ChangeListModel(project, value, vm, grouping)
            val progress = MarkersTreeModel(scope, context.markers, model.files)
            val tree = CodeReviewChangeListComponentFactory.createIn(scope, model, progress, UiDetailsBundle.message("files.empty"))
            PopupHandler.installPopupMenu(tree, PullRequestDetailsDataKeys.CHANGED_FILES_POPUP, PullRequestDetailsDataKeys.CHANGED_FILES_PLACE)
            panel.model = model
            ScrollPaneFactory.createScrollPane(tree, true)
        }
        val top = JPanel(BorderLayout()).apply {
            isOpaque = false
            toolbar.targetComponent = this
            add(toolbar.component, BorderLayout.WEST)
            add(notice, BorderLayout.CENTER)
        }
        return panel.apply {
            isOpaque = false
            add(top, BorderLayout.NORTH)
            add(treeHolder, BorderLayout.CENTER)
        }
    }

    // ---- parts and slots ----

    /**
     * A part of the view: a loading line until the first value, an error with retry when the latest load failed, and
     * [content] from the first value on, built once and given the part's later values. With [hangs] the content starts in
     * the margin of the [HangingLayout] the part is in.
     */
    fun <T : Any> section(cs: CoroutineScope, part: StateFlow<DetailsPart<T>>, retry: () -> Unit, hangs: Boolean = false, content: (CoroutineScope, StateFlow<T>) -> JComponent): JComponent {
        val loading = JBLabel(UiDetailsBundle.message("part.loading"), AnimatedIcon.Default(), SwingConstants.LEFT).apply {
            foreground = UIUtil.getContextHelpForeground()
        }
        val errors = ErrorPanel.create(cs, part.map { it.error }, PartError::message, PartError::details) {
            object : AbstractAction(UiDetailsBundle.message("part.retry")) {
                override fun actionPerformed(e: ActionEvent?) = retry()
            }
        }
        val holder = Wrapper().apply { isOpaque = false }
        val values = MutableStateFlow<T?>(null)
        cs.bind(part) { value ->
            loading.isVisible = value.loading && value.value == null
            value.value?.let { values.value = it }
        }
        cs.launch(Dispatchers.EDT) {
            val first = values.filterNotNull().first()
            val latest = values.filterNotNull().stateIn(cs, SharingStarted.Eagerly, first)
            holder.setContent(content(cs, latest))
            holder.revalidate()
            holder.repaint()
        }
        return JPanel(HangingLayout(2)).apply {
            isOpaque = false
            add(loading)
            add(errors)
            add(holder)
            if (hangs) {
                border = JBUI.Borders.emptyLeft(HangingLayout.MARGIN)
                hangingInMargin()
                holder.hangingInMargin()
            }
        }
    }

    private fun slotComponents(cs: CoroutineScope, context: DetailsSlotContext, slot: DetailsSlot): List<JComponent> =
        PullRequestDetailsSlotProvider.EP_NAME.extensionList.mapNotNull { provider ->
            try {
                provider.create(slot, cs, context)
            } catch (e: Exception) {
                if (e is ControlFlowException || e is CancellationException) throw e
                LOG.warn("A details slot provider failed for slot $slot", LoggedFailure(e))
                null
            }
        }
}
