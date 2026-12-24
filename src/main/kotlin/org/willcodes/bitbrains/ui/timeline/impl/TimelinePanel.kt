package org.willcodes.bitbrains.ui.timeline.impl

import java.awt.event.MouseEvent
import java.awt.event.FocusEvent
import java.awt.KeyboardFocusManager
import com.intellij.ide.IdeEventQueue
import java.awt.event.InputMethodEvent
import java.awt.event.KeyEvent
import com.intellij.collaboration.ui.ComponentListPanelFactory
import com.intellij.collaboration.ui.codereview.CodeReviewChatItemUIUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.IdeFrame
import kotlinx.coroutines.job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.compat.collab.bindChild
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.comment.CommentActions
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.ThreadFrame
import org.willcodes.bitbrains.ui.comment.CommentDataKeys
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.review.ReviewBar
import org.willcodes.bitbrains.ui.review.ReviewWriting
import org.willcodes.bitbrains.ui.text.ErrorPanel
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import org.willcodes.bitbrains.ui.timeline.PullRequestTimelineDataKeys
import org.willcodes.bitbrains.ui.timeline.PullRequestTimelineViewModel
import org.willcodes.bitbrains.ui.timeline.SnippetState
import org.willcodes.bitbrains.ui.timeline.TimelineAvailability
import org.willcodes.bitbrains.ui.timeline.TimelineContent
import org.willcodes.bitbrains.ui.timeline.TimelineError
import org.willcodes.bitbrains.ui.timeline.TimelineItem
import org.willcodes.bitbrains.ui.timeline.TimelinePartStatus
import org.willcodes.bitbrains.ui.timeline.TimelineSection
import org.willcodes.bitbrains.ui.timeline.UiTimelineBundle
import java.awt.BorderLayout
import java.time.Clock
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.ActionListener
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

private const val GAP = 8

/** How long after midnight the day headers are named again, so the new day has surely started. */
private const val DAY_CHANGE_MARGIN_MS = 1_000L

/** Where the timeline's toolbar shows its actions. */
internal const val TIMELINE_TOOLBAR_PLACE: String = "BitBrains.Timeline.Toolbar"
private const val EVENT_AVATAR_SIZE = 20

/** Space above and below the separator between two entries, unscaled. */
private const val ENTRY_PADDING = 10

/** Space above and below an event's line, unscaled. */
private const val EVENT_PADDING = 2

/** The client property marking the label of an event's line, for find. */
internal const val EVENT_TEXT = "BitBrains.TimelineEventText"

/**
 * One entry of the timeline around its [content]: the day's header above it when it is the first entry of its day
 * ([setDay]), then the rail with the icon of the entry's type on the left and the content beside it. A comment entry
 * (and the description, the last entry) is set apart from the one above by a separator line with space around it; an
 * event is one compact line with no separator, so events read apart from comments.
 */
internal class TimelineEntry(val item: TimelineItem, content: JComponent) : JPanel(BorderLayout()) {
    /** The day's header, shown only above the first entry of a day. */
    val dayHeader: JBLabel = plainLabel("").apply {
        isVisible = false
        font = JBUI.Fonts.smallFont().asBold()
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.empty(DAY_HEADER_TOP, 0, DAY_HEADER_BOTTOM, 0)
    }

    /** The icon of the entry's type on the rail. */
    val marker: RailMarker = RailMarker.of(item, railIconTop(item))

