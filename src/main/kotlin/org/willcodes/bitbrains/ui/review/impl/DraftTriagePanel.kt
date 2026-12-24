package org.willcodes.bitbrains.ui.review.impl

import com.intellij.collaboration.ui.CollaborationToolsUIUtil
import com.intellij.icons.AllIcons
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.wm.IdeFrame
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.CollectionListModel
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.ThreeStateCheckBox
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.core.settings.AgentPermissionSettings
import org.willcodes.bitbrains.git.GitDataKeys
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.comment.NoImages
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.IconControls
import org.willcodes.bitbrains.ui.comment.LineLayout
import org.willcodes.bitbrains.ui.comment.TrailingRow
import org.willcodes.bitbrains.ui.review.DiscardAllState
import org.willcodes.bitbrains.ui.review.DraftCode
import org.willcodes.bitbrains.ui.review.DraftCondition
import org.willcodes.bitbrains.ui.review.DraftPlace
import org.willcodes.bitbrains.ui.review.DraftTriageViewModel
import org.willcodes.bitbrains.ui.review.LeftOutReason
import org.willcodes.bitbrains.ui.review.PublishAllState
import org.willcodes.bitbrains.ui.review.TriageContent
import org.willcodes.bitbrains.ui.review.TriageEditor
import org.willcodes.bitbrains.ui.review.TriageFilter
import org.willcodes.bitbrains.ui.review.TriageItem
import org.willcodes.bitbrains.ui.review.UiReviewBundle
import org.willcodes.bitbrains.ui.tasks.TasksPanel
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The triage view of one pull request's drafts: the drafts listed on the left (each with a box to select it for
 * publishing or discarding several) and, on the right, the draft shown now: which one it is, with buttons to step back
 * and forth, what it is and who wrote it, where it goes and the code there, its text, and at the bottom what can be done
 * with it. In a narrow window the list is above the draft. Without drafts it only says so.
 *
 * Single keys act on the draft shown while the focus is not in a text field: A accept, R reject, U clear the mark, E
 * edit, P publish, Delete discard, Space select, Enter jump, J and K (or the arrow keys in the list) step. Built on the
 * UI thread; everything it follows runs in [scope].
 */
internal object DraftTriagePanel {
    private const val GAP = TriageLook.GAP
    private const val CODE_CARD = "code"
    private const val CODE_STATUS_CARD = "status"
    private const val LIST_SHARE = 0.35f

    /** How many lines of a draft's text are in view under the code it is on. */
    const val TEXT_IN_VIEW: Int = 4

    /** Narrower than this, unscaled, the list goes above the draft: beside it, neither has room. */
    private const val SIDE_BY_SIDE_WIDTH = 720

    /** Switching between the IDE and another window reads the pull request again at most this often. */
    val ACTIVATION_PAUSE: Duration = 10.seconds

    /**
     * The view; [isInFront] tells whether its component, given, is what the user is looking at. Each time it comes to the
     * front, also with the IDE's window, the pull request is read again, so a push made meanwhile is taken into account;
     * with the window only when the last time, by [time], is [ACTIVATION_PAUSE] ago.
     */
    fun create(
        scope: CoroutineScope,
        project: Project,
        vm: DraftTriageViewModel,
        time: TimeSource = TimeSource.Monotonic,
        isInFront: (JComponent) -> Boolean = JComponent::isShowing,
    ): JComponent = View(scope, project, vm, time, isInFront).root

    /**
     * The single keys and what each does to the draft shown: A accept, R reject and P publish (only the draft the view has shown
     * for a moment, see [onShown]), U clear the mark, E [edit], Delete [discard] (which asks first), Space select or unselect, Enter go
     * to its place, J and K next and previous. A key does nothing while what it does is not [offered] for that draft.
     */
    fun keyBindings(vm: DraftTriageViewModel, edit: () -> Unit, discard: () -> Unit, offered: (keyCode: Int) -> Boolean): List<TriageKeys.Binding> = listOf(
        TriageKeys.Binding(KeyEvent.VK_A, settled = true) { shown -> onShown(vm, shown, vm::accept) },
        TriageKeys.Binding(KeyEvent.VK_R, settled = true) { shown -> onShown(vm, shown, vm::reject) },
        TriageKeys.Binding(KeyEvent.VK_U) { shown -> onShown(vm, shown, vm::unmark) },
        TriageKeys.Binding(KeyEvent.VK_E) { edit() },
        TriageKeys.Binding(KeyEvent.VK_P, settled = true) { shown -> onShown(vm, shown, vm::publish) },
        TriageKeys.Binding(KeyEvent.VK_DELETE) { discard() },
        TriageKeys.Binding(KeyEvent.VK_SPACE) { shown -> onShown(vm, shown) { draft -> vm.setSelected(draft, draft.id !in vm.selected.value).let { true } } },
        TriageKeys.Binding(KeyEvent.VK_ENTER) { vm.current.value?.let(vm::jump) },
        TriageKeys.Binding(KeyEvent.VK_J) { vm.next() },
        TriageKeys.Binding(KeyEvent.VK_K) { vm.previous() },
    ).map { key -> TriageKeys.Binding(key.keyCode, key.settled) { shown -> if (offered(key.keyCode)) key.action(shown) } }

    /** A draft as the view showed it; two are the same showing while they say the same and are marked the same, so offer the same. */
    class ShownDraft(val draft: Draft) {
        override fun equals(other: Any?): Boolean = other is ShownDraft && draft.saysSameAs(other.draft) && draft.triage == other.draft.triage

        override fun hashCode(): Int = draft.id.hashCode()
    }

