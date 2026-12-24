package org.willcodes.bitbrains.ui.list.impl

import com.intellij.collaboration.ui.codereview.list.NamedCollection
import com.intellij.collaboration.ui.codereview.list.ReviewListComponentFactory
import com.intellij.collaboration.ui.codereview.list.ReviewListItemPresentation
import com.intellij.collaboration.ui.codereview.list.ReviewListUtil
import com.intellij.collaboration.ui.codereview.list.TagPresentation
import com.intellij.collaboration.ui.codereview.list.UserPresentation
import com.intellij.collaboration.ui.icon.IconsProvider
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.project.Project
import com.intellij.ui.CollectionListModel
import com.intellij.ui.PopupHandler
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.account.BitbucketSignIn
import org.willcodes.bitbrains.ui.actions.PullRequestActionDataKeys
import org.willcodes.bitbrains.ui.actions.PullRequestActionIds
import org.willcodes.bitbrains.ui.avatar.AvatarIcons
import org.willcodes.bitbrains.ui.icons.ReviewIcons
import org.willcodes.bitbrains.ui.list.ListHeader
import org.willcodes.bitbrains.ui.list.ListNotice
import org.willcodes.bitbrains.ui.list.ListProblem
import org.willcodes.bitbrains.ui.list.PullRequestListViewModel
import org.willcodes.bitbrains.ui.list.PullRequestRow
import org.willcodes.bitbrains.ui.list.ReviewSummary
import org.willcodes.bitbrains.ui.list.UiListBundle
import org.willcodes.bitbrains.ui.text.ErrorPanel
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.inlineLabelText
import org.willcodes.bitbrains.ui.text.labelAndTooltipText
import org.willcodes.bitbrains.ui.text.labelText
import java.awt.BorderLayout
import java.awt.GridBagLayout
import java.awt.event.ActionEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.Date
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

/** Id of the action that refreshes the pull request list. */
internal const val REFRESH_ACTION_ID: String = "BitBrains.List.Refresh"

private const val AVATAR_SIZE = 20

/** The place of the list's context menu. */
internal const val LIST_POPUP_PLACE: String = "BitBrains.List.Popup"

/** The space between the search field and the actions beside it. */
private const val SEARCH_ACTIONS_GAP = 5

/** Builds the list component; it only renders the view model's state and forwards the user's input. */
internal object PullRequestListPanel {
    fun create(project: Project, cs: CoroutineScope, vm: PullRequestListViewModel, onOpen: (PullRequest) -> Unit): JComponent {
        val icons = AvatarIcons.getInstance().provider
        val model = CollectionListModel<PullRequestRow>()
        val list = ReviewListComponentFactory(model).create { row -> presentation(row, icons) }
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        installOpening(list, onOpen)
        installContextMenu(list)
        val reportVisible = { vm.showingRows(visibleRows(list)) }
        cs.bind(vm.rows) { rows ->
            model.replaceAll(rows)
            // The list is laid out again only after this event; the rows on screen are known then.
            SwingUtilities.invokeLater(reportVisible)
        }
        cs.bind(vm.emptyText) { text -> list.emptyText.text = text }

        val scroll = ReviewListUtil.wrapWithLazyVerticalScroll(cs, list) { vm.loadMore() }
        scroll.viewport.addChangeListener { reportVisible() }
        val progress = JProgressBar().apply {
            isIndeterminate = true
            isVisible = false
        }
        cs.bind(vm.loading) { progress.isVisible = it }

        val toolbar = ActionManager.getInstance().createActionToolbar(
            ActionPlaces.TOOLWINDOW_CONTENT,
            DefaultActionGroup(listOf(REFRESH_ACTION_ID, OPEN_ON_BITBUCKET_ACTION_ID).map(ActionManager.getInstance()::getAction)),
            true,
        ).apply {
            targetComponent = list
            component.isOpaque = false
            component.border = JBUI.Borders.empty()
        }
        val search = withActionsBesideTheField(PullRequestSearchPanelFactory(vm.search, vm).create(cs), toolbar.component)
        val errors = ErrorPanel.create(cs, vm.problem, ListProblem::message, ListProblem::details) { problemAction(project, vm, it) }

        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(notices(project, cs, vm))
            add(search)
            add(errors)
            add(progress)
        }
        return SelectionDataPanel(list) { vm.header.value?.account }.apply {
            add(top, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }
    }