    init {
        isOpaque = false
        val body = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = when (item) {
                is TimelineItem.Event -> JBUI.Borders.empty(EVENT_PADDING, 0)
                else -> JBUI.Borders.compound(
                    JBUI.Borders.customLineTop(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()),
                    JBUI.Borders.empty(ENTRY_PADDING, 0),
                )
            }
            add(content, BorderLayout.CENTER)
        }
        val row = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(marker, BorderLayout.WEST)
            add(body, BorderLayout.CENTER)
        }
        add(dayHeader, BorderLayout.NORTH)
        add(row, BorderLayout.CENTER)
    }

    /** Shows [label] as the day's header above this entry, or no header when null. */
    fun setDay(label: String?) {
        dayHeader.text = label.orEmpty()
        dayHeader.isVisible = label != null
    }

    private companion object {
        const val DAY_HEADER_TOP = 8
        const val DAY_HEADER_BOTTOM = 4

        /** Where the rail's icon sits: level with the avatar of a comment, centred on an event's line. */
        fun railIconTop(item: TimelineItem): Int = when (item) {
            is TimelineItem.Event -> EVENT_PADDING + CodeReviewChatItemUIUtil.ComponentType.FULL.paddingInsets.top
            else -> ENTRY_PADDING + CodeReviewChatItemUIUtil.ComponentType.FULL.paddingInsets.top
        }
    }
}

/**
 * The timeline's scrolling content: as wide as the view, so comment bodies wrap instead of scrolling sideways.
 *
 * The view moves when the user asks for it: scrolling, the keyboard (typing, moving the caret or the focus with Tab),
 * dragging to select text, the caret of the field being typed in kept in view, or a move to an entry ([move]). A
 * click into a field, a field that opens in place of another, or a component that takes the focus or grows on its own
 * does not scroll the timeline.
 */
internal class TimelineContentPanel : JPanel(VerticalLayout(GAP)), Scrollable {
    /** True while a move to an entry asked for by the user scrolls the view. */
    private var moving = false

    /** Runs [move], letting it scroll the view. */
    fun move(move: () -> Unit) {
        val was = moving
        moving = true
        try {
            move()
        } finally {
            moving = was
        }
    }

    override fun scrollRectToVisible(rect: Rectangle) {
        if (moving || wanted(rect, IdeEventQueue.getInstance().trueCurrentEvent)) super.scrollRectToVisible(rect)
    }

    /** Whether a request to show [rect] (in this panel) while [event] is handled comes from what the user is doing. */
    internal fun wanted(rect: Rectangle, event: java.awt.AWTEvent?): Boolean = when (event) {
        is KeyEvent, is InputMethodEvent -> true
        is MouseEvent -> event.id == MouseEvent.MOUSE_DRAGGED
        is FocusEvent -> event.cause in KEYBOARD_FOCUS
        // Work run later (as an editor keeping its caret in view while typed in): only a caret-sized place in the
        // field with the focus.
        else -> caretOfFocusOwner(rect)
    }

    private fun caretOfFocusOwner(rect: Rectangle): Boolean {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return false
        if (!SwingUtilities.isDescendingFrom(owner, this) || rect.height > JBUI.scale(CARET_HEIGHT)) return false
        val bounds = SwingUtilities.convertRectangle(owner.parent, owner.bounds, this)
        return bounds.intersects(rect)
    }

    private companion object {
        /** The most a request to keep a caret in view asks to show, unscaled: a line or two. */
        const val CARET_HEIGHT = 48

        val KEYBOARD_FOCUS = setOf(
            FocusEvent.Cause.TRAVERSAL,
            FocusEvent.Cause.TRAVERSAL_UP,
            FocusEvent.Cause.TRAVERSAL_DOWN,
            FocusEvent.Cause.TRAVERSAL_FORWARD,
            FocusEvent.Cause.TRAVERSAL_BACKWARD,
        )
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)

    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = false
}

/**
 * The timeline's root component; [items] holds the entries shown, in order. Provides the view model to actions inside
 * it through [PullRequestTimelineDataKeys.VIEW_MODEL], the pull request and what comments can be written.
 */