    /**
     * Runs [act] on [shown] (a [ShownDraft]), the draft the view last showed, when it is still the view model's current
     * draft; nothing when the current draft has moved on and the view has not shown the new one yet.
     */
    fun onShown(vm: DraftTriageViewModel, shown: Any?, act: (Draft) -> Boolean): Boolean {
        val draft = (shown as? ShownDraft)?.draft ?: return false
        return draft.id == vm.current.value && act(draft)
    }

    /**
     * [onShown] for a button, with the draft [keys] was last told is shown: nothing while its
     * text or mark has only just appeared, [millis] ago, as for the keys, so a click meant for what was there before does nothing.
     */
    fun onSettled(vm: DraftTriageViewModel, keys: TriageKeys, act: (Draft) -> Boolean, millis: Long = TriageKeys.SETTLE_MILLIS): Boolean =
        keys.settled(millis) && onShown(vm, keys.shownId, act)

    /**
     * What the box over the list says of the drafts [listed] when those of [selected] are: all that can be selected,
     * none, or some.
     */
    fun selectionOf(listed: List<TriageItem>, selected: Set<DraftId>): ThreeStateCheckBox.State {
        val offered = listed.filter { it.isSelectable }.map { it.id }
        return when {
            offered.none { it in selected } -> ThreeStateCheckBox.State.NOT_SELECTED
            selected.containsAll(offered) -> ThreeStateCheckBox.State.SELECTED
            else -> ThreeStateCheckBox.State.DONT_CARE
        }
    }

