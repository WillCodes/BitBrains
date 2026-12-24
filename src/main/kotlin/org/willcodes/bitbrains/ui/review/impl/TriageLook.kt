package org.willcodes.bitbrains.ui.review.impl

import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.comment.CommentLook
import org.willcodes.bitbrains.ui.comment.LineLayout
import org.willcodes.bitbrains.ui.review.DraftCode
import org.willcodes.bitbrains.ui.review.TriageItem
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.ListCellRenderer
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.text.DefaultCaret

/** The spaces and colours of the triage view, unscaled. */
internal object TriageLook {
    /** Between the parts of one line. */
    const val GAP: Int = 8

    /** Between two buttons, which leave some more free around their frames themselves. */
    const val BUTTON_GAP: Int = GAP - 2 * CommentLook.FIELD_FRAME

    /** Between two groups of a draft, such as what it is on and its text. */
    const val GROUP_GAP: Int = 12

    /** Between the view's edges and what it holds, as the pull request's timeline and details have it. */
    const val MARGIN: Int = 16

    val LINE: Color get() = JBUI.CurrentTheme.ToolWindow.borderColor()

    val ACCEPTED: JBColor = JBColor.namedColor("Label.successForeground", JBColor(0x208A3C, 0x5FAD65))

    val ACCEPTED_BACKGROUND: JBColor = JBColor.namedColor("BitBrains.Triage.acceptedTagBackground", JBColor(0xDDF2E1, 0x2B4030))
}

/** Text shown whole and literally in the label font: it takes as many lines as the width there is needs, and can be selected. */
internal open class WrappedLines(text: String = "") : JBTextArea() {
    init {
        withHtmlDisabled()
        this.text = text
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        font = JBUI.Fonts.label()
        staysPutOnNewText()
        addComponentListener(object : ComponentAdapter() {
            // The height follows the width, which is known only once it was laid out.
            override fun componentResized(e: ComponentEvent) = revalidate()
        })
    }

    override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)
}

/** Keeps new text from scrolling the view around it to that text's end. */
private fun JBTextArea.staysPutOnNewText() {
    (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
}

/** What scrolls in the triage view: as wide as the view, so text wraps and nothing is pushed out of it. */
internal class ViewportWidePanel(layout: LayoutManager) : JPanel(layout), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)

    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = false
}

/**
 * Shows this link while [isShown], greyed out unless [isUsable]. A link shows itself when it becomes usable and hides when
 * it no longer is, so whether it shows is said after that.
 */
internal fun ActionLink.show(isShown: Boolean, isUsable: Boolean) {
    isEnabled = isUsable
    isVisible = isShown
}

/**
 * What throws drafts away, here and on the bar of a pull request's drafts: a link, never a button, so it is not taken for
 * one of the usual steps beside it. The ellipsis in [text] says that it asks first. It stays in its place while it is off.
 */
internal fun discardLink(@Nls text: String, action: (ActionEvent) -> Unit): ActionLink = ActionLink(text) { action(it) }.apply {
    autoHideOnDisable = false
    // It has no frame that would set it apart from what comes after it.
    border = JBUI.Borders.emptyRight(TriageLook.GROUP_GAP)
}

/** What a batch of drafts is doing or came to, with [actions] at its right. A long outcome wraps, so it can be read in a narrow window too. */
internal class BatchStatusRow(vararg actions: JComponent) : JPanel(BorderLayout(JBUI.scale(TriageLook.GAP), 0)) {
    private val spinner = atTop(JBLabel(AnimatedIcon.Default()))
    private val status = WrappedLines()

    init {
        isOpaque = false
        isVisible = false
        // At the top, beside the first line of the text.
        add(spinner, BorderLayout.WEST)
        add(status, BorderLayout.CENTER)
        add(atTop(JPanel(LineLayout(JBUI.scale(TriageLook.GAP))).apply {
            isOpaque = false
            actions.forEach(::add)
        }), BorderLayout.EAST)
    }