internal class TimelineRootPanel(
    val viewModel: PullRequestTimelineViewModel,
    val items: CollectionListModel<TimelineItem>,
    private val actions: CommentActions = CommentActions.NONE,
    private val showNewComment: (TimelineRootPanel) -> Unit = {},
) :
    JPanel(BorderLayout()), UiDataProvider {
    /** Find in the timeline, opened with the IDE's Find shortcut. */
    var find: TimelineFind? = null
        internal set

    /** What an action run here can do with comments; a new one it starts is brought into view, wherever the timeline is scrolled. */
    private val commentActions: CommentActions = object : CommentActions by actions {
        override fun newComment(): (() -> Unit)? = actions.newComment()?.let { start ->
            {
                start()
                showNewComment(this@TimelineRootPanel)
            }
        }
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink[PullRequestTimelineDataKeys.VIEW_MODEL] = viewModel
        sink[GitDataKeys.REVIEW_KEY] = viewModel.key
        sink[CommentDataKeys.ACTIONS] = commentActions
    }
}

/**
 * Builds the timeline view of one pull request. Components only render the view model's state and forward the user's
 * input. Entries are shown through a list model updated in place, so an entry that did not change keeps its component
 * (and with it the scroll position and what the user opened).
 */
internal object TimelinePanel {
    /**
     * [reopen] acquires the session again and reloads the timeline, offered when the account must sign in again;
     * [clock] gives today and the time zone the entries are grouped by day in. With [writing], the comments offer
     * reply, edit, delete, resolve and publish, the drafts bar shows above the entries and a field for a new comment
     * below them.
     */
    fun create(
        project: Project,
        cs: CoroutineScope,
        vm: PullRequestTimelineViewModel,
        context: CommentViewContext,
        clock: Clock = Clock.systemDefaultZone(),
        reopen: () -> Unit = {},
        writing: ReviewWriting? = null,
    ): TimelineRootPanel {
        val model = CollectionListModel<TimelineItem>()
        val shownContext = writing?.let { context.withActions(CommentComponents.writingActions(project, it.comments, context.avatars)) } ?: context
        val root = TimelineRootPanel(vm, model, shownContext.actions, ::scrollToNewComment)
        val content = content(project, cs, vm, model, shownContext, root, clock, writing)
        UIUtil.findComponentOfType(content, TimelineContentPanel::class.java)?.let { root.find = TimelineFind.install(cs, vm, root, it) }
        val unavailable = JBPanelWithEmptyText()
        val holder = Wrapper(content)
        root.add(holder, BorderLayout.CENTER)
        cs.bind(vm.content.map { it.availability }.distinctUntilChanged()) { availability ->
            unavailable.emptyText.clear()
            if (availability == TimelineAvailability.AVAILABLE) {
                holder.setContent(content)
            } else {
                val text = when (availability) {
                    TimelineAvailability.NOT_FOUND -> UiTimelineBundle.message("unavailable.not.found")
                    TimelineAvailability.SIGNED_OUT -> UiTimelineBundle.message("unavailable.signed.out")
                    else -> UiTimelineBundle.message("unavailable.forbidden")
                }
                unavailable.emptyText.appendText(text)
                if (availability == TimelineAvailability.SIGNED_OUT) {
                    unavailable.emptyText.appendSecondaryText(UiTimelineBundle.message("unavailable.reopen"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { reopen() }
                } else {
                    unavailable.emptyText.appendSecondaryText(UiTimelineBundle.message("unavailable.retry"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                        vm.retry(TimelineSection.DETAILS)
                    }
                }
                holder.setContent(unavailable)
            }
            holder.revalidate()
            holder.repaint()
        }
        return root
    }

    private fun content(
        project: Project,
        cs: CoroutineScope,
        vm: PullRequestTimelineViewModel,
        model: CollectionListModel<TimelineItem>,
        context: CommentViewContext,
        root: JComponent,
        clock: Clock,
        writing: ReviewWriting?,
    ): JComponent {
        val title = plainLabel("").apply { font = JBUI.Fonts.label(16f).asBold() }
        val number = plainLabel("").apply {
            font = JBUI.Fonts.label(16f)
            foreground = UIUtil.getContextHelpForeground()
        }
        val state = TimelineStateTag()
        val progress = JBLabel(AnimatedIcon.Default()).apply { isVisible = false }
        val toolbar = ActionManager.getInstance().createActionToolbar(
            TIMELINE_TOOLBAR_PLACE,
            DefaultActionGroup(
                ActionManager.getInstance().getAction(REFRESH_TIMELINE_ACTION_ID),
                ActionManager.getInstance().getAction(SHOW_OUTDATED_TIMELINE_ACTION_ID),
            ),
            true,
        ).apply {
            targetComponent = root
            component.isOpaque = false
            component.border = JBUI.Borders.empty()
        }
        // As the pull request's tab: the title, its number faded, the state in its colour, and the buttons at the right.
        val header = JPanel(BorderLayout(JBUI.scale(GAP * 2), 0)).apply {
            isOpaque = false
            add(JPanel(HorizontalLayout(GAP * 2, SwingConstants.CENTER)).apply {
                isOpaque = false
                add(title)
                add(number)
                add(state)
            }, BorderLayout.CENTER)
            add(JPanel(HorizontalLayout(GAP, SwingConstants.CENTER)).apply {
                isOpaque = false
                add(progress)
                add(toolbar.component)
            }, BorderLayout.EAST)
        }
        val list = ComponentListPanelFactory.createVertical<TimelineItem>(cs, model, 0) { entry -> item(project, this, vm, entry, context) }
        list.isOpaque = false
        val showMore = ActionLink("") { vm.showMore() }.apply { isVisible = false }
        val hiddenText = secondaryLabel("")
        val hiddenOutdated = JPanel(HorizontalLayout(GAP)).apply {
            isOpaque = false
            isVisible = false
            add(hiddenText)
            add(ActionLink(UiTimelineBundle.message("outdated.hidden.show")) { vm.setShowOutdated(true) })
        }
        val panel = TimelineContentPanel().apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 16, 12, 16)
            writing?.let { add(ReviewBar.create(cs, project, it.drafts)) }
            // Newest first: the field for a new comment comes before the entries, where the next one will show.
            writing?.let { add(newComment(cs, project, it, context)) }
            writing?.let { add(orphaned(cs, project, it, context)) }
            add(hiddenOutdated)
            add(status(cs, vm, vm.content.map { it.details }, TimelineSection.DETAILS, "part.loading.details"))
            add(status(cs, vm, vm.content.map { it.comments }, TimelineSection.COMMENTS, "part.loading.comments"))
            add(status(cs, vm, vm.content.map { it.activity }, TimelineSection.ACTIVITY, "part.loading.activity"))
            add(list)
            add(showMore)
        }
        var revealed = 0L
        cs.bind(vm.content) { value: TimelineContent ->
            value.reveal?.takeIf { it.serial > revealed }?.let { reveal ->
                revealed = reveal.serial
                // Once the entries just synced are laid out.
                SwingUtilities.invokeLater { scrollToEntry(list, reveal.itemId) }
            }
            value.header?.let {
                title.text = OutsideText.line(it.title)
                title.toolTipText = OutsideText.html(title.text)
                number.text = UiTimelineBundle.message("header.number", it.number.toString())
                state.show(it)
            }
            progress.isVisible = value.details.loading || value.comments.loading || value.activity.loading
            TimelineListSync.sync(model, value.items)
            showDays(list, clock)
            showMore.text = UiTimelineBundle.message("show.more", minOf(value.hidden, vm.batchSize).toString())
            showMore.isVisible = value.hidden > 0
            hiddenText.text = UiTimelineBundle.message("outdated.hidden", value.hiddenOutdated)
            hiddenOutdated.isVisible = value.hiddenOutdated > 0
        }
        // The headers name days relative to today, so they are named again when a new day starts, and when the IDE
        // is active again (the wait for midnight runs late after the computer slept through it).
        cs.launch(Dispatchers.EDT) {
            while (true) {
                delay(TimelineDays.untilNextDay(clock.instant(), clock.zone).toMillis() + DAY_CHANGE_MARGIN_MS)
                showDays(list, clock)
            }
        }
        val activation = Disposer.newDisposable("Timeline day headers")
        cs.coroutineContext.job.invokeOnCompletion { Disposer.dispose(activation) }
        ApplicationManager.getApplication().messageBus.connect(activation).subscribe(ApplicationActivationListener.TOPIC, object : ApplicationActivationListener {
            override fun applicationActivated(ideFrame: IdeFrame) = showDays(list, clock)
        })
        // The header is not in what scrolls, so its buttons are at hand wherever the timeline is scrolled.
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            add(header.apply { border = JBUI.Borders.empty(12, 16, GAP, 16) }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(panel, true).also { ReadingPlace(it.viewport, list) }, BorderLayout.CENTER)
        }
    }

