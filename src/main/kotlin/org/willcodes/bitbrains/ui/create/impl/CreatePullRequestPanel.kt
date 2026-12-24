package org.willcodes.bitbrains.ui.create.impl

import com.intellij.collaboration.ui.codereview.changes.CodeReviewChangeListComponentFactory
import com.intellij.collaboration.ui.codereview.create.CodeReviewTitleDescriptionComponentFactory
import com.intellij.collaboration.util.RefComparisonChange
import com.intellij.icons.AllIcons
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.util.NlsSafe
import com.intellij.openapi.vcs.changes.ui.VcsTreeModelData
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.ClientProperty
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.compat.collab.bindChild
import org.willcodes.bitbrains.core.data.FileChanges
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.comment.IconControls
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.NoImages
import org.willcodes.bitbrains.ui.comment.ShrinkingRow
import org.willcodes.bitbrains.ui.comment.WrappingRow
import org.willcodes.bitbrains.ui.comment.fullTextTooltip
import org.willcodes.bitbrains.ui.create.BranchesState
import org.willcodes.bitbrains.ui.create.CreatePullRequestTexts
import org.willcodes.bitbrains.ui.create.CreatePullRequestViewModel
import org.willcodes.bitbrains.ui.create.CreateState
import org.willcodes.bitbrains.ui.create.ExistingCheck
import org.willcodes.bitbrains.ui.create.PreviewState
import org.willcodes.bitbrains.ui.create.ReviewerSearch
import org.willcodes.bitbrains.ui.create.ShownFiles
import org.willcodes.bitbrains.ui.create.SourceChoice
import org.willcodes.bitbrains.ui.create.SourceStatus
import org.willcodes.bitbrains.ui.create.UiCreateBundle
import org.willcodes.bitbrains.ui.list.FilterChooser
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.util.Date
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JViewport
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import javax.swing.SwingConstants

/**
 * The create view, top to bottom: the form (branches with Refresh at the far right, then the title and description
 * card, reviewers and options), the card of commits and changed files, and the bar with the create buttons, which stays
 * at the bottom whatever the height. The form scrolls on its own, so the commits and files card is always on screen
 * below it. Selecting a commit lists only its changed files and shows its message and details, as the IDE's git log
 * does; with no commit selected every changed file is listed.
 *
 * Every text from Bitbucket or git is shown literally; all state comes from the view model, bound on the UI thread for
 * the life of [cs].
 */
internal class CreatePullRequestPanel(private val project: Project, private val cs: CoroutineScope, private val vm: CreatePullRequestViewModel) {
    val component: JComponent by lazy { build() }

    /** The component that takes the focus when the view opens: the title editor. */
    var preferredFocus: JComponent? = null
        private set

    private fun build(): JComponent {
        val formScroll = ScrollPaneFactory.createScrollPane(FormPanel(form()), true).apply {
            name = FORM_SCROLL_NAME
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        val splitter = OnePixelSplitter(true, "BitBrains.Create.Form.Splitter", FORM_PROPORTION).apply {
            firstComponent = formScroll
            secondComponent = JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(GAP, SIDE_MARGIN)
                add(card(preview(), PREVIEW_CARD_NAME), BorderLayout.CENTER)
            }
        }
        return JPanel(BorderLayout()).apply {
            add(splitter, BorderLayout.CENTER)
            add(createBar(), BorderLayout.SOUTH)
        }
    }

    // ---- form ----

    // While the chooser of one of these is open, a click on another opens that one at once.
    private val sourceLink = ActionLink(UiCreateBundle.message("choose.branch")) { chooseSource(it.source as JComponent) }.withHtmlDisabled().apply { setDropDownLinkIcon() }
    private val targetLink = ActionLink(UiCreateBundle.message("choose.branch")) { chooseTarget(it.source as JComponent) }.withHtmlDisabled().apply { setDropDownLinkIcon() }
    private val addReviewerLink = ActionLink(UiCreateBundle.message("reviewers.add"))