    private fun atTop(component: JComponent) = JPanel(BorderLayout()).apply {
        isOpaque = false
        add(component, BorderLayout.NORTH)
    }

    /** Shows [text], [details] when pointed at, and that work goes on while [isBusy]; hides the row without any of it. */
    fun show(text: String, isBusy: Boolean, isError: Boolean, details: String? = null) {
        spinner.isVisible = isBusy
        if (status.text != text) status.text = text
        status.toolTipText = details?.takeIf { it.isNotEmpty() }?.let { plainText(it) }
        status.foreground = if (isError) NamedColorUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
        isVisible = isBusy || text.isNotEmpty()
    }
}

/** Why a draft is stuck, on a coloured ground of its own so it is seen first, with what can be done about it under the reason. */
internal class ProblemNote(vararg actions: JComponent) : JPanel(LineLayoutTop(TriageLook.GAP)) {
    private val message = WrappedLines()
    private val actionRow = JPanel(LineLayout(JBUI.scale(TriageLook.GROUP_GAP))).apply {
        isOpaque = false
        actions.forEach(::add)
    }

    var text: String
        get() = message.text
        set(value) {
            if (message.text != value) message.text = value
        }

    init {
        isOpaque = false
        border = JBUI.Borders.empty(TriageLook.GAP, TriageLook.GROUP_GAP)
        add(JBLabel(AllIcons.General.Warning))
        add(JPanel(VerticalLayout(TriageLook.GAP / 2)).apply {
            isOpaque = false
            add(message)
            add(actionRow)
        })
    }

    /** Shows the row of actions only while one of them shows. */
    fun actionsChanged() {
        actionRow.isVisible = actionRow.components.any { it.isVisible }
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            val arc = JBUI.scale(ARC)
            g2.color = JBUI.CurrentTheme.Banner.WARNING_BACKGROUND
            g2.fillRoundRect(0, 0, width, height, arc, arc)
            g2.color = JBUI.CurrentTheme.Banner.WARNING_BORDER_COLOR
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val ARC = 8
    }
}

/** Two components side by side at the top, the second taking the width that is left. */
private class LineLayoutTop(private val gap: Int) : LayoutManager {
    override fun addLayoutComponent(name: String?, comp: Component?) = Unit

    override fun removeLayoutComponent(comp: Component?) = Unit

    override fun preferredLayoutSize(parent: Container): Dimension {
        val (icon, content) = parent.components.map { it.preferredSize }
        val insets = parent.insets
        return Dimension(icon.width + JBUI.scale(gap) + content.width + insets.left + insets.right, maxOf(icon.height, content.height) + insets.top + insets.bottom)
    }

    override fun minimumLayoutSize(parent: Container): Dimension = Dimension(0, preferredLayoutSize(parent).height)

    override fun layoutContainer(parent: Container) {
        val insets = parent.insets
        val (icon, content) = parent.components
        val size = icon.preferredSize
        icon.setBounds(insets.left, insets.top, size.width, size.height)
        val x = insets.left + size.width + JBUI.scale(gap)
        content.setBounds(x, insets.top, (parent.width - insets.right - x).coerceAtLeast(0), parent.height - insets.top - insets.bottom)
    }
}

/**
 * The lines of code a draft is on, as the timeline shows them: numbered, on the editor's colours, the draft's own lines
 * tinted with a bar beside them. Of many lines only the first and last show, so the draft's text is never far below;
 * with little room ([fit]) the lines around the draft's own go first. Lines of its own that are left out leave a mark.
 * Long lines scroll sideways; turning the wheel over them scrolls the view they are in.
 */