    /**
     * The field for a new comment on the pull request, at the top of the timeline, as an entry of the user's own: their
     * picture at full size beside it, in line with the comments.
     */
    private fun newComment(cs: CoroutineScope, project: Project, writing: ReviewWriting, context: CommentViewContext): JComponent {
        val field = CommentComponents.newCommentField(cs, project, writing.comments, context.avatars)
        return ownEntry(writing, context, field).apply { name = NEW_COMMENT_NAME }
    }

    /** The user's changed texts of comments that are gone, below the field for a new comment and as wide; hidden while there are none. */
    private fun orphaned(cs: CoroutineScope, project: Project, writing: ReviewWriting, context: CommentViewContext): JComponent {
        val editors = CommentComponents.orphanedEditors(cs, project, writing.comments, context.avatars)
        return ownEntry(writing, context, editors).apply {
            isVisible = false
            cs.bind(writing.comments.orphaned) { gone -> isVisible = gone.isNotEmpty() }
        }
    }

    /** The user's picture with [content], a field, beside it: exactly as wide as the reply field of a thread in the list. */
    private fun ownEntry(writing: ReviewWriting, context: CommentViewContext, content: JComponent): JComponent {
        val full = CodeReviewChatItemUIUtil.ComponentType.FULL
        val padding = full.paddingInsets
        // The space the field's frame leaves is taken from the gaps beside it, as it is for a reply field.
        val entry = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(padding.top, padding.left, padding.bottom, padding.right - CommentLook.FIELD_FRAME)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(JBLabel(context.avatars.icon(writing.comments.currentUser.value, full.iconSize)).apply {
                    border = JBUI.Borders.emptyRight(full.iconGap - CommentLook.FIELD_FRAME)
                }, BorderLayout.NORTH)
            }, BorderLayout.WEST)
            add(content, BorderLayout.CENTER)
        }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, RailMarker.WIDTH, ENTRY_PADDING, 0)
            add(entry, BorderLayout.CENTER)
        }
    }

    /** The name of the new comment entry, for finding it in the component tree. */
    const val NEW_COMMENT_NAME: String = "BitBrains.Timeline.NewComment"

    /** Scrolls the timeline in [root] so the field of a new comment is in view. */
    private fun scrollToNewComment(root: JComponent) {
        val entry = UIUtil.uiTraverser(root).firstOrNull { it.name == NEW_COMMENT_NAME } as? JComponent ?: return
        val content = SwingUtilities.getAncestorOfClass(TimelineContentPanel::class.java, entry) as? TimelineContentPanel ?: return
        content.move { entry.scrollRectToVisible(Rectangle(0, 0, entry.width, entry.height)) }
    }

    /** Scrolls the timeline so the entry [itemId] of [list] is in view, its top first; nothing when it is not listed. */
    fun scrollToEntry(list: JComponent, itemId: String) {
        val entry = list.components.filterIsInstance<TimelineEntry>().firstOrNull { it.item.id == itemId } ?: return
        (SwingUtilities.getAncestorOfClass(javax.swing.JScrollPane::class.java, list) as? JComponent ?: list).validate()
        val content = SwingUtilities.getAncestorOfClass(TimelineContentPanel::class.java, entry) as? TimelineContentPanel
        val scroll = { entry.scrollRectToVisible(java.awt.Rectangle(0, 0, entry.width, entry.height)) }
        if (content != null) content.move(scroll) else scroll()
    }

    /** Shows the day's header above the first entry of each day in [list], as seen at [clock]'s now and time zone. */
    fun showDays(list: JComponent, clock: Clock) {
        val entries = list.components.filterIsInstance<TimelineEntry>()
        val today = TimelineDays.dayOf(clock.instant(), clock.zone)
        TimelineDays.headers(entries.map { it.item.date }, clock.zone, today).forEachIndexed { index, label -> entries[index].setDay(label) }
    }

    /** A part's loading line while nothing is loaded yet, and its error with retry when the latest load failed. */
    private fun status(cs: CoroutineScope, vm: PullRequestTimelineViewModel, part: Flow<TimelinePartStatus>, section: TimelineSection, loadingKey: String): JComponent {
        val loading = JBLabel(UiTimelineBundle.message(loadingKey), AnimatedIcon.Default(), SwingConstants.LEFT).apply {
            foreground = UIUtil.getContextHelpForeground()
            isVisible = false
        }
        val errors = ErrorPanel.create(cs, part.map { it.error }.distinctUntilChanged(), TimelineError::message, TimelineError::details) {
            object : AbstractAction(UiTimelineBundle.message("part.retry")) {
                override fun actionPerformed(e: ActionEvent?) = vm.retry(section)
            }
        }
        cs.bind(part.distinctUntilChanged()) { loading.isVisible = it.loading && !it.loaded }
        return JPanel(VerticalLayout(2)).apply {
            isOpaque = false
            add(loading)
            add(errors)
        }
    }

    private fun item(project: Project, cs: CoroutineScope, vm: PullRequestTimelineViewModel, item: TimelineItem, context: CommentViewContext): JComponent {
        val content = when (item) {
            is TimelineItem.Description -> description(cs, item, context)
            is TimelineItem.GeneralThread -> foldable(cs, vm, item, item.thread, context) { scope -> generalThread(scope, vm, item, context) }
            is TimelineItem.CodeThread -> foldable(cs, vm, item, item.thread, context) { scope -> codeThread(project, scope, vm, item, context) }
            is TimelineItem.Event -> event(item, context)
        }
        return TimelineEntry(item, content)
    }

    private fun description(cs: CoroutineScope, item: TimelineItem.Description, context: CommentViewContext): JComponent {
        val body = if (item.text.isBlank()) plainLabel(UiTimelineBundle.message("description.empty")).apply { foreground = UIUtil.getContextHelpForeground() }
        else CommentComponents.body(cs, item.text, item.mentions, context, item.entity)
        val title = JPanel(HorizontalLayout(GAP)).apply {
            isOpaque = false
            add(plainLabel(TimelinePresentation.descriptionHeader(item.author)).apply { font = JBUI.Fonts.label().asBold() })
            add(timeLabel(item, context))
        }
        return CodeReviewChatItemUIUtil.build(CodeReviewChatItemUIUtil.ComponentType.FULL, { size -> context.avatars.icon(item.author, size) }, body) {
            iconTooltip = OutsideText.html(TimelinePresentation.userName(item.author))
            withHeader(title, null)
        }
    }

    /** An event: one line of the actor's avatar, what happened and when; the kind's icon is on the rail. */
    private fun event(item: TimelineItem.Event, context: CommentViewContext): JComponent {
        val text = JPanel(HorizontalLayout(GAP)).apply {
            isOpaque = false
            add(plainLabel(TimelinePresentation.eventText(item)).apply { putClientProperty(EVENT_TEXT, true) })
            add(timeLabel(item, context))
        }
        val compact = CodeReviewChatItemUIUtil.ComponentType.COMPACT
        val line = CodeReviewChatItemUIUtil.build(compact, { size -> context.avatars.icon(item.actor, minOf(size, EVENT_AVATAR_SIZE)) }, text) {
            iconTooltip = OutsideText.html(TimelinePresentation.userName(item.actor))
        }
        // The avatar in the column of the comments' avatars, and as much space around the line as around a comment.
        val full = CodeReviewChatItemUIUtil.ComponentType.FULL.paddingInsets
        val own = compact.paddingInsets
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(maxOf(0, full.top - own.top), maxOf(0, full.left - own.left), maxOf(0, full.bottom - own.bottom), 0)
            add(line, BorderLayout.CENTER)
        }
    }

    /**
     * [item] whole, or, for a resolved or outdated thread ([PullRequestTimelineViewModel.isFoldable]), folded to one
     * line until the user unfolds it; the whole view of such a thread offers to fold it again.
     */
    private fun foldable(
        cs: CoroutineScope,
        vm: PullRequestTimelineViewModel,
        item: TimelineItem,
        thread: CommentThreadViewModel,
        context: CommentViewContext,
        whole: (CoroutineScope) -> JComponent,
    ): JComponent {
        if (!vm.isFoldable(item)) return whole(cs)
        val holder = Wrapper().apply { isOpaque = false }
        cs.bindChild(vm.unfolded.map { item.id in it }.distinctUntilChanged(), holder) { scope, unfolded ->
            if (unfolded) whole(scope) else CommentComponents.foldedThread(thread, context, foldedLocation(item)) { vm.setUnfolded(item, true) }
        }
        return holder
    }

    /** Where a folded [item] is: the file and line of a code thread, the file of a thread about a file. */
    private fun foldedLocation(item: TimelineItem): String? = when (item) {
        is TimelineItem.CodeThread -> TimelinePresentation.location(item.anchor)
        is TimelineItem.GeneralThread -> item.filePath?.let(TimelinePresentation::fileLocation)
        else -> null
    }

    /** The fold control of [item]'s whole view, when it can be folded. */
    private fun foldControl(vm: PullRequestTimelineViewModel, item: TimelineItem): JComponent? =
        if (vm.isFoldable(item)) CommentComponents.foldControl { vm.setUnfolded(item, false) } else null

    /** A general thread; one about a file shows the file's path first, which opens its diff. */
    private fun generalThread(cs: CoroutineScope, vm: PullRequestTimelineViewModel, item: TimelineItem.GeneralThread, context: CommentViewContext): JComponent {
        val fold = foldControl(vm, item)
        val path = item.filePath
        // Without a file line above it, the fold arrow sits at the end of the thread's status line.
        val thread = CommentComponents.thread(cs, item.thread, context, statusTrailing = fold.takeIf { path == null }, source = path?.let { goToSource("file.thread.open.tooltip") { vm.openFile(item) } })
        if (path == null) return thread
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            if (path != null) {
                add(ActionLink("", ActionListener { vm.openFile(item) }).withHtmlDisabled().apply {
                    text = TimelinePresentation.fileLocation(path)
                    toolTipText = UiTimelineBundle.message("file.thread.open.tooltip")
                }, BorderLayout.WEST)
            }
            fold?.let { add(it, BorderLayout.EAST) }
        }
        return JPanel(VerticalLayout(4)).apply {
            isOpaque = false
            add(header)
            add(thread)
        }
    }

    /** The link under a thread to the code it is on; [tooltip] says what it opens. */
    private fun goToSource(tooltip: String, open: () -> Unit): JComponent =
        ActionLink(UiTimelineBundle.message("thread.go.to.source")) { open() }.apply { toolTipText = UiTimelineBundle.message(tooltip) }

    /**
     * A code thread as one unit inside a rounded frame: the file and line (which open the diff there), the code it was
     * written on, then the thread with its replies indented below its first comment.
     */
    private fun codeThread(project: Project, cs: CoroutineScope, vm: PullRequestTimelineViewModel, item: TimelineItem.CodeThread, context: CommentViewContext): JComponent {
        val open = ActionListener { vm.openDiff(item) }
        val tooltip = if (vm.opensAtLine(item)) "code.thread.open.tooltip" else "file.thread.open.tooltip"
        val location = ActionLink("", open).withHtmlDisabled().apply {
            text = TimelinePresentation.location(item.anchor)
            toolTipText = UiTimelineBundle.message(tooltip)
        }
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(location, BorderLayout.WEST)
            foldControl(vm, item)?.let { add(it, BorderLayout.EAST) }
        }
        val snippet = Wrapper().apply { isOpaque = false }
        cs.bindChild(item.snippet, snippet) { scope, state ->
            when (state) {
                SnippetState.Loading -> secondaryLabel(UiTimelineBundle.message("code.thread.snippet.loading"))
                is SnippetState.Loaded -> SnippetView.create(project, scope, state.snippet, item.outdated).component
                SnippetState.NotFound -> secondaryLabel(UiTimelineBundle.message("code.thread.snippet.not.found"))
                SnippetState.TooLarge -> secondaryLabel(UiTimelineBundle.message("code.thread.snippet.too.large"))
                is SnippetState.Failed -> JPanel(HorizontalLayout(GAP)).apply {
                    isOpaque = false
                    add(secondaryLabel(UiTimelineBundle.message("code.thread.snippet.failed", state.error.message)))
                    add(ActionLink(UiTimelineBundle.message("code.thread.snippet.retry")) { vm.retrySnippet(item) })
                }
            }
        }
        val unit = JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            add(header)
            if (item.outdated) add(secondaryLabel(UiTimelineBundle.message("code.thread.outdated.note")))
            add(snippet)
            add(CommentComponents.thread(cs, item.thread, context, source = goToSource(tooltip) { vm.openDiff(item) }))
        }
        // As much space above and below the frame as around a comment.
        val full = CodeReviewChatItemUIUtil.ComponentType.FULL.paddingInsets
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(full.top, 0, full.bottom, 0)
            add(ThreadFrame(unit, item.outdated), BorderLayout.CENTER)
        }
    }

    private fun timeLabel(item: TimelineItem, context: CommentViewContext): JBLabel =
        secondaryLabel(context.time.relative(item.date)).apply { toolTipText = context.time.absolute(item.date) }

    private fun secondaryLabel(text: String): JBLabel = plainLabel(text).apply { foreground = UIUtil.getContextHelpForeground() }
}