    /**
     * The branches above, the reviewers and options below, and the title and description card between them, taking
     * the height that is left: when the form's part of the view is short the card shrinks, so every row stays on
     * screen. Only below the card's least height does the form scroll.
     */
    private fun form(): JComponent = JPanel(BorderLayout(0, JBUI.scale(GAP))).apply {
        FilterChooser.group(listOf(sourceLink, targetLink, addReviewerLink))
        border = JBUI.Borders.empty(GAP, SIDE_MARGIN)
        add(JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            add(branchesRow())
            add(sourceStatusRow())
            add(branchesNote())
        }, BorderLayout.NORTH)
        add(card(titleAndDescription(), TITLE_CARD_NAME).apply { minimumSize = JBUI.size(0, TITLE_CARD_MIN_HEIGHT) }, BorderLayout.CENTER)
        add(JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            name = FORM_BOTTOM_NAME
            add(reviewersRow())
            options()?.let { add(it) }
            add(existingRow())
        }, BorderLayout.SOUTH)
    }

    /** The form in its scroll pane: as tall as the view while that is at least the form's least height, else scrolled. */
    private class FormPanel(content: JComponent) : JPanel(BorderLayout()), Scrollable {
        init {
            isOpaque = false
            add(content, BorderLayout.CENTER)
        }

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(SCROLL_UNIT)

        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
            if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

        override fun getScrollableTracksViewportWidth(): Boolean = true

        override fun getScrollableTracksViewportHeight(): Boolean = (parent as? JViewport)?.let { it.height >= minimumSize.height } ?: false

        // Scrolled (the view shorter than the form's least height), the form keeps that least height, so the card does
        // not grow back to its full height the moment the form starts to scroll.
        override fun getPreferredSize(): Dimension {
            val preferred = super.getPreferredSize()
            val viewport = parent as? JViewport ?: return preferred
            val least = minimumSize.height
            return if (viewport.height in 1 until least) Dimension(preferred.width, least) else preferred
        }
    }

    /**
     * From and Into on the left, Refresh as an icon button at the far right. Where there is no room for both branches in
     * full, Into gets a line of its own, and a name too long for its line is cut.
     */
    private fun branchesRow(): JComponent {
        cs.bind(vm.source) { branch -> showBranch(sourceLink, branch?.name) }
        cs.bind(vm.target) { name -> showBranch(targetLink, name) }
        val refresh = refreshButton()
        val branches = WrappingRow(JBUI.scale(GAP), lineHeight = refresh.preferredSize.height).apply {
            for ((label, link) in listOf("label.from" to sourceLink, "label.into" to targetLink)) {
                add(ShrinkingRow(JBUI.scale(GAP), listOf(JBLabel(UiCreateBundle.message(label)), link), shrinking = listOf(link)))
            }
        }
        return JPanel(BorderLayout(JBUI.scale(GAP), 0)).apply {
            isOpaque = false
            add(branches, BorderLayout.CENTER)
            // Beside the first line, however many there are.
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(refresh, BorderLayout.NORTH)
            }, BorderLayout.EAST)
        }
    }

    /** [name] as it is on [link], which reads no markup, and in full in its tooltip, as the form may be too narrow for it. */
    private fun showBranch(link: ActionLink, name: String?) {
        link.text = name?.let(::plain) ?: UiCreateBundle.message("choose.branch")
        link.toolTipText = name?.let { fullTextTooltip(it) }
    }

    private fun refreshButton(): JComponent {
        val action = object : DumbAwareAction(UiCreateBundle.message("button.refresh"), UiCreateBundle.message("button.refresh.description"), AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = vm.refresh()
        }
        return ActionButton(action, action.templatePresentation.clone(), ActionPlaces.TOOLWINDOW_CONTENT, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE).apply {
            name = REFRESH_BUTTON_NAME
            // For the keyboard, as nothing else here refreshes.
            isFocusable = true
        }
    }

    private fun sourceStatusRow(): JComponent {
        val label = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        val push = ActionLink(UiCreateBundle.message("button.push")) { vm.push() }
        val row = ShrinkingRow(JBUI.scale(GAP), listOf(label, push), shrinking = listOf(label))
        cs.bind(vm.sourceStatus) { status ->
            val text = CreatePullRequestTexts.sourceStatus(status)
            val warn = status is SourceStatus.NotPushed || status is SourceStatus.Differs
            val canPush = (status as? SourceStatus.NotPushed)?.canPush == true || (status as? SourceStatus.Differs)?.canPush == true
            label.text = text.orEmpty()
            label.toolTipText = CreatePullRequestTexts.sourceStatusTooltip(status)
            push.toolTipText = label.toolTipText
            label.icon = when {
                status == SourceStatus.Unknown -> AnimatedIcon.Default()
                warn -> AllIcons.General.Warning
                else -> null
            }
            push.isVisible = canPush
            row.isVisible = text != null
        }
        return row
    }

    private fun branchesNote(): JComponent {
        val label = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        cs.bind(vm.targetBranches) { state ->
            label.text = when (state) {
                BranchesState.Loading -> UiCreateBundle.message("branches.loading")
                is BranchesState.Loaded -> ""
                is BranchesState.Failed -> state.error.message
            }
            label.toolTipText = fullTextTooltip(label.text)
            label.foreground = if (state is BranchesState.Failed) UIUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
            label.isVisible = label.text.isNotEmpty()
        }
        return label
    }

    private fun titleAndDescription(): JComponent {
        val model = TitleDescriptionModel(vm)
        val title = CodeReviewTitleDescriptionComponentFactory.createTitleEditorIn(project, cs, model, UiCreateBundle.message("title.placeholder"))
        val description = CodeReviewTitleDescriptionComponentFactory.createDescriptionEditorIn(project, cs, model, UiCreateBundle.message("description.placeholder"))
        preferredFocus = title.contentComponent
        return CodeReviewTitleDescriptionComponentFactory.createIn(cs, model, title, description).apply {
            preferredSize = JBUI.size(TITLE_CARD_WIDTH, TITLE_CARD_HEIGHT)
            val writing = generateSequence<Component>(description.component) { it.parent }.first { it.parent === this }
            add(previewToggle(this, writing), BorderLayout.SOUTH)
        }
    }

    /** "Preview" under the description: while it is on, the description shows rendered in [card] in place of [writing], its editor. */
    private fun previewToggle(card: JPanel, writing: Component): JComponent {
        val toggle = JBCheckBox(UiCreateBundle.message("description.preview")).apply {
            name = DESCRIPTION_PREVIEW_NAME
            isOpaque = false
        }
        val shown = MutableStateFlow(false)
        val rendered = Wrapper().apply { isOpaque = false }
        val scroll = ScrollPaneFactory.createScrollPane(FormPanel(rendered), true).apply {
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            isOpaque = false
            viewport.isOpaque = false
            viewportBorder = JBUI.Borders.empty(0, SIDE_MARGIN)
        }
        // Nothing is fetched for a text that is not sent yet, not even the server's own images.
        val context = CommentViewContext(images = NoImages, loadsImages = false)
        cs.bindChild(combine(shown, vm.description, vm.reviewers) { on, text, people -> if (on) text to people else null }.distinctUntilChanged(), rendered) { scope, content ->
            when {
                content == null -> JPanel().apply { isOpaque = false }
                content.first.isBlank() -> JBLabel(UiCreateBundle.message("description.preview.empty")).apply {
                    foreground = UIUtil.getContextHelpForeground()
                    verticalAlignment = SwingConstants.TOP
                }
                else -> CommentComponents.body(scope, content.first, MentionDirectory.of(content.second), context)
            }
        }
        toggle.addActionListener {
            shown.value = toggle.isSelected
            card.remove(if (toggle.isSelected) writing else scroll)
            card.add(if (toggle.isSelected) scroll else writing, BorderLayout.CENTER)
            card.revalidate()
            card.repaint()
        }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, SIDE_MARGIN - CHECKBOX_INSET, GAP / 2, SIDE_MARGIN)
            add(toggle, BorderLayout.WEST)
        }
    }

    /** The reviewers and, last, "Add reviewer", on as many lines as they need. */
    private fun reviewersRow(): JComponent {
        val people = WrappingRow(JBUI.scale(GAP), label = JBLabel(UiCreateBundle.message("label.reviewers")), lineHeight = JBUI.scale(IconControls.SIZE)).apply { add(addReviewerLink) }
        var chips = emptyList<JComponent>()
        val note = reviewersNote
        addReviewerLink.addActionListener { chooseReviewer(addReviewerLink) }
        cs.bind(vm.reviewers) { reviewers ->
            // The link stays where it is in the row, so it keeps the focus.
            chips.forEach(people::remove)
            chips = reviewers.map(::chip).ifEmpty { listOf(JBLabel(UiCreateBundle.message("reviewers.none")).apply { foreground = UIUtil.getContextHelpForeground() }) }
            chips.forEach { people.add(it, people.componentCount - 1) }
            people.revalidate()
            people.repaint()
        }
        cs.bind(vm.reviewerSearch, ::showReviewerSearch)
        return JPanel(VerticalLayout(2)).apply {
            isOpaque = false
            name = REVIEWERS_ROW_NAME
            add(people)
            add(note)
        }
    }

    /** Below the reviewers: that the people to choose from are being read, or why they cannot be. */
    private val reviewersNote = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }

    private fun showReviewerSearch(search: ReviewerSearch) {
        reviewersNote.text = (search as? ReviewerSearch.Unavailable)?.error?.message.orEmpty()
        reviewersNote.toolTipText = fullTextTooltip(reviewersNote.text)
        reviewersNote.isVisible = reviewersNote.text.isNotEmpty()
    }

    private fun chip(user: User): JComponent {
        val name = plainLabel(CreatePullRequestTexts.userName(user)).apply { toolTipText = fullTextTooltip(text) }
        val remove = IconControls.button(IconControls.DISMISS, UiCreateBundle.message("reviewers.remove")) { vm.removeReviewer(user) }.apply {
            // Named for the reviewer, as every chip has the same control.
            IconControls.describe(this, UiCreateBundle.message("reviewers.remove.name", CreatePullRequestTexts.user(user)), UiCreateBundle.message("reviewers.remove"))
        }
        return ShrinkingRow(JBUI.scale(2), listOf(name, remove), shrinking = listOf(name))
    }

    /** The "close source branch" option; null where a new pull request cannot ask for it. */
    private fun options(): JComponent? {
        if (!vm.offersCloseSourceBranch) return null
        val close = JBCheckBox(UiCreateBundle.message("option.close.source")).apply { isOpaque = false }
        close.addActionListener { vm.setCloseSourceBranch(close.isSelected) }
        cs.bind(vm.closeSourceBranch) { close.isSelected = it }
        return close
    }

    private fun existingRow(): JComponent {
        val label = JBLabel().apply { icon = AllIcons.General.Information }
        val title = JBLabel()
        val open = ActionLink(UiCreateBundle.message("existing.open")) { vm.openExisting() }
        val retry = ActionLink(UiCreateBundle.message("existing.failed.retry")) { vm.retryExisting() }
        val row = JPanel(HorizontalLayout(GAP)).apply {
            isOpaque = false
            add(label)
            add(title)
            add(open)
            add(retry)
        }
        cs.bind(vm.existingCheck) { check ->
            val found = (check as? ExistingCheck.Known)?.found
            row.isVisible = check is ExistingCheck.Checking || check is ExistingCheck.Failed || found != null
            title.isVisible = found != null
            open.isVisible = found != null
            retry.isVisible = check is ExistingCheck.Failed
            label.foreground = if (check is ExistingCheck.Failed) UIUtil.getErrorForeground() else UIUtil.getLabelForeground()
            when {
                check is ExistingCheck.Checking -> {
                    label.icon = AnimatedIcon.Default()
                    label.text = UiCreateBundle.message("existing.checking")
                }
                check is ExistingCheck.Failed -> {
                    label.icon = AllIcons.General.Error
                    label.text = check.error.message
                }
                found != null -> {
                    label.icon = AllIcons.General.Information
                    label.text = UiCreateBundle.message(if (found.sameTarget) "existing.same" else "existing.other")
                    title.text = CreatePullRequestTexts.line("#${found.pullRequest.id.number} ${found.pullRequest.title}")
                    title.toolTipText = fullTextTooltip(found.pullRequest.title)
                }
            }
            label.toolTipText = label.text.takeIf { row.isVisible }?.let { fullTextTooltip(it) }
        }
        return row
    }

    // ---- create bar ----

    /**
     * The bar at the bottom: why creating is not possible yet (or why it failed) on the left, and on the right
     * "Create as Draft" beside the main "Create Pull Request", which is the default (blue) button.
     */
    private fun createBar(): JComponent {
        val create = JButton(UiCreateBundle.message("button.create")).apply {
            name = CREATE_BUTTON_NAME
            ClientProperty.put(this, DarculaButtonUI.DEFAULT_STYLE_KEY, true)
        }
        val draft = JButton(UiCreateBundle.message("button.create.draft")).apply {
            name = DRAFT_BUTTON_NAME
            toolTipText = UiCreateBundle.message("button.create.draft.tooltip")
        }
        // As tall as a line also without a text, so nothing moves when a message comes or goes.
        val message = object : JBLabel() {
            override fun getPreferredSize(): Dimension =
                super.getPreferredSize().let { Dimension(it.width, maxOf(it.height, insets.top + getFontMetrics(font).height + insets.bottom)) }
        }.apply { name = CREATE_MESSAGE_NAME }
        val buttons = JPanel(HorizontalLayout(GAP)).apply {
            isOpaque = false
            add(draft)
            add(create)
        }
        val bar = CreateBar(message, buttons)
        create.addActionListener { vm.create(asDraft = false) }
        draft.addActionListener { vm.create(asDraft = true) }
        cs.bind(combine(vm.problems, vm.createState, ::Pair)) { (problems, state) ->
            // The button that started the request says it is creating, as the state tells.
            val creatingDraft = when (state) {
                is CreateState.Creating -> state.asDraft
                is CreateState.Created -> state.asDraft
                else -> null
            }
            create.isEnabled = problems.isEmpty() && creatingDraft == null
            draft.isEnabled = create.isEnabled
            create.text = UiCreateBundle.message(if (creatingDraft == false) "button.creating" else "button.create")
            draft.text = UiCreateBundle.message(if (creatingDraft == true) "button.creating" else "button.create.draft")
            if (state is CreateState.Failed) {
                message.text = state.error.message
                message.foreground = UIUtil.getErrorForeground()
            } else {
                message.text = problems.firstNotNullOfOrNull(CreatePullRequestTexts::problem).orEmpty()
                message.foreground = UIUtil.getContextHelpForeground()
            }
            message.toolTipText = fullTextTooltip(message.text)
            bar.placeMessage(usualNames = creatingDraft == null)
        }
        return bar
    }

    /**
     * [message] beside [buttons], cut where it is too long, or on a line of its own above them where hardly any of it would
     * show beside them. Which of the two follows from the bar's width alone, whatever the message says and also while
     * there is none, so the form above keeps its height.
     */
    private class CreateBar(private val message: JComponent, private val buttons: JComponent) : JPanel(BorderLayout(JBUI.scale(GAP), JBUI.scale(GAP))) {
        private var place = BorderLayout.CENTER
        private var usualNames = true
        private var buttonsWidth = 0

        init {
            name = CREATE_BAR_NAME
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(GAP, SIDE_MARGIN))
            add(message, place)
            add(buttons, BorderLayout.EAST)
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) = placeMessage(usualNames)
            })
        }

        /** Puts the message where it belongs. The buttons count as wide as under their [usualNames], also while one says it is creating. */
        fun placeMessage(usualNames: Boolean) {
            this.usualNames = usualNames
            if (usualNames || buttonsWidth == 0) buttonsWidth = buttons.preferredSize.width
            if (width == 0) return
            val room = width - insets.left - insets.right - buttonsWidth - JBUI.scale(GAP)
            val wanted = if (room >= JBUI.scale(LEAST_MESSAGE_WIDTH)) BorderLayout.CENTER else BorderLayout.NORTH
            if (wanted == place) return
            place = wanted
            remove(message)
            add(message, wanted)
            revalidate()
            repaint()
        }
    }

    // ---- choosers ----

    private fun chooseSource(owner: JComponent) = chooseBranch(owner, UiCreateBundle.message("choose.source"), vm.knownSources()) { vm.selectSource(it.branch) }

    private fun chooseTarget(owner: JComponent) =
        chooseBranch(owner, UiCreateBundle.message("choose.target"), vm.knownTargets().map(SourceChoice::onServer)) { vm.selectTarget(it.branch.remoteName, it.branch.remoteHash) }

    private var branchPopup: JBPopup? = null

    private fun chooseBranch(owner: JComponent, @Nls name: String, known: List<SourceChoice>, choose: (SourceChoice) -> Unit) {
        if (branchPopup?.isVisible == true) return
        closeReviewerChooser()
        val searches = Job(cs.coroutineContext[Job])
        val finder = BranchFinder(CoroutineScope(cs.coroutineContext + searches), name, known, vm::unlistedBranches, vm::findBranches)
        branchPopup = open(owner, finder.chooser, searches, choose)
    }

    /** Shows [chooser] below [owner]; closing it stops its [searches]. */
    private fun <T> open(owner: JComponent, chooser: FilterChooser<T>, searches: Job? = null, choose: (T) -> Unit): JBPopup =
        try {
            FilterChooser.open(RelativePoint.getSouthWestOf(owner), chooser, choose, closed = { searches?.cancel() })
        } catch (e: RuntimeException) {
            searches?.cancel()
            throw e
        }

    /** The reviewer chooser being prepared or shown; a second click while it is does nothing. */
    private var reviewerChooser: Job? = null
    private var reviewerPopup: JBPopup? = null

    /** Closes the reviewer chooser; one still waiting for the people to choose from does not open any more. */
    private fun closeReviewerChooser() {
        reviewerChooser?.takeIf { it.isActive }?.let {
            it.cancel()
            showReviewerSearch(vm.reviewerSearch.value)
        }
        reviewerPopup?.cancel()
    }

    private fun chooseReviewer(owner: JComponent) {
        if (reviewerChooser?.isActive == true || reviewerPopup?.isVisible == true) return
        branchPopup?.cancel()
        val note = reviewersNote
        if (vm.searchesReviewers) return findReviewer(owner)
        vm.loadReviewerSearch()
        reviewerChooser = cs.launch(Dispatchers.EDT) {
            note.text = UiCreateBundle.message("reviewers.loading")
            note.isVisible = true
            val search = vm.reviewerSearch.first { it is ReviewerSearch.Available || it is ReviewerSearch.Unavailable }
            note.text = (search as? ReviewerSearch.Unavailable)?.error?.message.orEmpty()
            note.isVisible = note.text.isNotEmpty()
            if (search !is ReviewerSearch.Available) return@launch
            val candidates = vm.reviewerCandidates("", limit = Int.MAX_VALUE)
            if (candidates.isEmpty()) {
                note.text = UiCreateBundle.message("reviewers.none.found")
                note.isVisible = true
                return@launch
            }
            val chooser = FilterChooser(
                name = UiCreateBundle.message("choose.reviewer"),
                items = candidates,
                text = CreatePullRequestTexts::userName,
                searchText = { listOfNotNull(it.displayName, it.nickname).joinToString(" ") },
                fixedWidth = ReviewerFinder.WIDTH,
            )
            reviewerPopup = open(owner, chooser, choose = vm::addReviewer)
        }
    }

    /** The chooser where the server is asked for the people whose name contains what is typed. */
    private fun findReviewer(owner: JComponent) {
        val searches = Job(cs.coroutineContext[Job])
        val finder = ReviewerFinder(CoroutineScope(cs.coroutineContext + searches), vm::findReviewers)
        reviewerPopup = open(owner, finder.chooser, searches, vm::addReviewer)
    }

    // ---- preview ----

    private fun preview(): JComponent {
        val holder = Wrapper()
        cs.bindChild(combine(vm.preview, vm.source, vm.target, ::Triple), holder) { scope, (state, source, target) ->
            when (state) {
                PreviewState.Waiting -> message(UiCreateBundle.message("preview.waiting"))
                PreviewState.Loading -> JBLabel(UiCreateBundle.message("preview.loading"), AnimatedIcon.Default(), SwingConstants.CENTER)
                PreviewState.NoChanges -> message(UiCreateBundle.message("preview.no.changes"))
                is PreviewState.Failed -> failed(state)
                is PreviewState.Ready -> ready(scope, state, source?.remoteName.orEmpty(), target.orEmpty())
            }
        }
        return holder
    }

    /**
     * A grey message that wraps to the width it is given. It insists on one line only: the height a wrapped text says it
     * needs follows the width it had last, so while the view is laid out it could take the form's whole room.
     */
    private fun message(text: String): JComponent = object : JBTextArea(text) {
        override fun getMinimumSize(): Dimension = Dimension(0, insets.top + getFontMetrics(font).height + insets.bottom)
    }.apply {
        isEditable = false
        isFocusable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty(GAP)
        font = JBUI.Fonts.label()
        foreground = UIUtil.getContextHelpForeground()
    }

    private fun failed(state: PreviewState.Failed): JComponent = JPanel(VerticalLayout(4)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(GAP)
        add(JBLabel(state.error.message).apply {
            foreground = UIUtil.getErrorForeground()
            toolTipText = fullTextTooltip(state.error.message)
        })
        add(JBLabel(state.error.details).apply {
            foreground = UIUtil.getContextHelpForeground()
            toolTipText = fullTextTooltip(state.error.details)
        })
        add(ActionLink(UiCreateBundle.message("preview.retry")) { vm.refresh() })
    }

    /**
     * Commits on the left with the selected commit's message and details below them; changed files on the right, all
     * of them or only the selected commit's. Escape, or "Show all changes", clears the selection.
     */
    private fun ready(scope: CoroutineScope, state: PreviewState.Ready, source: String, target: String): JComponent {
        val commits = JBList(state.commits).apply {
            name = COMMITS_LIST_NAME
            cellRenderer = CommitRenderer()
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            emptyText.text = UiCreateBundle.message("preview.no.changes")
        }
        // The list shows the view model's selection, and a selection in the list goes to the view model.
        scope.bind(vm.selectedCommit) { selected ->
            // Only the latest choice is shown: one overtaken by a newer click or key is not put back.
            if (selected != vm.selectedCommit.value) return@bind
            when {
                selected == null -> if (!commits.isSelectionEmpty) commits.clearSelection()
                commits.selectedValue != selected -> commits.setSelectedValue(selected, true)
            }
        }
        commits.addListSelectionListener { e ->
            if (!e.valueIsAdjusting) vm.selectCommit(commits.selectedValue)
        }
        commits.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode != KeyEvent.VK_ESCAPE || vm.selectedCommit.value == null) return
                vm.selectCommit(null)
                e.consume()
            }
        })

        val commitsHeader = header(UiCreateBundle.message("preview.commits.count", state.commits.size), if (state.commitsComplete) null else UiCreateBundle.message("preview.more.commits", state.commits.size))
        val commitsPanel = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(commitsHeader, BorderLayout.NORTH)
            add(OnePixelSplitter(true, "BitBrains.Create.Commits.Splitter", COMMITS_PROPORTION).apply {
                firstComponent = ScrollPaneFactory.createScrollPane(commits, true)
                secondComponent = commitDetails(scope)
            }, BorderLayout.CENTER)
        }
        val filesPanel = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(filesHeader(scope), BorderLayout.NORTH)
            add(files(scope, source, target), BorderLayout.CENTER)
        }
        return OnePixelSplitter(false, "BitBrains.Create.Preview.Splitter", 0.5f).apply {
            firstComponent = commitsPanel
            secondComponent = filesPanel
        }
    }

    /**
     * The selected commit's whole message, scrolling when it is long, and its author, date and hash at the bottom, which
     * stay in sight and wrap where the pane is narrow; a hint while none is selected.
     */
    private fun commitDetails(scope: CoroutineScope): JComponent {
        fun textArea(areaName: String) = JBTextArea().apply {
            name = areaName
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = JBUI.Borders.empty()
            font = JBUI.Fonts.label()
        }
        val text = textArea(COMMIT_MESSAGE_NAME)
        val details = textArea(COMMIT_DETAILS_NAME).apply { foreground = UIUtil.getContextHelpForeground() }
        val hint = JBLabel(UiCreateBundle.message("preview.commit.hint")).apply {
            name = COMMIT_HINT_NAME
            foreground = UIUtil.getContextHelpForeground()
            toolTipText = UiCreateBundle.message("preview.commit.hint")
        }
        val message = ScrollPaneFactory.createScrollPane(text, true).apply {
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            isOpaque = false
            viewport.isOpaque = false
        }
        scope.bind(vm.selectedCommit) { commit ->
            hint.isVisible = commit == null
            message.isVisible = commit != null
            text.isVisible = commit != null
            details.isVisible = commit != null
            text.text = commit?.let { OutsideText.block(it.message.trimEnd()) }.orEmpty()
            text.caretPosition = 0
            details.text = commit?.let(::commitLine).orEmpty()
        }
        // The divider above leaves room for a line of the message and all of the details.
        return object : JPanel(BorderLayout(0, JBUI.scale(GAP))) {
            override fun getMinimumSize(): Dimension {
                if (isMinimumSizeSet) return super.getMinimumSize()
                val line = text.getFontMetrics(text.font).height
                val gap = (layout as BorderLayout).vgap
                return Dimension(0, insets.top + line + gap + details.preferredSize.height + insets.bottom)
            }
        }.apply {
            name = COMMIT_PANE_NAME
            isOpaque = false
            border = JBUI.Borders.empty(GAP)
            add(hint, BorderLayout.NORTH)
            add(message, BorderLayout.CENTER)
            add(details, BorderLayout.SOUTH)
        }
    }

    /** "Changed files (n)", or the selected commit's files with the way back to all of them. */
    private fun filesHeader(scope: CoroutineScope): JComponent {
        val title = JBLabel().apply { name = FILES_TITLE_NAME }
        val showAll = ActionLink(UiCreateBundle.message("preview.files.all")) { vm.selectCommit(null) }.apply { name = SHOW_ALL_NAME }
        scope.bind(vm.shownFiles) { shown ->
            title.text = when (shown) {
                ShownFiles.None -> UiCreateBundle.message("preview.files")
                is ShownFiles.All -> UiCreateBundle.message("preview.files.count", shown.changes.files.size)
                is ShownFiles.Loading -> UiCreateBundle.message("preview.files.of.commit", shortHash(shown.commit))
                is ShownFiles.OfCommit -> UiCreateBundle.message("preview.files.of.commit.count", shortHash(shown.commit), shown.changes.files.size)
                is ShownFiles.Failed -> UiCreateBundle.message("preview.files.of.commit", shortHash(shown.commit))
            }
            title.toolTipText = title.text
            showAll.isVisible = shown is ShownFiles.Loading || shown is ShownFiles.OfCommit || shown is ShownFiles.Failed
        }
        return JPanel(HorizontalLayout(GAP)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, GAP)
            add(title)
            add(showAll)
        }
    }

    private fun files(scope: CoroutineScope, source: String, target: String): JComponent {
        val holder = Wrapper().apply { name = FILES_HOLDER_NAME }
        scope.bindChild(vm.shownFiles, holder) { treeScope, shown ->
            when (shown) {
                ShownFiles.None -> message(UiCreateBundle.message("preview.no.files"))
                is ShownFiles.All -> tree(treeScope, shown, shown.changes, before = target, after = source)
                is ShownFiles.Loading -> JBLabel(UiCreateBundle.message("preview.commit.loading"), AnimatedIcon.Default(), SwingConstants.CENTER)
                is ShownFiles.OfCommit -> tree(treeScope, shown, shown.changes, before = shown.commit.parents.first(), after = shown.commit.hash)
                is ShownFiles.Failed -> JPanel(VerticalLayout(4)).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(GAP)
                    add(JBLabel(shown.error.message).apply {
                        foreground = UIUtil.getErrorForeground()
                        toolTipText = fullTextTooltip(shown.error.message)
                    })
                    // Without details nothing was asked for: a first commit has no files to compare, however often it is read.
                    if (shown.error.details.isNotEmpty()) {
                        add(JBLabel(shown.error.details).apply {
                            foreground = UIUtil.getContextHelpForeground()
                            toolTipText = fullTextTooltip(shown.error.details)
                        })
                        add(ActionLink(UiCreateBundle.message("preview.retry")) { vm.retryCommitFiles() })
                    }
                }
            }
        }
        return holder
    }

    /**
     * The framework's changes tree over [changes], those of [shown], from [before] to [after], under a line saying so
     * when it is cut short; a double click opens a file's diff.
     */
    private fun tree(scope: CoroutineScope, shown: ShownFiles, changes: FileChanges, before: String, after: String): JComponent {
        fun showDiff(file: ChangedFile) {
            vm.comparisonOf(shown)?.let { PreviewFiles.getInstance(project).showDiff(it, file) }
        }

        fun goToSource(files: List<ChangedFile>) {
            val comparison = vm.comparisonOf(shown) ?: return
            files.forEach { PreviewFiles.getInstance(project).openSource(comparison, it, vm.checkoutOfSource()) }
        }

        val model = PreviewChangesModel(project, changes.files, after, before, ::showDiff)
        val tree = CodeReviewChangeListComponentFactory.createIn(scope, model, NoMarkers(model.files), UiCreateBundle.message("preview.no.files"))
        PreviewFileActions({ VcsTreeModelData.selected(tree).userObjects(RefComparisonChange::class.java).mapNotNull(model.files::get) }, ::showDiff, ::goToSource).installOn(tree)
        val scrolled = ScrollPaneFactory.createScrollPane(tree, true)
        if (!changes.cutShort) return scrolled
        val text = UiCreateBundle.message("preview.files.cut.short", changes.files.size)
        val notice = JBLabel(text).apply {
            name = FILES_NOTICE_NAME
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.empty(0, GAP, 4, GAP)
            toolTipText = text
        }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            add(notice, BorderLayout.NORTH)
            add(scrolled, BorderLayout.CENTER)
        }
    }

    private fun header(text: String, note: String?): JComponent = JPanel(HorizontalLayout(GAP)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(4, GAP)
        add(JBLabel(text))
        if (note != null) add(JBLabel(note).apply {
            foreground = UIUtil.getContextHelpForeground()
            toolTipText = note
        })
    }

    /** [content] framed as a card: a thin border in the theme's border colour around it. */
    private fun card(content: JComponent, cardName: String): JComponent = JPanel(BorderLayout()).apply {
        name = cardName
        isOpaque = false
        border = JBUI.Borders.customLine(JBColor.border())
        add(content, BorderLayout.CENTER)
    }

    private class CommitRenderer : ColoredListCellRenderer<Commit>() {
        override fun customizeCellRenderer(list: JList<out Commit>, value: Commit?, index: Int, selected: Boolean, hasFocus: Boolean) {
            if (value == null) return
            append(plain(value.summary))
            append("  " + plain(value.author.name) + "  " + value.hash.take(SHORT_HASH), SimpleTextAttributes.GRAYED_ATTRIBUTES)
            toolTipText = fullTextTooltip(value.summary)
        }
    }

    internal companion object {
        const val SHORT_HASH = 8
        private const val GAP = 6
        private const val SIDE_MARGIN = 12
        private const val FORM_PROPORTION = 0.55f
        private const val COMMITS_PROPORTION = 0.6f
        private const val TITLE_CARD_WIDTH = 400
        private const val TITLE_CARD_HEIGHT = 160
        private const val TITLE_CARD_MIN_HEIGHT = 100
        private const val SCROLL_UNIT = 16

        /** The room, unscaled, beside the create buttons from which on a message is shown there. */
        private const val LEAST_MESSAGE_WIDTH = 100

        /** The free space a check box has around itself. */
        private const val CHECKBOX_INSET = 3

        const val DESCRIPTION_PREVIEW_NAME = "BitBrains.Create.DescriptionPreview"
        const val REVIEWERS_ROW_NAME = "BitBrains.Create.Reviewers"
        const val FORM_BOTTOM_NAME = "BitBrains.Create.FormBottom"

        const val REFRESH_BUTTON_NAME = "BitBrains.Create.Refresh"
        const val CREATE_BUTTON_NAME = "BitBrains.Create.Create"
        const val DRAFT_BUTTON_NAME = "BitBrains.Create.Draft"
        const val CREATE_MESSAGE_NAME = "BitBrains.Create.Message"
        const val CREATE_BAR_NAME = "BitBrains.Create.Bar"
        const val FORM_SCROLL_NAME = "BitBrains.Create.Form"
        const val TITLE_CARD_NAME = "BitBrains.Create.TitleCard"
        const val PREVIEW_CARD_NAME = "BitBrains.Create.PreviewCard"
        const val COMMITS_LIST_NAME = "BitBrains.Create.Commits"
        const val COMMIT_MESSAGE_NAME = "BitBrains.Create.CommitMessage"
        const val COMMIT_DETAILS_NAME = "BitBrains.Create.CommitDetails"
        const val COMMIT_PANE_NAME = "BitBrains.Create.CommitPane"
        const val COMMIT_HINT_NAME = "BitBrains.Create.CommitHint"
        const val FILES_TITLE_NAME = "BitBrains.Create.FilesTitle"
        const val FILES_HOLDER_NAME = "BitBrains.Create.Files"
        const val FILES_NOTICE_NAME = "BitBrains.Create.FilesNotice"
        const val SHOW_ALL_NAME = "BitBrains.Create.ShowAllFiles"

        /** Outside text as one line without direction controls, for renderers that show text literally. */
        @NlsSafe
        fun plain(text: String): String = OutsideText.line(text)

        fun shortHash(commit: Commit): String = commit.hash.take(SHORT_HASH)

        /** The author, the date and the short hash of [commit], as one line of plain text. */
        fun commitLine(commit: Commit): String =
            UiCreateBundle.message("preview.commit.details", plain(commit.author.name), DateFormatUtil.formatDateTime(Date.from(commit.date)), shortHash(commit))
    }
}