internal class CodeExcerpt : JPanel(BorderLayout()) {
    private val lines = Lines(barWidth = 0)
    private val numbers = Lines(barWidth = 3)
    private val scroll = object : JBScrollPane(lines, ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED) {
        override fun processMouseWheelEvent(e: MouseWheelEvent) {
            val around = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, this@CodeExcerpt)
            if (e.isShiftDown || around == null) super.processMouseWheelEvent(e) else around.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, around))
        }
    }

    private var code: DraftCode.Shown? = null
    private var limit = MOST_ROWS

    /** The code shown, one line of text per line. */
    val text: String get() = lines.text

    init {
        isOpaque = false
        border = JBUI.Borders.customLine(JBColor.border())
        numbers.isFocusable = false
        scroll.border = JBUI.Borders.empty()
        scroll.setRowHeaderView(numbers)
        add(scroll, BorderLayout.CENTER)
    }

    fun show(shown: DraftCode.Shown) {
        code = shown
        showRows(shown)
    }

    /** Keeps this no higher than [height] from now on, but for one line that always shows. */
    fun fit(height: Int) {
        val shown = code ?: return
        // Not the insets of the lines: a bar that shows is part of those.
        val around = insets.run { top + bottom } + 2 * JBUI.scale(PADDING) + if (mayScroll(shown)) scroll.horizontalScrollBar.preferredSize.height else 0
        val fitting = ((height - around) / lines.tall).coerceIn(1, MOST_ROWS)
        if (fitting == limit) return
        limit = fitting
        showRows(shown)
    }

    /**
     * Whether any line of [code], shown now or not, is too long for the width. Asking only those shown would never come to
     * rest: the bar of a long line takes the room of a line, and leaving that long one out makes room for it again.
     */
    private fun mayScroll(code: DraftCode.Shown): Boolean {
        val room = scroll.viewport.width - 2 * JBUI.scale(PADDING * 2)
        val metrics = lines.getFontMetrics(lines.font)
        return room > 0 && code.lines.any { metrics.stringWidth(it) > room }
    }

    /** At most [limit] of [all] the lines: those around the [marked] ones as far as there is room, or of too many the first and last. */
    private fun rowsOf(all: List<Pair<Int, String>>, marked: LineRange): List<Pair<Int?, String>> {
        if (all.size <= limit) return all
        val own = all.filter { (number, _) -> number in marked.start..marked.end }
        if (own.size <= limit) {
            val before = all.count { (number, _) -> number < marked.start }
            val from = (before - (limit - own.size) / 2).coerceIn(0, all.size - limit)
            return all.subList(from, from + limit)
        }
        val from = if (limit < MOST_ROWS) own else all
        if (limit == 1) return own.take(1)
        val first = (limit * FIRST_ROWS / MOST_ROWS).coerceAtLeast(1)
        return from.take(first) + listOf(null to LEFT_OUT) + from.takeLast(limit - first - 1)
    }

    private fun showRows(shown: DraftCode.Shown) {
        val all = shown.lines.mapIndexed { index, line -> shown.firstLine + index to line }
        val rows = rowsOf(all, shown.marked)
        val width = all.lastOrNull()?.first.toString().length
        val marked = rows.map { (number, _) -> number == null || number in shown.marked.start..shown.marked.end }
        val scheme = EditorColorsManager.getInstance().globalScheme
        for (part in listOf(lines, numbers)) {
            part.font = scheme.getFont(EditorFontType.PLAIN)
            part.background = scheme.defaultBackground
            part.marked = marked
        }
        lines.foreground = scheme.defaultForeground
        numbers.foreground = scheme.getColor(EditorColors.LINE_NUMBERS_COLOR) ?: UIUtil.getContextHelpForeground()
        // With room for one line only, the mark is beside its number, where the end of a long line does not hide it.
        val more = if (rows.size == 1 && shown.marked.end > shown.marked.start) " $LEFT_OUT" else ""
        numbers.text = rows.joinToString("\n") { (number, _) -> (number?.toString() ?: "").padStart(width) } + more
        lines.text = rows.joinToString("\n") { it.second }
        revalidate()
        repaint()
    }

    /** Lines of text with those [marked] tinted across the whole width, and a bar of [barWidth] at their start. */
    private class Lines(private val barWidth: Int) : JBTextArea() {
        var marked: List<Boolean> = emptyList()

        /** The height of one line. */
        val tall: Int get() = rowHeight

        init {
            withHtmlDisabled()
            isEditable = false
            // The ground is painted here, under the text.
            isOpaque = false
            border = JBUI.Borders.empty(PADDING, PADDING * 2)
            staysPutOnNewText()
        }

        override fun paintComponent(g: Graphics) {
            g.color = background
            g.fillRect(0, 0, width, height)
            val accent = JBUI.CurrentTheme.Link.Foreground.ENABLED
            marked.forEachIndexed { row, isMarked ->
                if (!isMarked) return@forEachIndexed
                val y = insets.top + row * tall
                g.color = ColorUtil.mix(background, accent, TINT)
                g.fillRect(0, y, width, tall)
                g.color = accent
                g.fillRect(0, y, JBUI.scale(barWidth), tall)
            }
            super.paintComponent(g)
        }
    }

    companion object {
        /** The most rows shown of a long range of lines, and how many of them are its first. */
        const val MOST_ROWS: Int = 15
        private const val FIRST_ROWS = 9
        private const val LEFT_OUT = "\u22EF"
        private const val PADDING = 4
        private const val TINT = 0.1
    }
}