    /**
     * The pull request actions on a right click: the row under the pointer is selected first, so the menu is about it.
     * The menu shows nothing for a click outside the rows.
     */
    fun installContextMenu(list: JBList<PullRequestRow>) {
        list.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = selectUnderPointer(e)

            override fun mouseReleased(e: MouseEvent) = selectUnderPointer(e)

            private fun selectUnderPointer(e: MouseEvent) {
                if (!e.isPopupTrigger && !SwingUtilities.isRightMouseButton(e)) return
                val index = list.locationToIndex(e.point)
                if (index >= 0 && list.getCellBounds(index, index)?.contains(e.point) == true) list.selectedIndex = index
                else list.clearSelection()
            }
        })
        PopupHandler.installPopupMenu(list, PullRequestActionIds.LIST_POPUP, LIST_POPUP_PLACE)
    }

    /**
     * The list's panel: gives the actions inside it the selected pull request's review key (the account of the list's
     * target, and the pull request) and the pull request as listed.
     */
    class SelectionDataPanel(private val list: JBList<PullRequestRow>, private val account: () -> AccountId?) : JPanel(BorderLayout()), UiDataProvider {
        override fun uiDataSnapshot(sink: DataSink) {
            val pr = list.selectedValue?.pullRequest ?: return
            val id = account() ?: return
            sink[GitDataKeys.REVIEW_KEY] = ReviewKey(id, pr.id)
            sink[PullRequestActionDataKeys.PULL_REQUEST] = pr
        }
    }

    /**
     * [search] with [actions] at the end of the search field's own row, centred on the field. The review framework's
     * search panel has the field in its centre and the filters below it; the actions join the field, so they line up
     * with it rather than with the whole panel. If the panel is laid out differently, the actions go beside all of it.
     */
    fun withActionsBesideTheField(search: JComponent, actions: JComponent): JComponent {
        val layout = search.layout as? BorderLayout
        val field = layout?.getLayoutComponent(BorderLayout.CENTER)
        val centred = JPanel(GridBagLayout()).apply {
            isOpaque = false
            add(actions)
        }
        if (field == null) {
            return JPanel(BorderLayout()).apply {
                isOpaque = false
                add(search, BorderLayout.CENTER)
                add(centred, BorderLayout.EAST)
            }
        }
        search.remove(field)
        val row = JPanel(BorderLayout(JBUI.scale(SEARCH_ACTIONS_GAP), 0)).apply {
            isOpaque = false
            add(field, BorderLayout.CENTER)
            add(centred, BorderLayout.EAST)
        }
        search.add(row, BorderLayout.CENTER)
        return search
    }

    /**
     * The line above the search, shown only when something needs saying: the account must sign in again (with the
     * way to do so), or the project has several Bitbucket remotes and the list shows the first. The account in use
     * is named in the tool window's options menu instead.
     */
    private fun notices(project: Project, cs: CoroutineScope, vm: PullRequestListViewModel): JComponent {
        val panel = JPanel(VerticalLayout(2)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, 10, 0, 10)
            isVisible = false
        }
        cs.bind(vm.notices) { notices ->
            panel.removeAll()
            notices.forEach { panel.add(noticeLine(project, vm, it)) }
            panel.isVisible = notices.isNotEmpty()
            panel.revalidate()
            panel.repaint()
        }
        return panel
    }

    /**
     * One notice: its icon, its text wrapping to the panel's width (the whole text also as tooltip), and below it the
     * way to act on it, if any.
     */
    fun noticeLine(project: Project, vm: PullRequestListViewModel, notice: ListNotice): JComponent {
        val text = JBTextArea(notice.text).apply {
            isEditable = false
            isFocusable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = JBUI.Borders.empty()
            font = JBUI.Fonts.label()
            foreground = if (notice is ListNotice.SignInAgain) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
            toolTipText = OutsideText.html(notice.text)
            accessibleContext.accessibleName = notice.text
        }
        val icon = JBLabel(if (notice is ListNotice.SignInAgain) AllIcons.General.Warning else AllIcons.General.Information).apply {
            verticalAlignment = SwingConstants.TOP
        }
        val body = JPanel(VerticalLayout(2)).apply {
            isOpaque = false
            add(text)
            if (notice is ListNotice.SignInAgain) {
                add(ActionLink(UiListBundle.message("notice.signin.action")) { vm.header.value?.let { reauthenticate(project, it, vm) } })
            }
        }
        return JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(icon, BorderLayout.WEST)
            add(body, BorderLayout.CENTER)
        }
    }

    /** The pull requests of the rows at least partly on screen. */
    private fun visibleRows(list: JBList<PullRequestRow>): Set<PrId> {
        val first = list.firstVisibleIndex
        val last = list.lastVisibleIndex
        if (first < 0 || last < first) return emptySet()
        return (first..minOf(last, list.model.size - 1)).mapTo(HashSet()) { list.model.getElementAt(it).pullRequest.id }
    }

    /** A single click only selects a row; a double click on a row, or Enter on the selected row, opens it. */
    fun installOpening(list: JBList<PullRequestRow>, onOpen: (PullRequest) -> Unit) {
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.clickCount != 2 || e.isPopupTrigger) return
                val index = list.locationToIndex(e.point)
                if (index < 0 || list.getCellBounds(index, index)?.contains(e.point) != true) return
                list.model.getElementAt(index)?.let { onOpen(it.pullRequest) }
                e.consume()
            }
        })
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode != KeyEvent.VK_ENTER || e.modifiersEx != 0) return
                list.selectedValue?.let { onOpen(it.pullRequest) }
                e.consume()
            }
        })
    }

    private fun presentation(row: PullRequestRow, icons: IconsProvider<User>): ReviewListItemPresentation =
        ReviewListItemPresentation.Simple(
            labelAndTooltipText(row.title),
            row.idText,
            Date.from(row.createdOn),
            user(row.author, icons),
            NamedCollection.create(UiListBundle.message("row.target.branch"), listOf(TagPresentation.Simple(labelText(row.targetBranch), null))),
            reviewStatus(row),
            row.buildState?.let { ReviewListItemPresentation.Status(ReviewIcons.of(it), row.buildTooltip().orEmpty()) },
            row.stateText(),
            NamedCollection.create(UiListBundle.message("row.reviewers"), row.reviewers.map { user(it.user, icons) }),
            null,
            row.commentCount.takeIf { it > 0 }?.let { ReviewListItemPresentation.CommentsCounter(it, row.commentsTooltip()) },
            row.unread?.let { !it },
        )

    private fun user(user: User, icons: IconsProvider<User>): UserPresentation =
        UserPresentation.Simple(inlineLabelText(user.nickname ?: user.displayName), inlineLabelText(user.displayName), icons.getIcon(user, AVATAR_SIZE))

    private fun reviewStatus(row: PullRequestRow): ReviewListItemPresentation.Status? {
        val icon = when (row.reviewSummary) {
            ReviewSummary.NO_REVIEWERS -> return null
            ReviewSummary.WAITING -> AllIcons.General.User
            ReviewSummary.APPROVED -> ReviewIcons.APPROVED
            ReviewSummary.CHANGES_REQUESTED -> ReviewIcons.CHANGES_REQUESTED
        }
        return ReviewListItemPresentation.Status(icon, row.reviewTooltip())
    }

    private fun reauthenticate(project: Project, header: ListHeader, vm: PullRequestListViewModel) {
        if (BitbucketSignIn.reauthenticate(project, header.account) != null) vm.retry()
    }

    /** What can be done about [problem]. */
    private fun problemAction(project: Project, vm: PullRequestListViewModel, problem: ListProblem): Action = when (problem) {
        is ListProblem.Failed -> object : AbstractAction(UiListBundle.message("list.retry")) {
            override fun actionPerformed(e: ActionEvent?) = vm.retry()
        }
        is ListProblem.SignInAgain -> object : AbstractAction(UiListBundle.message("list.signin.again", problem.accountName)) {
            override fun actionPerformed(e: ActionEvent?) {
                if (BitbucketSignIn.reauthenticate(project, problem.account) != null) vm.retry()
            }
        }
    }
}
