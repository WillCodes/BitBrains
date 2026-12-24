package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.InlineIconButton
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.CommentMarkdown
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.ui.timeline.PullRequestTimelineViewModel
import org.willcodes.bitbrains.ui.timeline.TimelineContent
import org.willcodes.bitbrains.ui.timeline.TimelineItem
import org.willcodes.bitbrains.ui.timeline.UiTimelineBundle
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.ActionListener
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.text.BadLocationException
import javax.swing.text.DefaultHighlighter
import javax.swing.text.JTextComponent

/**
 * Find in the timeline: Ctrl+F (the IDE's Find shortcut) opens a bar above it with the text to find, how many places
 * hold it and which one is shown, and previous, next and close buttons. Enter goes to the next place, Shift+Enter to
 * the previous one, Escape closes the bar and gives the focus back.
 *
 * The text is looked for in what the timeline lists, not only in what is built and shown: the description, every comment
 * and reply and the activity lines, in older batches and folded threads too. A place is marked in the text of the
 * comment it was found in, never in other text near it. Going to a place shows its entry (older batches and its
 * thread unfolded as needed) and marks the place in the text; the places shown are marked, the current one apart. The
 * count follows the timeline as it changes.
 */
internal class TimelineFind(
    private val scope: CoroutineScope,
    private val vm: PullRequestTimelineViewModel,
    private val content: TimelineContentPanel,
) {
    /**
     * One place the text was found: the [occurrence]th (from 0) in the text of [body] (the key its text pane carries as
     * [CommentComponents.BODY_OF]; null for an event's line) in entry [item].
     */
    private class Match(val item: TimelineItem, val thread: CommentThreadViewModel?, val comment: CommentViewModel?, val body: String?, val occurrence: Int)

    /** A text find looks in: a comment's, a reply's or the description's body ([body] its key), or an event's line. */
    private class Source(val thread: CommentThreadViewModel?, val comment: CommentViewModel?, val body: String?, val text: String)

    /** The plain text of each body by its key, with the markdown it was read from; kept to the bodies listed. */
    private val plainTexts = HashMap<String, Pair<String, String>>()

    val field: SearchTextField = SearchTextField(false)
    val count: JBLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    val previous: InlineIconButton = button(AllIcons.Actions.PreviousOccurence, "find.previous") { move(-1) }
    val next: InlineIconButton = button(AllIcons.Actions.NextOccurence, "find.next") { move(1) }
    private val close: InlineIconButton = button(AllIcons.Actions.Close, "find.close") { hide() }

    /** The bar, hidden until the user opens it. */
    val bar: JPanel = JPanel(BorderLayout(JBUI.scale(GAP), 0)).apply {
        isVisible = false
        background = UIUtil.getPanelBackground()
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()), JBUI.Borders.empty(GAP, PADDING))
        add(field, BorderLayout.CENTER)
        add(JPanel(HorizontalLayout(GAP, SwingConstants.CENTER)).apply {
            isOpaque = false
            add(count)
            add(previous)
            add(next)
            add(close)
        }, BorderLayout.EAST)
    }

    private var timeline: TimelineContent = vm.content.value
    private var matches: List<Match> = emptyList()
    private var current = -1
    private val marks = ArrayList<Pair<JTextComponent, Any>>()

    /** Where the focus was before the bar opened, given back when it closes. */
    private var focusBefore: Component? = null

    /** Marks the place shown once its entry is built (after showing more entries or unfolding a thread). */
    private val showLater = Timer(SHOW_RETRY_MS) { if (!markAndShow() && --showTries <= 0) stopShowing() }
    private var showTries = 0

    init {
        field.textEditor.toolTipText = UiTimelineBundle.message("find.tooltip")
        field.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = search(keepPlace = false)
        })
        field.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ENTER -> {
                        move(if (e.isShiftDown) -1 else 1)
                        e.consume()
                    }
                    KeyEvent.VK_ESCAPE -> {
                        hide()
                        e.consume()
                    }
                }
            }
        })
        // The timeline changes as comments arrive, batches show and threads unfold: the places are found again.
        scope.bind(vm.content) { value ->
            timeline = value
            if (bar.isVisible) search(keepPlace = true)
        }
        update()
    }

    /** Opens the bar with the focus in its field, its text selected. */
    fun open() {
        if (!bar.isVisible) focusBefore = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.takeUnless { SwingUtilities.isDescendingFrom(it, bar) }
        bar.isVisible = true
        bar.revalidate()
        field.textEditor.selectAll()
        field.textEditor.requestFocusInWindow()
        search(keepPlace = true)
    }

    /** Closes the bar, clears the marks and gives the focus back to the timeline. */
    fun hide() {
        bar.isVisible = false
        stopShowing()
        clearMarks()
        matches = emptyList()
        current = -1
        bar.revalidate()
        val back = focusBefore?.takeIf { it.isShowing } ?: content
        focusBefore = null
        back.requestFocusInWindow()
    }

    /** How many places hold the text, and the one shown (0-based; -1 for none). */
    val found: Pair<Int, Int> get() = matches.size to current

    /** Finds the text again in everything the timeline lists; [keepPlace] stays at the place shown when it still holds it. */
    fun search(keepPlace: Boolean) {
        val query = field.text.trim()
        val before = matches.getOrNull(current)
        matches = if (query.isEmpty()) emptyList() else find(query)
        current = when {
            matches.isEmpty() -> -1
            keepPlace && before != null -> matches.indexOfFirst { it.item.id == before.item.id && it.body == before.body && it.occurrence == before.occurrence }.takeIf { it >= 0 } ?: 0
            else -> 0
        }
        update()
        when {
            !keepPlace -> go()
            // Still on the way to the place shown: it is shown once built.
            showTries > 0 -> if (markAndShow()) stopShowing()
            else -> markAndShow(scroll = false)
        }
    }

    /** Goes [step] places on (1 next, -1 previous), round from the last place to the first and back. */
    fun move(step: Int) {
        if (matches.isEmpty()) return
        current = Math.floorMod(current + step, matches.size)
        update()
        go()
    }

    private fun find(query: String): List<Match> {
        val result = ArrayList<Match>()
        val listed = HashSet<String>()
        for (item in timeline.all) {
            for (source in sources(item)) {
                source.body?.let(listed::add)
                var occurrence = 0
                var from = 0
                while (true) {
                    val at = source.text.indexOf(query, from, ignoreCase = true)
                    if (at < 0) break
                    result += Match(item, source.thread, source.comment, source.body, occurrence++)
                    from = at + query.length
                }
            }
        }
        plainTexts.keys.retainAll(listed)
        return result
    }

    /** The texts of [item] as shown, in the order shown: a thread's first comment, then its replies. */
    private fun sources(item: TimelineItem): List<Source> = when (item) {
        is TimelineItem.Description -> listOf(item.entity.asString().let { key -> Source(null, null, key, plain(key, item.text, item.mentions)) })
        is TimelineItem.GeneralThread -> threadSources(item.thread)
        is TimelineItem.CodeThread -> threadSources(item.thread)
        is TimelineItem.Event -> listOf(Source(null, null, null, TimelinePresentation.eventText(item)))
    }

    private fun threadSources(thread: CommentThreadViewModel) = (listOf(thread.root) + thread.replies).filterNot { it.isDeleted }.map { comment ->
        val key = comment.id.asString()
        Source(thread, comment, key, plain(key, comment.body, comment.mentions))
    }

    /** [markdown]'s plain text, read once for each body [key] and text. */
    private fun plain(key: String, markdown: String, mentions: MentionDirectory): String {
        plainTexts[key]?.takeIf { it.first == markdown }?.let { return it.second }
        val text = CommentMarkdown.toPlainText(markdown, MAX_TEXT, mentions)
        plainTexts[key] = markdown to text
        return text
    }

    /** Shows the entry of the place shown (more entries, its thread unfolded) and marks the place once it is built. */
    private fun go() {
        val match = matches.getOrNull(current) ?: return clearMarks()
        if (timeline.items.none { it.id == match.item.id }) {
            val comment = match.comment
            if (comment != null) vm.reveal(comment.id) else vm.showAll()
        }
        match.thread?.let { thread ->
            if (vm.isFoldable(match.item) && match.item.id !in vm.unfolded.value) vm.setUnfolded(match.item, true)
            if (thread.layout.value.hiddenCount > 0) thread.expand()
        }
        if (!markAndShow()) {
            showTries = SHOW_TRIES
            showLater.restart()
        }
    }

    private fun stopShowing() {
        showLater.stop()
        showTries = 0
    }

    /**
     * Marks the places in the entries built, each in its own body, the current one apart, and scrolls to the current one
     * when [scroll]; false while the current place's body is not built yet.
     */
    private fun markAndShow(scroll: Boolean = true): Boolean {
        clearMarks()
        val query = field.text.trim()
        if (query.isEmpty() || matches.isEmpty()) return true
        val entries = HashMap<String, TimelineEntry>()
        showing(content).filterIsInstance<TimelineEntry>().forEach { entries.putIfAbsent(it.item.id, it) }
        val bodies = HashMap<Pair<String, String>, List<Pair<JTextComponent, Int>>?>()
        var shown = matches.getOrNull(current) == null
        matches.forEachIndexed { index, match ->
            val entry = entries[match.item.id] ?: return@forEachIndexed
            val chosen = index == current
            val body = match.body
            if (body == null) {
                // An event's line: its entry is shown.
                if (chosen) {
                    shown = true
                    if (scroll) content.move { entry.scrollRectToVisible(Rectangle(0, 0, entry.width, entry.height)) }
                }
                return@forEachIndexed
            }
            val places = bodies.getOrPut(match.item.id to body) { places(entry, body, query) }
            val place = places?.getOrNull(match.occurrence)
            if (place != null) {
                mark(place.first, place.second, place.second + query.length, chosen)
                if (chosen) {
                    shown = true
                    if (scroll) scrollTo(place.first, place.second)
                }
            } else if (chosen && places != null) {
                // The body is built but shows its text differently than it reads: the entry itself is shown.
                shown = true
                if (scroll) content.move { entry.scrollRectToVisible(Rectangle(0, 0, entry.width, entry.height)) }
            }
        }
        if (shown && scroll) stopShowing()
        return shown
    }

    /** The places [query] shows in the text of [entry]'s body [body], in order; null while that body is not built. */
    private fun places(entry: TimelineEntry, body: String, query: String): List<Pair<JTextComponent, Int>>? {
        val panes = showing(entry).filterIsInstance<JTextComponent>().filter { it.getClientProperty(CommentComponents.BODY_OF) == body }.toList()
        if (panes.isEmpty()) return null
        val result = ArrayList<Pair<JTextComponent, Int>>()
        for (text in panes) {
            val value = try {
                text.document.getText(0, text.document.length)
            } catch (e: BadLocationException) {
                continue
            }
            var from = 0
            while (true) {
                val at = value.indexOf(query, from, ignoreCase = true)
                if (at < 0) break
                result += text to at
                from = at + query.length
            }
        }
        return result
    }

    private fun mark(text: JTextComponent, start: Int, end: Int, chosen: Boolean) {
        try {
            marks += text to text.highlighter.addHighlight(start, end, DefaultHighlighter.DefaultHighlightPainter(if (chosen) currentColor() else searchColor()))
        } catch (e: BadLocationException) {
            // The text changed since it was read: it is marked on the next search.
        }
    }

    private fun scrollTo(text: JTextComponent, start: Int) {
        val area = try {
            text.modelToView2D(start)?.bounds?.let { Rectangle(it.x, it.y, maxOf(it.width, 1), it.height) }
        } catch (e: BadLocationException) {
            null
        } ?: Rectangle(0, 0, text.width, text.height)
        content.move { text.scrollRectToVisible(area) }
    }

    private fun clearMarks() {
        marks.forEach { (text, tag) -> text.highlighter.removeHighlight(tag) }
        marks.clear()
    }

    private fun update() {
        count.text = when {
            field.text.isBlank() -> ""
            matches.isEmpty() -> UiTimelineBundle.message("find.none")
            else -> UiTimelineBundle.message("find.count", current + 1, matches.size)
        }
        previous.isEnabled = matches.size > 1
        next.isEnabled = matches.size > 1
    }

    companion object {
        private const val GAP = 4
        private const val PADDING = 8
        private const val MAX_TEXT = 100_000
        private const val SHOW_RETRY_MS = 100
        private const val SHOW_TRIES = 30

        /** Adds find to [root], with its bar at the top, for the timeline [content] showing [vm]'s entries. */
        fun install(scope: CoroutineScope, vm: PullRequestTimelineViewModel, root: JComponent, content: TimelineContentPanel): TimelineFind {
            val find = TimelineFind(scope, vm, content)
            root.add(find.bar, BorderLayout.NORTH)
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = find.open()
            }.registerCustomShortcutSet(CommonShortcuts.getFind(), root)
            return find
        }

        private fun button(icon: Icon, tooltip: String, run: () -> Unit) =
            InlineIconButton(icon, disabledIcon = IconLoader.getDisabledIcon(icon)).apply {
                this.tooltip = UiTimelineBundle.message(tooltip)
                accessibleContext?.accessibleName = UiTimelineBundle.message(tooltip)
                withBackgroundHover = true
                actionListener = ActionListener { run() }
            }

        private fun searchColor(): Color =
            EditorColorsManager.getInstance().globalScheme.getAttributes(EditorColors.TEXT_SEARCH_RESULT_ATTRIBUTES)?.backgroundColor
                ?: JBColor.namedColor("SearchMatch.startBackground", JBColor(0xFFE66E, 0x5C5332))

        private fun currentColor(): Color =
            EditorColorsManager.getInstance().globalScheme.getColor(EditorColors.SELECTION_BACKGROUND_COLOR) ?: UIUtil.getListSelectionBackground(true)

        private fun showing(root: Component): Sequence<Component> = sequence {
            if (!root.isVisible) return@sequence
            yield(root)
            if (root is Container) root.components.forEach { yieldAll(showing(it)) }
        }
    }
}