/**
 * A row of the list of drafts: the box that selects it, the start of its text, and under it in grey its mark, who wrote
 * it when that was an agent, where it goes and what is wrong with it.
 */
internal class TriageRow(private val selected: () -> Set<DraftId>) : ListCellRenderer<TriageItem> {
    private val box = JBCheckBox().apply { isOpaque = false }
    private val title = line()
    private val under = line()
    private val texts = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.emptyLeft(TriageLook.GAP / 2)
        add(title, BorderLayout.NORTH)
        add(under, BorderLayout.SOUTH)
    }
    private val panel = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(ROW_PADDING, LEFT, ROW_PADDING, TriageLook.GAP)
        add(box, BorderLayout.WEST)
        add(texts, BorderLayout.CENTER)
    }

    private fun line() = SimpleColoredComponent().apply {
        isOpaque = false
        ipad = JBUI.emptyInsets()
        setMyBorder(null)
    }

    override fun getListCellRendererComponent(list: JList<out TriageItem>, value: TriageItem, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
        val hasFocus = list.hasFocus()
        val foreground = UIUtil.getListForeground(isSelected, hasFocus)
        // The greys and colours of the other rows are too weak on the ground of a selected one, also of one without the focus.
        val faint = if (isSelected) foreground else UIUtil.getContextHelpForeground()
        val isRejected = value.triage == TriageState.REJECTED
        title.clear()
        title.append(TriageTexts.title(value), SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, if (isRejected) faint else foreground))
        under.clear()
        TriageTexts.mark(value.triage)?.let {
            under.append(it, SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, if (isRejected || isSelected) faint else TriageLook.ACCEPTED))
            under.append(TriageTexts.SEPARATOR, SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, faint))
        }
        TriageTexts.problem(value)?.let {
            under.append(it, if (isSelected) SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, foreground) else SimpleTextAttributes.ERROR_ATTRIBUTES)
            under.append(TriageTexts.SEPARATOR, SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, faint))
        }
        under.append(TriageTexts.shortPlace(value), SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, faint))
        box.isSelected = value.id in selected()
        box.isEnabled = value.isSelectable
        panel.background = if (isSelected) UIUtil.getListSelectionBackground(hasFocus) else list.background
        panel.getAccessibleContext().accessibleName = TriageTexts.rowTooltip(value).joinToString(". ")
        return panel
    }

    companion object {
        private const val ROW_PADDING = 6

        /** Between a row's left edge and its box, unscaled. */
        const val LEFT: Int = 8

        /** How far from a row's left edge a click toggles its box. */
        fun boxWidth(): Int = JBUI.scale(LEFT) + JBCheckBox().preferredSize.width
    }
}
