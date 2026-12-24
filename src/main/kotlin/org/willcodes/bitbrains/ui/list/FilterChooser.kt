package org.willcodes.bitbrains.ui.list

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.ui.popup.util.PopupUtil
import com.intellij.openapi.util.TextRange
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.ScrollingUtil
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.render.RenderingUtil
import com.intellij.ui.speedSearch.SpeedSearchUtil
import com.intellij.util.ui.JBDimension
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import com.intellij.openapi.util.Disposer
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.ui.text.labelAndTooltipText
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.AWTEvent
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Point
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import kotlin.coroutines.resume

/**
 * The content of every chooser that picks one of many things by name, such as a filter's, a branch's or a reviewer's: a
 * search field above the choices. The search field is the one component that
 * takes the keyboard focus, so it shows its caret and focus border while the user types; the arrow keys move through
 * the choices from it, Enter or a click chooses. Choices are drawn as plain text, never as markup, on the popup
 * background, with the typed text highlighted in each.
 *
 * The mouse selects the choice under it, as in the platform's choosers, and the arrow keys move on from there.
 *
 * More choices can be added while it is open ([add], [replaceItems]), for example from a server that is asked for what
 * is typed ([onQuery]); [say] tells below the choices how that goes.
 *
 * [name] is what is chosen, for screen readers; [text] is what an item shows; [searchText] is what typing matches
 * against, ignoring case; [detail] is shown greyed after the text; [isCurrent] marks the item chosen now with a check
 * mark (and selects it when the chooser opens). With [fixedWidth] the chooser is that wide however long its choices
 * are and does not measure them, so there may be thousands. [filters] is false when whoever sets the items has
 * matched them already.
 */