/**
 * Keeps what the user reads in the timeline where it is: while the view is scrolled away from the top, the entry at
 * its top stays at the same place when entries are added above it or what is above it grows or shrinks (a new
 * comment arriving, a picture loading). Scrolling by the user picks the entry anew.
 */
internal class ReadingPlace(private val viewport: javax.swing.JViewport, private val list: JComponent) {
    private var entry: TimelineEntry? = null
    private var offset = 0
    private var lastY = viewport.viewPosition.y
    private var adjusting = false

    init {
        viewport.addChangeListener {
            val y = viewport.viewPosition.y
            if (!adjusting && y != lastY) {
                lastY = y
                pick()
            }
        }
        viewport.view?.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) = keep()
        })
    }

    private fun topOf(entry: TimelineEntry): Int = SwingUtilities.convertPoint(entry.parent, entry.location, viewport.view).y

    /** Picks the entry at the top of the view, or none at the top of the timeline. */
    private fun pick() {
        val y = viewport.viewPosition.y
        entry = if (y <= 0) null else list.components.filterIsInstance<TimelineEntry>().firstOrNull { topOf(it) + it.height > y }
        offset = entry?.let { topOf(it) - y } ?: 0
    }

    /** Puts the entry picked back at its place in the view. */
    private fun keep() {
        val kept = entry ?: return
        if (kept.parent !== list) {
            entry = null
            return
        }
        viewport.view?.validate()
        val target = (topOf(kept) - offset).coerceAtLeast(0)
        if (target == viewport.viewPosition.y) return
        adjusting = true
        try {
            viewport.viewPosition = java.awt.Point(viewport.viewPosition.x, target)
            lastY = viewport.viewPosition.y
        } finally {
            adjusting = false
        }
    }
}