    private class View(
        private val scope: CoroutineScope,
        private val project: Project,
        private val vm: DraftTriageViewModel,
        private val time: TimeSource,
        private val isInFront: (JComponent) -> Boolean,
    ) {
        // ---- header -------------------------------------------------------------------------------------------------
        private val filters = linkedMapOf(
            TriageFilter.BOTH to JBRadioButton(UiReviewBundle.message("triage.filter.both")),
            TriageFilter.MINE to JBRadioButton(UiReviewBundle.message("triage.filter.mine")),
            TriageFilter.AGENT to JBRadioButton(UiReviewBundle.message("triage.filter.agent")),
        )
        private val counts = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        private val publishAccepted = buttonNamed("triage.publish.accepted")
        private val publishSelected = buttonNamed("triage.publish.selected")
        private val discardRejected = discardLink("") { askDiscardRejected() }.apply { isVisible = false }

        /** Where that link is, or would be: as wide without it, so its coming never moves the others onto another line. */
        private val rejectedSlot = object : JPanel(BorderLayout()) {
            override fun getPreferredSize(): Dimension = discardRejected.preferredSize
        }.apply {
            isOpaque = false
            add(discardRejected, BorderLayout.CENTER)
        }
        private val discardSelected = discardLink(UiReviewBundle.message("triage.discard.selected")) { askDiscardSelected() }

        /** Over the boxes of the drafts listed: checked when all of them are selected, neither one nor the other when some are. */
        private val selectAll = ThreeStateCheckBox(UiReviewBundle.message("triage.select.all")).apply {
            isOpaque = false
            isThirdStateEnabled = false
            addActionListener { selectAllOrNone() }
        }
        private val resume = ActionLink(UiReviewBundle.message("review.publish.resume")) { vm.resumePublishing() }.apply { isVisible = false }
        private val dismissBatch = ActionLink(UiReviewBundle.message("review.dismiss")) { vm.dismissResult() }.apply { isVisible = false }
        private val blocked = plainLabel().apply { foreground = NamedColorUtil.getErrorForeground() }
        private val notice = plainLabel().apply { foreground = NamedColorUtil.getErrorForeground() }
        private val keptEdit = WrappedLines().apply { isVisible = false }

        /**
         * The controls over the drafts listed, which are of no use without any: whose drafts to show and how many there are,
         * and at the right end of the same row, or under it where that has no room, what can be done with several.
         */
        private val overDrafts = TrailingRow(
            JBUI.scale(TriageLook.BUTTON_GAP),
            leading = listOf(line(shrinking = counts, *filters.values.toTypedArray(), counts)),
            trailing = listOf(rejectedSlot, discardSelected, publishSelected, publishAccepted),
        ).apply { isVisible = false }
        private val batchRow = BatchStatusRow(resume, dismissBatch)
        private val header = JPanel(VerticalLayout(GAP)).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(TriageLook.LINE), JBUI.Borders.empty(GAP, TriageLook.MARGIN, GAP, TriageLook.MARGIN - CommentLook.FIELD_FRAME))
            isVisible = false
            listOf(overDrafts, batchRow, blocked, notice, keptEdit).forEach(::add)
        }

        // ---- list ---------------------------------------------------------------------------------------------------
        private val model = CollectionListModel<TriageItem>()
        private val list = object : JBList<TriageItem>(model) {
            override fun getToolTipText(event: MouseEvent): String? {
                val index = locationToIndex(event.point)
                if (index < 0 || getCellBounds(index, index)?.contains(event.point) != true) return null
                if (!model.getElementAt(index).isSelectable && event.x <= TriageRow.boxWidth()) return UiReviewBundle.message("triage.select.rejected")
                val lines = TriageTexts.rowTooltip(model.getElementAt(index)).map { HtmlChunk.text(OutsideText.line(it)) }
                return HtmlBuilder().appendWithSeparators(HtmlChunk.br(), lines).wrapWithHtmlBody().toString()
            }

            // As wide as the view: a row that is cut off says all in its tooltip.
            override fun getScrollableTracksViewportWidth(): Boolean = true
        }.apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = TriageRow { shownSelected }
            emptyText.text = UiReviewBundle.message("triage.empty")
        }

        @Volatile
        private var updatingList = false

        /**
         * The selection as this view was last told of it. The boxes are drawn and clicked by this one, not by what the view
         * model says at that moment: a selection that is changed and changed back before the view hears of it is never told,
         * and a box drawn in between would stay wrong.
         */
        private var shownSelected: Set<DraftId> = emptySet()

        private val made = time.markNow()
        private val keys = TriageKeys { made.elapsedNow().inWholeMilliseconds }

        /** The accepted drafts as the button that publishes them last counted them. */
        private var shownAccepted: List<Draft> = emptyList()

        /** The rejected drafts as the link that discards them last counted them. */
        private var shownRejected: List<Draft> = emptyList()

        // ---- the draft shown ----------------------------------------------------------------------------------------
        private val position = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        private val previous = IconControls.button(AllIcons.Actions.Back, UiReviewBundle.message("triage.previous")) { vm.previous() }
        private val next = IconControls.button(AllIcons.Actions.Forward, UiReviewBundle.message("triage.next")) { vm.next() }
        private val kindAndAuthor = plainLabel().apply { font = JBUI.Fonts.label().asBold() }
        private val accepted = CollaborationToolsUIUtil.createTagLabel(UiReviewBundle.message("triage.mark.accepted"), TriageLook.ACCEPTED, TriageLook.ACCEPTED_BACKGROUND)
        private val rejected = CollaborationToolsUIUtil.createTagLabel(UiReviewBundle.message("triage.mark.rejected"))
        private val agentTag = CollaborationToolsUIUtil.createTagLabel(UiReviewBundle.message("triage.agent.tag"))
        private val place = plainLabel()
        private val folder = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        private val jump = ActionLink(UiReviewBundle.message("triage.jump")) { currentId()?.let(vm::jump) }.apply { toolTipText = UiReviewBundle.message("triage.jump.tooltip") }

        private val copy = ActionLink(UiReviewBundle.message("triage.copy")) { copyCurrent() }.apply { toolTipText = UiReviewBundle.message("triage.copy.tooltip") }

        /** Where the draft stands while nothing is wrong with it. */
        private val condition = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        private val retry = ActionLink(UiReviewBundle.message("triage.try.again")) { onSettled(vm, keys, vm::retry) }
        private val dismiss = ActionLink(UiReviewBundle.message("review.dismiss")) { currentId()?.let(vm::dismiss) }
        private val move = ActionLink(UiReviewBundle.message("triage.move")) { onSettled(vm, keys, vm::moveToPullRequest) }
        private val problem = ProblemNote(retry, dismiss, move)
        private val excerpt = CodeExcerpt()
        private val codeStatus = plainLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        private val readCodeAgain = ActionLink(UiReviewBundle.message("triage.code.read.again")) { vm.readCodeAgain() }.apply { isVisible = false }
        private val codeCards = JPanel(ShownCardLayout()).apply {
            isOpaque = false
            add(excerpt, CODE_CARD)
            add(line(shrinking = codeStatus, codeStatus, readCodeAgain), CODE_STATUS_CARD)
        }
        // Nothing is fetched for a text that is not sent yet, not even the server's own images.
        private val text: DraftText = DraftText(
            scope,
            CommentViewContext(images = NoImages, loadsImages = false, ownImages = CommentViewContext.default(account = vm.key.account).ownImages),
        ) { textChanged() }

        /** The draft's text, with the link that copies it beside its first line. */
        private val textRow = JPanel(BorderLayout(JBUI.scale(TriageLook.GROUP_GAP), 0)).apply {
            isOpaque = false
            add(text, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(copy, BorderLayout.NORTH)
            }, BorderLayout.EAST)
        }
        private val editorSlot = JPanel(BorderLayout()).apply {
            isOpaque = false
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) {
                    if (!bringEditorIntoView || height == 0) return
                    scrollRectToVisible(Rectangle(size))
                    // It is in view where it is now: that it moved there is told only after this, and is not to be made up for.
                    editorAt = y
                    if (height >= preferredSize.height) bringEditorIntoView = false
                }

                // What is above an open editor can change, as when the code comes only then: the editor stays where it is in view.
                override fun componentMoved(e: ComponentEvent) {
                    val moved = y - editorAt
                    editorAt = y
                    if (editorShown == null || bringEditorIntoView || moved == 0) return
                    val viewport = contentScroll.viewport
                    val lowest = (content.height - viewport.height).coerceAtLeast(0)
                    viewport.viewPosition = Point(0, (viewport.viewPosition.y + moved).coerceIn(0, lowest))
                }
            })
        }

        /** True from the opening of an editor, by a button that is always in view, until all of it was laid out and scrolled to. */
        private var bringEditorIntoView = false
        private var editorShown: Any? = null

        /** Where the editor's place was in [content] when that was last laid out. */
        private var editorAt = 0
        private var editorScope: CoroutineScope? = null

        private val accept = buttonNamed("triage.accept")
        private val reject = buttonNamed("triage.reject")
        private val unmark = buttonNamed("triage.unmark").apply { addActionListener { onShown(vm::unmark) } }
        private val edit = buttonNamed("triage.edit")
        private val publish = buttonNamed("triage.publish")
        private val discard = discardLink(UiReviewBundle.message("triage.discard")) { askDiscardCurrent() }.apply {
            // A link has no frame: its text starts where the text above does.
            border = JBUI.Borders.empty(0, CommentLook.FIELD_FRAME, 0, TriageLook.GROUP_GAP)
        }

        private val choices = mapOf(TriageChoice.EDIT to edit, TriageChoice.REJECT to reject, TriageChoice.ACCEPT to accept, TriageChoice.PUBLISH to publish)

        /** The button that does what a key does. */
        private val buttonOfKey = mapOf(
            KeyEvent.VK_A to accept, KeyEvent.VK_R to reject, KeyEvent.VK_U to unmark, KeyEvent.VK_E to edit, KeyEvent.VK_P to publish, KeyEvent.VK_DELETE to discard,
        )

        /** Whether the draft shown can be given what [keyCode] does: a key with a button only while that is shown and enabled. */
        private fun isOffered(keyCode: Int): Boolean = when (keyCode) {
            KeyEvent.VK_ENTER -> jump.isVisible
            KeyEvent.VK_SPACE -> currentItem()?.isSelectable == true
            else -> buttonOfKey[keyCode]?.let { it.isVisible && it.isEnabled && controls.isVisible } ?: true
        }

        /** The keys that act on the draft as it is now, on as many lines as all of them take, so the buttons stay where they are. */
        private val keysHint = object : WrappedLines(TriageTexts.keys { true }) {
            // Null while the superclass is being made, which asks for the size already.
            private val all: WrappedLines? = WrappedLines(text).apply {
                font = JBUI.Fonts.smallFont()
                border = JBUI.Borders.empty(0, CommentLook.FIELD_FRAME)
            }

            override fun getPreferredSize(): Dimension {
                val own = super.getPreferredSize()
                all?.setSize(width, all.height)
                return Dimension(own.width, maxOf(own.height, all?.preferredSize?.height ?: 0))
            }
        }.apply {
            font = JBUI.Fonts.smallFont()
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.empty(0, CommentLook.FIELD_FRAME)
            isFocusable = false
        }

        /** What can be done with the draft: at the left what takes it or its mark away, at the right the usual last; out of the way while its text is edited, as the editor has buttons of its own. */
        private val controls = JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            // The frames of the buttons at both ends are in line with what is above, and so is the text over and under them.
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(TriageLook.LINE), JBUI.Borders.empty(GAP / 2, TriageLook.MARGIN - CommentLook.FIELD_FRAME, GAP, TriageLook.MARGIN - CommentLook.FIELD_FRAME))
            // Not with the text, which scrolls: what is not to be read there has to be known where the draft is accepted.
            add(JPanel(VerticalLayout(GAP / 4)).apply {
                isOpaque = false
                add(text.note.apply { border = JBUI.Borders.empty(0, CommentLook.FIELD_FRAME) })
                add(TrailingRow(JBUI.scale(TriageLook.BUTTON_GAP), leading = listOf(discard, unmark), trailing = choices.values.toList()))
            })
            add(keysHint)
        }
        private val content: JPanel = ViewportWidePanel(VerticalLayout(TriageLook.GROUP_GAP)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(TriageLook.GROUP_GAP, TriageLook.MARGIN)
            add(JPanel(VerticalLayout(GAP / 2)).apply {
                isOpaque = false
                add(line(shrinking = kindAndAuthor, kindAndAuthor, accepted, rejected, agentTag))
                add(JPanel(BorderLayout(JBUI.scale(GAP), 0)).apply {
                    isOpaque = false
                    add(line(shrinking = folder, place, folder), BorderLayout.CENTER)
                    add(jump, BorderLayout.EAST)
                })
                add(condition)
            })
            add(problem)
            add(codeCards)
            add(textRow)
            add(editorSlot)
        }
        private val contentScroll: JScrollPane = ScrollPaneFactory.createScrollPane(content, true).apply {
            viewport.isOpaque = false
            isOpaque = false
            // What there is room for changes with the view, and with how many lines the texts take in it.
            val room = object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) = leaveRoomForText()
            }
            viewport.addComponentListener(room)
            content.addComponentListener(room)
        }

        /** The draft [contentScroll] was last scrolled for: another one is shown from its top. */
        private var scrolledFor: DraftId? = null

        /** The lines over the list and over the draft, beside each other in a wide window: as tall as each other. */
        private val overList: HeadLine = HeadLine(TriageRow.LEFT) { overDetail }.apply { add(selectAll, BorderLayout.CENTER) }
        private val overDetail: HeadLine = HeadLine(TriageLook.MARGIN) { overList }.apply {
            add(position, BorderLayout.CENTER)
            add(line(shrinking = null, previous, next), BorderLayout.EAST)
        }
        private val detail = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(overDetail, BorderLayout.NORTH)
            add(contentScroll, BorderLayout.CENTER)
            add(controls, BorderLayout.SOUTH)
        }

        // ---- states -------------------------------------------------------------------------------------------------
        private val loadingText = plainLabel(UiReviewBundle.message("triage.loading")).apply { icon = AnimatedIcon.Default() }
        private val failedText = plainLabel().apply { foreground = NamedColorUtil.getErrorForeground() }
        private val cards = JPanel(CardLayout())

        val root: JComponent = object : JPanel(BorderLayout()), UiDataProvider {
            override fun uiDataSnapshot(sink: DataSink) {
                sink[GitDataKeys.REVIEW_KEY] = vm.key
            }
        }

        init {
            val group = ButtonGroup()
            filters.forEach { (filter, button) ->
                group.add(button)
                button.isOpaque = false
                button.addActionListener { if (button.isSelected) vm.setFilter(filter) }
            }
            publishAccepted.addActionListener { vm.publishAccepted(shownAccepted) }
            publishSelected.addActionListener { vm.publishSelected(model.items.map { it.draft }) }
            // Any of these can come where another was, or show the next draft where the one before was marked.
            fun JButton.onFirstClick(act: (Draft) -> Boolean) = addActionListener { onSettled(vm, keys, act, TriageKeys.REPLACED_BUTTON_MILLIS) }
            accept.onFirstClick(vm::accept)
            reject.onFirstClick(vm::reject)
            publish.onFirstClick(vm::publish)
            edit.onFirstClick {
                editCurrent()
                true
            }

            val split = object : OnePixelSplitter(false, LIST_SHARE) {
                override fun doLayout() {
                    val stacked = width < JBUI.scale(SIDE_BY_SIDE_WIDTH)
                    if (width > 0 && orientation != stacked) orientation = stacked
                    super.doLayout()
                }
            }.apply {
                firstComponent = JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(overList, BorderLayout.NORTH)
                    add(ScrollPaneFactory.createScrollPane(list, true), BorderLayout.CENTER)
                }
                secondComponent = detail
            }
            cards.add(centered(plainLabel(UiReviewBundle.message("triage.empty")).apply { foreground = UIUtil.getContextHelpForeground() }), TriageCards.EMPTY)
            cards.add(centered(loadingText), TriageCards.LOADING)
            cards.add(centered(JPanel(VerticalLayout(GAP)).apply {
                isOpaque = false
                add(failedText)
                add(ActionLink(UiReviewBundle.message("triage.try.again")) { vm.reload() })
            }), TriageCards.FAILED)
            cards.add(split, TriageCards.SHOWN)
            root.add(header, BorderLayout.NORTH)
            root.add(cards, BorderLayout.CENTER)

            list.addListSelectionListener { event ->
                if (!event.valueIsAdjusting && !updatingList) list.selectedValue?.let { vm.show(it.id) }
            }
            list.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    val index = list.locationToIndex(e.point)
                    if (index < 0 || !list.getCellBounds(index, index).contains(e.point)) return
                    val item = model.getElementAt(index)
                    if (e.x - list.getCellBounds(index, index).x <= TriageRow.boxWidth()) {
                        vm.setSelected(item.draft, item.id !in shownSelected)
                    } else if (e.clickCount == 2) {
                        vm.jump(item.id)
                    }
                }
            })
            bindKeys()
            follow()
            readWhenInFront()
        }

        /**
         * Has the pull request read again now, each time this view is shown again, and when the IDE's window is active
         * again with it in front, that last one not within [ACTIVATION_PAUSE] of the time before.
         */
        private fun readWhenInFront() {
            var last = time.markNow()
            fun read() {
                last = time.markNow()
                vm.readPullRequestAgain()
            }
            read()
            var wasHidden = false
            root.addHierarchyListener { event ->
                if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() == 0L) return@addHierarchyListener
                if (!isInFront(root)) wasHidden = true
                else if (wasHidden) {
                    wasHidden = false
                    read()
                }
            }
            val activation = Disposer.newDisposable("Draft triage in front")
            scope.coroutineContext.job.invokeOnCompletion { Disposer.dispose(activation) }
            ApplicationManager.getApplication().messageBus.connect(activation).subscribe(ApplicationActivationListener.TOPIC, object : ApplicationActivationListener {
                override fun applicationActivated(ideFrame: IdeFrame) {
                    if (isInFront(root) && last.elapsedNow() >= ACTIVATION_PAUSE) read()
                }
            })
        }

        private fun shownItems(): List<TriageItem> = (vm.content.value as? TriageContent.Shown)?.items.orEmpty()

        private fun currentId(): DraftId? = vm.current.value

        /** Runs [act] on the draft as this view last showed it. */
        private fun onShown(act: (Draft) -> Boolean) {
            onShown(vm, keys.shownId, act)
        }

        private fun currentItem(): TriageItem? = currentId()?.let { id -> shownItems().firstOrNull { it.id == id } }

        // ---- keys ---------------------------------------------------------------------------------------------------

        private fun bindKeys() {
            val bindings = keyBindings(vm, edit = ::editCurrent, discard = ::askDiscardCurrent, offered = ::isOffered)
            // The list's own map first: it would otherwise take Space (and arrows) for its own selection.
            keys.install(list, JComponent.WHEN_FOCUSED, bindings, ::typing)
            keys.install(root, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, bindings, ::typing)
        }

        private fun typing(): Boolean {
            val owner: Component = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return false
            return SwingUtilities.isDescendingFrom(owner, editorSlot) || (owner is JTextComponent && owner.isEditable)
        }

        // ---- actions --------------------------------------------------------------------------------------------------

        private fun editCurrent() {
            val id = currentId() ?: return
            when (val editor = vm.edit(id)) {
                is TriageEditor.Comment -> editor.editor.requestFocus(this)
                is TriageEditor.Task -> editor.editor.requestFocus(this)
                null -> Unit
            }
        }

        private fun askDiscardCurrent() {
            val item = currentItem() ?: return
            if (item.beingEdited || item.condition is DraftCondition.BeingPublished || item.condition is DraftCondition.Busy) return
            if (ask(UiReviewBundle.message("triage.discard.title"), UiReviewBundle.message("triage.discard.message"), UiReviewBundle.message("triage.discard.yes"))) vm.discard(item.id)
        }

        /** Selects every draft as the list shows it, or none of those when all are; what the filter leaves out stays as it is. */
        private fun selectAllOrNone() {
            val listed = model.items
            vm.selectAll(listed.map { it.draft }, selected = selectionOf(listed, shownSelected) != ThreeStateCheckBox.State.SELECTED)
            // The click has changed the box itself: it is drawn again once the view is told what came of it.
            showSelection()
        }

        private fun showSelection() {
            val listed = model.items
            selectAll.state = selectionOf(listed, shownSelected)
            selectAll.isEnabled = listed.any { it.isSelectable }
        }

        private fun askDiscardSelected() {
            val count = vm.selected.value.size
            if (count == 0) return
            if (ask(UiReviewBundle.message("triage.discard.selected.title"), UiReviewBundle.message("triage.discard.selected.message", count), UiReviewBundle.message("triage.discard.yes"))) {
                vm.discardSelected()
            }
        }

        private fun askDiscardRejected() {
            // Those counted when the user was asked, whatever is rejected or listed by the time of the answer.
            val rejected = shownRejected
            if (rejected.isEmpty()) return
            if (ask(UiReviewBundle.message("triage.discard.rejected.title"), UiReviewBundle.message("triage.discard.rejected.message", rejected.size), UiReviewBundle.message("triage.discard.yes"))) {
                vm.discardRejected(rejected)
            }
        }

        private fun ask(title: String, message: String, yes: String): Boolean =
            MessageDialogBuilder.yesNo(title, message).yesText(yes).noText(UiReviewBundle.message("review.cancel")).ask(root)

        private fun copyCurrent() {
            val id = currentId() ?: return
            vm.textOf(id)?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) }
        }

        // ---- following the view model -------------------------------------------------------------------------------

        private fun follow() {
            onUi(vm.content) { showContent(it) }
            onUi(combine(vm.current, vm.content, vm.selected) { id, _, _ -> id }) { showCurrent() }
            onUi(vm.selected) {
                shownSelected = it
                showSelection()
                list.repaint()
            }
            onUi(vm.filter) { filters[it]?.isSelected = true }
            // With the AI features off, choosing between the user's drafts and an agent's is offered only when there are any of
            // an agent's. Once offered it stays, so it never goes from under the pointer, until that setting itself is changed.
            onUi(
                combine(AgentPermissionSettings.getInstance().stateFlow, vm.content, vm.filter) { settings, content, filter ->
                    settings.aiFeatures to (settings.aiFeatures || filter != TriageFilter.BOTH || (content as? TriageContent.Shown)?.anyByAgent == true)
                }.runningReduce { before, now -> if (before.first == now.first) now.first to (before.second || now.second) else now },
            ) { (_, offered) -> filters.values.forEach { it.isVisible = offered } }
            onUi(vm.mentions) { showCurrent() }
            onUi(vm.code) { showCode(it) }
            onUi(vm.editor) { showEditor(it) }
            onUi(
                combine(vm.publishState, vm.discardState, vm.selected, vm.blockedReason, vm.content) { publishing, discarding, selected, reason, content ->
                    Batch(publishing, discarding, selected.size, reason, (content as? TriageContent.Shown)?.accepted.orEmpty(), (content as? TriageContent.Shown)?.leftOut.orEmpty(), (content as? TriageContent.Shown)?.items.orEmpty().map { it.draft }.filter { it.triage == TriageState.REJECTED })
                }.combine(vm.unselectedAsChanged) { batch, changed -> batch.copy(unselected = changed) },
            ) { showBatch(it) }
            onUi(combine(vm.blockedReason, vm.content) { reason, content -> reason.takeIf { hasDrafts(content) } }) { say(blocked, it) }
            onUi(vm.storeNotice) { say(notice, it) }
            onUi(vm.keptEditNotice) {
                keptEdit.text = it.orEmpty()
                keptEdit.isVisible = it != null
                headerChanged()
            }
        }

        private fun hasDrafts(content: TriageContent): Boolean = content is TriageContent.Shown && content.total > 0

        /** Shows [text] on the header's line [label], or hides the line. */
        private fun say(label: JLabel, text: String?) {
            label.text = text.orEmpty()
            label.toolTipText = text?.let(::plainText)
            label.isVisible = text != null
            headerChanged()
        }

        private fun headerChanged() {
            header.isVisible = header.components.any { it.isVisible }
            header.revalidate()
            header.repaint()
        }

        private fun showContent(content: TriageContent) {
            overDrafts.isVisible = hasDrafts(content)
            headerChanged()
            val layout = cards.layout as CardLayout
            when (content) {
                TriageContent.Loading -> layout.show(cards, TriageCards.LOADING)
                is TriageContent.Failed -> {
                    failedText.text = content.message
                    failedText.toolTipText = content.details?.let(::plainText)
                    layout.show(cards, TriageCards.FAILED)
                }
                is TriageContent.Shown -> {
                    layout.show(cards, if (content.total == 0) TriageCards.EMPTY else TriageCards.SHOWN)
                    counts.text = TriageTexts.counts(content.counts)
                    counts.toolTipText = plainText(counts.text)
                    list.emptyText.text = UiReviewBundle.message(if (content.total == 0) "triage.empty" else "triage.empty.filtered")
                    updatingList = true
                    try {
                        model.replaceAll(content.items)
                    } finally {
                        updatingList = false
                    }
                    showSelection()
                }
            }
        }

        private fun showCurrent() {
            val item = currentItem()
            keys.shown(item?.let { ShownDraft(it.draft) })
            updatingList = true
            try {
                val index = item?.let { shownItems().indexOf(it) } ?: -1
                if (index >= 0) {
                    list.selectedIndex = index
                    list.ensureIndexIsVisible(index)
                } else {
                    list.clearSelection()
                }
            } finally {
                updatingList = false
            }
            list.repaint()
            detail.isVisible = item != null
            if (item == null) return
            val items = shownItems()
            position.text = UiReviewBundle.message("triage.position", items.indexOf(item) + 1, items.size)
            previous.isEnabled = items.firstOrNull() != item
            next.isEnabled = items.lastOrNull() != item
            kindAndAuthor.text = TriageTexts.kindAndAuthor(item)
            kindAndAuthor.toolTipText = plainText(kindAndAuthor.text)
            accepted.isVisible = item.triage == TriageState.ACCEPTED
            rejected.isVisible = item.triage == TriageState.REJECTED
            agentTag.isVisible = item.isByAgent
            showPlace(item.place)
            val state = TriageTexts.condition(item)
            val wrong = state?.takeIf { it.second }?.first
            condition.text = state?.first.orEmpty()
            condition.toolTipText = state?.first?.let(::plainText)
            condition.isVisible = state != null && wrong == null
            problem.isVisible = wrong != null
            problem.text = wrong.orEmpty()
            val failed = item.condition is DraftCondition.Failed
            retry.show(failed, isUsable = item.whyNotRetry == null)
            retry.toolTipText = item.whyNotRetry
            dismiss.isVisible = failed
            text.show(item.id, item.draft.text, isMarkdown = item.kind != DraftKind.TASK, vm.mentions.value)
            val busy = item.condition is DraftCondition.Busy || item.condition == DraftCondition.BeingPublished
            val blockedNow = vm.blockedReason.value
            enable(accept, "triage.accept.tooltip", !busy && item.triage != TriageState.ACCEPTED)
            enable(reject, "triage.reject.tooltip", !busy && item.triage != TriageState.REJECTED)
            unmark.isVisible = item.triage != TriageState.UNREVIEWED
            enable(unmark, "triage.unmark.tooltip", !busy)
            enable(edit, "triage.edit.tooltip", !busy && blockedNow == null, blockedNow)
            enable(publish, "triage.publish.tooltip", !busy && item.whyNotPublish == null, item.whyNotPublish)
            offer(TriageChoices.of(item))
            val whyNotDiscard = when {
                item.beingEdited -> UiReviewBundle.message("triage.publish.editing")
                busy -> UiReviewBundle.message("triage.discard.busy")
                else -> null
            }
            enable(discard, "triage.discard.tooltip", whyNotDiscard == null, whyNotDiscard)
            keysHint.text = TriageTexts.keys(::isOffered)
            move.show(item.canMoveToPullRequest, isUsable = !busy && item.whyNotMove == null)
            move.toolTipText = item.whyNotMove
            move.text = UiReviewBundle.message(if (item.kind == DraftKind.TASK || item.draft.asTask) "triage.move.task" else "triage.move")
            problem.actionsChanged()
            if (scrolledFor != item.id) contentScroll.viewport.viewPosition = Point()
            scrolledFor = item.id
            leaveRoomForText()
            detail.revalidate()
            detail.repaint()
        }

        /** Shows the buttons of [offered] only. The focus does not pass from one that goes to the one that takes its place. */
        private fun offer(offered: TriageChoices) {
            for ((choice, button) in choices) {
                val isShown = choice in offered.shown
                if (!isShown && button.isFocusOwner) list.requestFocusInWindow()
                button.isVisible = isShown
                button.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, choice == offered.main)
            }
        }

        private fun enable(button: JButton, tooltip: String, isEnabled: Boolean, whyNot: String? = null) {
            button.isEnabled = isEnabled
            button.toolTipText = whyNot ?: UiReviewBundle.message(tooltip)
        }

        /** Shows where the draft goes: a file by its name first, its folder after it for as far as there is room. */
        private fun showPlace(at: DraftPlace) {
            val whole = TriageTexts.place(at)
            place.text = if (at is DraftPlace.Lines) TriageTexts.fileAndLines(at) else whole
            folder.text = (at as? DraftPlace.Lines)?.let { OutsideText.line(it.path).substringBeforeLast('/', "") }.orEmpty()
            folder.isVisible = folder.text.isNotEmpty()
            jump.isVisible = at != DraftPlace.PullRequest
            val tooltip = OutsideText.html(whole)
            place.toolTipText = tooltip
            folder.toolTipText = tooltip
        }

        private fun showCode(code: DraftCode) {
            val layout = codeCards.layout as CardLayout
            codeCards.isVisible = code != DraftCode.None
            readCodeAgain.isVisible = code is DraftCode.Failed
            when (code) {
                DraftCode.None -> Unit
                DraftCode.Loading -> {
                    codeStatus.text = UiReviewBundle.message("triage.code.loading")
                    codeStatus.icon = AnimatedIcon.Default()
                    layout.show(codeCards, CODE_STATUS_CARD)
                }
                is DraftCode.Unavailable -> status(code.reason, layout)
                is DraftCode.Failed -> status(code.message, layout)
                is DraftCode.Shown -> {
                    excerpt.show(code)
                    layout.show(codeCards, CODE_CARD)
                    leaveRoomForText()
                }
            }
            detail.revalidate()
        }

        /** Called as the text is made too, before there is anything around it. */
        private fun textChanged() {
            if (text.parent == null) return
            leaveRoomForText()
            detail.revalidate()
            detail.repaint()
        }

        /**
         * Shows only so much of the code that the start of the draft's text is in view under it, [TEXT_IN_VIEW] lines or all
         * of it. While the text is edited as much shows as without the editor, whichever of the two came first.
         */
        private fun leaveRoomForText() {
            val width = content.width - content.insets.run { left + right }
            if (!excerpt.isVisible || !codeCards.isVisible || contentScroll.viewport.height == 0 || width <= 0) return
            var room = contentScroll.viewport.height
            if (editorShown != null) {
                // Hidden, so not laid out by the view: how tall they are follows their width.
                text.layOutFor(width - copy.preferredSize.width - JBUI.scale(TriageLook.GROUP_GAP))
                controls.setSize(detail.width, controls.height)
                controls.doLayout()
                room -= controls.preferredSize.height
            }
            val whole = textRow.preferredSize.height
            val start = minOf(whole, text.heightOf(TEXT_IN_VIEW))
            // The margin under the text is only in view with the text's end. Nothing here depends on how much code shows now,
            // or showing less of it could make room for more again.
            val margins = content.insets.top + if (whole > start) 0 else content.insets.bottom
            val shown = content.components.filter { it.isVisible && it !== textRow && it !== editorSlot } + textRow + editorSlot
            val others = shown.filter { it !== codeCards && it !== textRow && it !== editorSlot }.sumOf { it.preferredSize.height } + (shown.size - 1) * JBUI.scale(TriageLook.GROUP_GAP)
            excerpt.fit(room - margins - others - start)
        }

        private fun status(text: String, layout: CardLayout) {
            codeStatus.text = text
            codeStatus.toolTipText = plainText(text)
            codeStatus.icon = null
            layout.show(codeCards, CODE_STATUS_CARD)
        }

        private fun showEditor(editor: TriageEditor?) {
            val shown = when (editor) {
                is TriageEditor.Comment -> editor.editor
                is TriageEditor.Task -> editor.editor
                null -> null
            }
            if (shown === editorShown) return
            editorScope?.cancel()
            editorScope = null
            editorSlot.removeAll()
            editorShown = shown
            if (editor != null) {
                val child = scope.supervisedChildScope()
                editorScope = child
                editorSlot.add(
                    when (editor) {
                        is TriageEditor.Comment -> CommentComponents.editor(child, project, editor.editor, author = null, focusOwner = this)
                        is TriageEditor.Task -> TasksPanel.roomyEditor(child, project, editor.editor, opener = this)
                    },
                    BorderLayout.CENTER,
                )
            }
            textRow.isVisible = editor == null
            controls.isVisible = editor == null
            keysHint.text = TriageTexts.keys(::isOffered)
            editorSlot.revalidate()
            editorSlot.repaint()
            bringEditorIntoView = editor != null
        }

        private data class Batch(val publishing: PublishAllState, val discarding: DiscardAllState, val selected: Int, val blocked: String?, val accepted: List<Draft>, val leftOut: Map<LeftOutReason, Int>, val rejected: List<Draft>, val unselected: Int = 0)

        private fun showBatch(batch: Batch) {
            val (message, error, details) = TriageTexts.batch(batch.publishing, batch.discarding, batch.unselected)
            if (batch.publishing is PublishAllState.Finished || batch.publishing is PublishAllState.Failed) vm.resultShown()
            val busy = batch.publishing is PublishAllState.Publishing || batch.discarding is DiscardAllState.Discarding
            batchRow.show(message, busy, error, details)
            headerChanged()
            resume.isVisible = !busy && batch.publishing is PublishAllState.Failed && !batch.publishing.verdictFailed && batch.blocked == null
            dismissBatch.isVisible = !busy && (batch.publishing is PublishAllState.Failed || batch.publishing is PublishAllState.Finished || batch.discarding is DiscardAllState.Incomplete || batch.unselected > 0)
            shownAccepted = batch.accepted
            publishAccepted.text = UiReviewBundle.message("triage.publish.accepted.count", batch.accepted.size)
            publishAccepted.isEnabled = !busy && batch.blocked == null && batch.accepted.isNotEmpty()
            publishAccepted.toolTipText = batch.blocked ?: UiReviewBundle.message("triage.batch.busy").takeIf { busy } ?: TriageTexts.acceptedNote(batch.accepted.size, batch.leftOut)
            publishSelected.text = UiReviewBundle.message("triage.publish.selected.count", batch.selected)
            publishSelected.isEnabled = !busy && batch.blocked == null && batch.selected > 0
            publishSelected.toolTipText = batch.blocked
                ?: UiReviewBundle.message("triage.batch.busy").takeIf { busy }
                ?: UiReviewBundle.message("triage.publish.selected.none").takeIf { batch.selected == 0 }
            val whyNotDiscard = when {
                busy -> UiReviewBundle.message("triage.batch.busy")
                batch.selected == 0 -> UiReviewBundle.message("triage.discard.selected.none")
                else -> null
            }
            shownRejected = batch.rejected
            discardRejected.text = UiReviewBundle.message("triage.discard.rejected", batch.rejected.size)
            discardRejected.show(batch.rejected.isNotEmpty(), isUsable = !busy)
            discardRejected.toolTipText = UiReviewBundle.message(if (busy) "triage.batch.busy" else "triage.discard.rejected.tooltip")
            enable(discardSelected, "triage.discard.selected.tooltip", whyNotDiscard == null, whyNotDiscard)
        }

        private fun <T> onUi(flow: Flow<T>, show: (T) -> Unit): Job = scope.launch(Dispatchers.EDT) { flow.collect { show(it) } }
    }

    private object TriageCards {
        const val LOADING = "loading"
        const val EMPTY = "empty"
        const val FAILED = "failed"
        const val SHOWN = "shown"
    }

    /** A line over a part of the view, set off by a line under it, and never less tall than the one [beside] it. */
    private class HeadLine(left: Int, private val beside: () -> HeadLine?) : JPanel(BorderLayout()) {
        init {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(TriageLook.LINE), JBUI.Borders.empty(GAP / 2, left, GAP / 2, TriageLook.MARGIN))
        }

        private fun own(): Dimension = super.getPreferredSize()

        override fun getPreferredSize(): Dimension = own().let { Dimension(it.width, maxOf(it.height, beside()?.own()?.height ?: 0)) }

        override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)
    }

    /** A button named by the message [key]. */
    private fun buttonNamed(key: String): JButton = JButton(UiReviewBundle.message(key)).apply { isOpaque = false }

    /** [components] in one line, vertically centred; [shrinking] gives way when there is not room for all. */
    private fun line(shrinking: JComponent?, vararg components: JComponent): JPanel = JPanel(LineLayout(JBUI.scale(GAP), shrinking)).apply {
        isOpaque = false
        components.forEach(::add)
    }

    /** Shows one card, at that card's own height. */
    private class ShownCardLayout : CardLayout() {
        override fun preferredLayoutSize(parent: Container): Dimension = parent.components.firstOrNull { it.isVisible }?.preferredSize ?: Dimension()

        override fun minimumLayoutSize(parent: Container): Dimension = Dimension(0, preferredLayoutSize(parent).height)
    }

    private fun centered(component: JComponent): JComponent = JPanel(java.awt.GridBagLayout()).apply {
        isOpaque = false
        add(component)
    }
}