internal class FilterChooser<T>(
    name: String,
    items: List<T>,
    private val text: (T) -> String,
    private val searchText: (T) -> String = text,
    private val detail: (T) -> String? = { null },
    private val isCurrent: ((T) -> Boolean)? = null,
    private val fixedWidth: Int? = null,
    private val filters: Boolean = true,
) {
    /** Called with the item the user chose. */
    var onChosen: (T) -> Unit = {}

    /** Called with what is typed, trimmed, each time it changes and the choices are filtered by it. */
    var onQuery: (String) -> Unit = {}

    /** While it answers false, Enter and clicks choose nothing: the choices listed are not those asked for. */
    var mayChoose: () -> Boolean = { true }

    /** False while more choices are still looked for: only once that ended does an empty list say that nothing matches. */
    var settled: Boolean = true
        set(value) {
            field = value
            list.emptyText.text = if (value) UiListBundle.message("chooser.empty") else ""
        }

    /** Every item, also those the typed text leaves out. */
    private val items = items.toMutableList()

    val searchField: SearchTextField = SearchTextField(false)

    private val model = CollectionListModel(items)

    /** What is typed in the search field now, trimmed. */
    var query: String = ""
        private set

    val list: JBList<T> = JBList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        // The search field keeps the focus; the list only shows where the arrow keys are.
        isFocusable = false
        visibleRowCount = VISIBLE_ROWS
        background = JBUI.CurrentTheme.Popup.BACKGROUND
        emptyText.text = UiListBundle.message("chooser.empty")
        accessibleContext.accessibleName = UiListBundle.message("chooser.list", name)
        // The list never has the focus (the search field keeps it), yet its selection is the one the keys move.
        putClientProperty(RenderingUtil.ALWAYS_PAINT_SELECTION_AS_FOCUSED, true)
        cellRenderer = object : ColoredListCellRenderer<T>() {
            override fun customizeCellRenderer(list: JList<out T>, value: T?, index: Int, selected: Boolean, hasFocus: Boolean) {
                ipad = UIUtil.getListCellPadding()
                if (!selected) background = list.background
                if (value == null) return
                val chosen = isCurrent?.invoke(value)
                if (chosen != null) icon = if (chosen) AllIcons.Actions.Checked else EmptyIcon.ICON_16
                // The check mark said in words for screen readers.
                getAccessibleContext().accessibleDescription = if (chosen == true) UiListBundle.message("chooser.current") else null
                val shown = text(value)
                append(shown)
                SpeedSearchUtil.applySpeedSearchHighlighting(this, matches(shown, query), selected)
                val more = detail(value)
                more?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                toolTipText = if (list.visibleRect.width in 1 until preferredSize.width) labelAndTooltipText(listOfNotNull(shown, more).joinToString("  ")) else null
            }
        }
        if (fixedWidth != null) {
            // Every row is as high as an empty one and as wide as the list, so none of them needs measuring.
            fixedCellHeight = cellRenderer.getListCellRendererComponent(this, null, 0, false, false).preferredSize.height
            fixedCellWidth = 1
        }
    }

    /** Says below the choices how the search for more goes; hidden until there is something to say. */
    val note: JBLabel = plainLabel(" ").apply { foreground = UIUtil.getContextHelpForeground() }

    /** Tries again what failed; shown beside the [note] that says so. */
    val retry: ActionLink = ActionLink(UiListBundle.message("chooser.retry")) {
        // The search field takes the focus back from the link, which goes.
        searchField.textEditor.requestFocusInWindow()
        onRetry?.invoke()
    }.apply { isVisible = false }
    private var onRetry: (() -> Unit)? = null

    private val footer = JPanel(BorderLayout(JBUI.scale(FOOTER_GAP), 0)).apply {
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.empty(4, 8)
        add(note, BorderLayout.CENTER)
        add(retry, BorderLayout.EAST)
    }

    /** The scroll pane of the choices. */
    val scroll: JScrollPane = ScrollPaneFactory.createScrollPane(list, true).apply {
        viewportBorder = JBUI.Borders.empty(UIUtil.getListViewportPadding(false))
        viewport.background = JBUI.CurrentTheme.Popup.BACKGROUND
    }

    val component: JComponent = object : JPanel(BorderLayout()) {
        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { fixedWidth?.let { width = JBUI.scale(it) } }
    }.apply {
        background = JBUI.CurrentTheme.Popup.BACKGROUND
        add(searchField.apply { border = JBUI.Borders.empty(4) }, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        add(footer, BorderLayout.SOUTH)
    }

    /** The component that takes the focus when the chooser opens. */
    val preferredFocus: JComponent get() = searchField.textEditor

    init {
        searchField.textEditor.emptyText.text = UiListBundle.message("chooser.search")
        searchField.textEditor.accessibleContext.accessibleName = name
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = filter(searchField.text)
        })
        ScrollingUtil.installActions(list, searchField.textEditor)
        searchField.textEditor.addActionListener { choose() }
        val mouse = object : MouseAdapter() {
            /** Where the pointer was on the screen last. */
            private var pointer: Point? = null

            // The chooser opened under the pointer, or a hint over it went: the pointer itself did not move.
            override fun mouseEntered(e: MouseEvent) {
                pointer = e.locationOnScreen
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1) return
                val index = indexAt(e) ?: return
                list.selectedIndex = index
                choose()
            }

            // As in the platform's choosers, the choice under the mouse is the selected one; the arrow keys move on from it.
            // Events also come when the choices move under a pointer at rest, which must not undo what the keys chose.
            override fun mouseMoved(e: MouseEvent) {
                val now = e.locationOnScreen
                if (now == pointer) return
                pointer = now
                val index = indexAt(e) ?: return
                if (list.selectedIndex != index) list.selectedIndex = index
            }
        }
        list.addMouseListener(mouse)
        list.addMouseMotionListener(mouse)
        val current = isCurrent?.let { this.items.indexOfFirst(it) } ?: -1
        if (current >= 0) list.selectedIndex = current else if (model.size > 0) list.selectedIndex = 0
    }

    /**
     * The index of the choice in the row of the mouse of [e], or null when the mouse is below the last one. The end of a
     * long choice, shown over what is beside the list, belongs to its row.
     */
    private fun indexAt(e: MouseEvent): Int? {
        val index = list.locationToIndex(e.point)
        return index.takeIf { it >= 0 && list.getCellBounds(it, it)?.let { row -> e.y in row.y until row.y + row.height } == true }
    }

    /** Shows only the items whose search text contains [query], ignoring case, and selects the first. */
    fun filter(query: String) {
        this.query = query.trim()
        model.replaceAll(items.filter(::isListed))
        selectFirst()
        onQuery(this.query)
    }

    private fun isListed(item: T): Boolean = !filters || query.isEmpty() || searchText(item).contains(query, ignoreCase = true)

    private fun selectFirst() {
        if (model.isEmpty) return
        list.selectedIndex = 0
        list.ensureIndexIsVisible(0)
    }

    /** Adds [more] below the choices listed, so none of them moves and the selection stays. */
    fun add(more: List<T>) {
        items += more
        val listed = more.filter(::isListed)
        if (listed.isEmpty()) return
        val first = model.isEmpty
        model.add(listed)
        if (first) selectFirst()
    }

    /** Shows [found] instead of the choices so far, and selects the first. */
    fun replaceItems(found: List<T>) {
        items.clear()
        model.removeAll()
        add(found)
    }

    /**
     * Shows [text] below the choices, with a spinner while [busy]; with [retry], what failed is said as an error beside a
     * link that tries it again. Once something was said the line keeps its room, so the choices do not jump.
     */
    fun say(@Nls text: String, busy: Boolean = false, failed: Boolean = false, retry: (() -> Unit)? = null) {
        onRetry = retry
        this.retry.isVisible = retry != null
        note.icon = when {
            busy -> AnimatedIcon.Default()
            failed -> AllIcons.General.Error
            else -> null
        }
        note.foreground = if (failed) NamedColorUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
        note.text = text.ifEmpty { " " }
        note.toolTipText = text.takeIf { it.isNotEmpty() }?.let(::labelAndTooltipText)
        if (text.isNotEmpty() && !footer.isVisible) {
            footer.isVisible = true
            component.revalidate()
        }
    }

    /** Chooses the selected item, if any. */
    fun choose() {
        if (mayChoose()) list.selectedValue?.let(onChosen)
    }

    /** What a mouse press does to an open chooser. */
    internal enum class OutsidePress {
        /** A press inside the chooser, or in a window that belongs to its own: it stays open and the click goes on. */
        INSIDE,

        /**
         * A press outside it, as the platform's popups do: it closes and the rest of the click is dropped, so a click
         * meant to close it acts on nothing else (and the filter that opened it does not open it again).
         */
        CLOSE,

        /** A press on another filter of the same group: it closes, and the click goes on, so that filter opens at once. */
        PASS_ON,
    }

    companion object {
        private const val VISIBLE_ROWS = 10
        private const val MIN_WIDTH = 250
        private const val FOOTER_GAP = 6

        /** Where [query] occurs in [shown], ignoring case. */
        fun matches(shown: String, query: String): List<TextRange> {
            if (query.isEmpty()) return emptyList()
            val ranges = mutableListOf<TextRange>()
            var from = shown.indexOf(query, ignoreCase = true)
            while (from >= 0) {
                ranges += TextRange(from, from + query.length)
                from = shown.indexOf(query, from + query.length, ignoreCase = true)
            }
            return ranges
        }

        /**
         * Shows a chooser named [name] of [items] at [point] and returns the item chosen, or null when the popup was
         * closed without a choice. A click on the component that opened it closes it again.
         */
        suspend fun <T> choose(point: RelativePoint, name: String, items: List<T>, text: (T) -> String, searchText: (T) -> String = text): T? =
            show(point, FilterChooser(name, items, text, searchText))

        /**
         * Marks [filters] as one group, such as the drop-downs of one search panel: while the chooser of one of them
         * is open, a click on another closes it and opens that one at once.
         */
        fun <C : JComponent> group(filters: List<C>): List<C> {
            val group = Any()
            filters.forEach { it.putClientProperty(FILTER_GROUP, group) }
            return filters
        }

        private const val FILTER_GROUP = "BitBrains.FilterChooser.Group"

        /** The filter [component] is or is in, as marked by [group], or null. */
        private fun filterOf(component: Component?): JComponent? =
            generateSequence(component) { it.parent }.filterIsInstance<JComponent>().firstOrNull { it.getClientProperty(FILTER_GROUP) != null }

        /**
         * Shows [chooser] at [point] with the focus in its search field, and returns the item chosen, or null when the
         * popup was closed without a choice. A click outside it closes it, and only a click on another filter of the
         * same [group] goes on to what was clicked.
         */
        suspend fun <T> show(point: RelativePoint, chooser: FilterChooser<T>): T? =
            withContext(Dispatchers.EDT) {
                suspendCancellableCoroutine { continuation ->
                    val popup = open(
                        point, chooser,
                        chosen = { if (continuation.isActive) continuation.resume(it) },
                        closed = { if (continuation.isActive) continuation.resume(null) },
                    )
                    continuation.invokeOnCancellation {
                        ApplicationManager.getApplication().invokeLater { popup.cancel() }
                    }
                }
            }

        /**
         * Shows [chooser] at [point] as [show] does, and returns its popup: [chosen] gets the item chosen, then the popup
         * closes; [closed] is called whenever it closes, with or without a choice.
         */
        fun <T> open(point: RelativePoint, chooser: FilterChooser<T>, chosen: (T) -> Unit, closed: () -> Unit = {}): JBPopup {
            val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(chooser.component, chooser.preferredFocus)
                .setRequestFocus(true)
                .setFocusable(true)
                .setResizable(true)
                .setMovable(false)
                .setMinSize(JBDimension(MIN_WIDTH, 0))
                // The popup closes on an outside click itself (see closeOnOutsidePress): closed by the platform, the
                // rest of that click would be swallowed.
                .setCancelOnClickOutside(false)
                .addListener(object : JBPopupListener {
                    override fun onClosed(event: LightweightWindowEvent) = closed()
                })
                .createPopup()
            chooser.onChosen = { value ->
                chosen(value)
                popup.closeOk(null)
            }
            // The component the point was given for: once that is on screen, the point's own component is the window's
            // root pane, which holds every filter and says nothing about which one was opened.
            val owner = point.originalComponent
            PopupUtil.setPopupToggleComponent(popup, owner)
            try {
                popup.show(point)
            } catch (e: RuntimeException) {
                Disposer.dispose(popup)
                throw e
            }
            // Only once it shows, so nothing is left listening when showing fails.
            if (!popup.isDisposed) closeOnOutsidePress(popup, owner)
            return popup
        }

        /** What a press on [pressed] does to a chooser showing [content], opened from [owner]. */
        internal fun outsidePress(pressed: Component?, content: Component, owner: Component?): OutsidePress {
            if (pressed != null && (SwingUtilities.isDescendingFrom(pressed, content) || isInWindowOf(pressed, content, owner))) return OutsidePress.INSIDE
            val opened = filterOf(owner) ?: return OutsidePress.CLOSE
            val other = filterOf(pressed) ?: return OutsidePress.CLOSE
            val sameGroup = other.getClientProperty(FILTER_GROUP) === opened.getClientProperty(FILTER_GROUP)
            return if (other !== opened && sameGroup) OutsidePress.PASS_ON else OutsidePress.CLOSE
        }

        /**
         * Whether [pressed] is in the window showing [content] or in one that belongs to it: the hint that shows the
         * rest of a cut-off choice, or the context menu of the search field. A chooser drawn in the window [owner] is
         * in has no window of its own.
         */
        private fun isInWindowOf(pressed: Component, content: Component, owner: Component?): Boolean {
            val window = SwingUtilities.getRootPane(content)?.parent ?: return false
            if (owner != null && SwingUtilities.isDescendingFrom(owner, window)) return false
            // The parent of a window is the window it belongs to, so this also finds a menu's submenu.
            return SwingUtilities.isDescendingFrom(pressed, window)
        }

        /**
         * Closes [popup], opened from [owner] and shown, on a mouse press outside it. Closed with the press, the rest
         * of that click is dropped, as the platform does; closed without it, for a press on another member of [owner]'s
         * [group], the click goes on to what was pressed. The popup must not close on outside clicks by itself.
         */
        private fun closeOnOutsidePress(popup: JBPopup, owner: Component?) {
            val listener = AWTEventListener { event ->
                val press = event as? MouseEvent ?: return@AWTEventListener
                if (press.id != MouseEvent.MOUSE_PRESSED || popup.isDisposed || !popup.isVisible) return@AWTEventListener
                when (outsidePress(press.component, popup.content, owner)) {
                    OutsidePress.INSIDE -> Unit
                    OutsidePress.CLOSE -> popup.cancel(press)
                    OutsidePress.PASS_ON -> popup.cancel()
                }
            }
            Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.MOUSE_EVENT_MASK)
            Disposer.register(popup) { Toolkit.getDefaultToolkit().removeAWTEventListener(listener) }
        }
    }
}
