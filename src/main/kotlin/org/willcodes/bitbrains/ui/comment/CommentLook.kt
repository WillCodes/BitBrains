package org.willcodes.bitbrains.ui.comment

import com.intellij.collaboration.ui.CollaborationToolsUIUtil
import com.intellij.collaboration.ui.util.CodeReviewColorUtil
import com.intellij.ide.ui.laf.darcula.DarculaUIUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.diff.DiffColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FocusChangeListener
import com.intellij.openapi.editor.ex.util.EditorUIUtil
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBTextField
import com.intellij.ui.hover.HoverStateListener
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.border.Border
import javax.swing.text.AttributeSet
import javax.swing.text.PlainDocument

/** The colours and small parts comment and task views share. Every colour follows theme changes. */
internal object CommentLook {
    /** The background of every field comments and tasks are written in, open or not: the editor's own, as a thread below a line has. */
    val FIELD_BACKGROUND: Color = JBColor.lazy { EditorColorsManager.getInstance().globalScheme.defaultBackground }

    /** The background of a thread whose code has changed since: greyer than the views it shows in. */
    val OUTDATED_BACKGROUND: Color = JBColor.namedColor("BitBrains.Comment.outdatedBackground", JBColor(0xE6E8EC, 0x3A3C40))

    /** The background of lines a suggestion adds: the one the diff viewer gives added lines. */
    val ADDED_BACKGROUND: Color = JBColor.lazy {
        EditorColorsManager.getInstance().globalScheme.getAttributes(DiffColors.DIFF_INSERTED)?.backgroundColor ?: JBColor(0xBEE6BE, 0x294436)
    }

    /** The background of lines a suggestion replaces: red, where the diff viewer's own for deleted lines is grey. */
    val REPLACED_BACKGROUND: Color = JBColor.namedColor("BitBrains.Comment.replacedBackground", JBColor(0xFFD6D6, 0x4B2F32))

    private val OUTDATED_TEXT: JBColor = JBColor.namedColor("BitBrains.Comment.outdatedForeground", JBColor(0x6B4300, 0xF2C55C))

    /** What the mark of a changed thread is on: a yellow of its own, as the text's colour made faint is no yellow on a light background. */
    val OUTDATED_TAG_BACKGROUND: JBColor = JBColor.namedColor("BitBrains.Comment.outdatedTagBackground", JBColor(0xFFDF70, 0x5E4D22))

    /** The mark of a thread or task whose code has changed: yellow. */
    fun outdatedTag(text: String, tooltip: String?): JComponent =
        CollaborationToolsUIUtil.createTagLabel(text, OUTDATED_TEXT, OUTDATED_TAG_BACKGROUND).apply {
            toolTipText = tooltip
        }

    /** The colour of a field's hint: the one an editor paints its own in. */
    val HINT: Color = JBColor.lazy { JBColor.namedColor("Component.infoForeground", EditorColorsManager.getInstance().globalScheme.defaultForeground) }

    /** What a field or button leaves free around its frame for the focus, unscaled: less space beside it lines the frame up. */
    const val FIELD_FRAME: Int = 3
}

/**
 * What a whole thread is on: while the pointer is anywhere over it, all of it is lighter, with one even background. Only
 * the outermost of nested ones changes, as the lighter colour lets what is behind it through.
 */
internal open class ThreadSurface(content: JComponent) : JPanel(BorderLayout()) {
    /** Whether the pointer is over it. */
    var isHovered: Boolean = false
        private set

    /** The colour over its background now, or null. */
    val highlight: Color? get() = CodeReviewColorUtil.Review.Chat.hover.takeIf { isHovered && SwingUtilities.getAncestorOfClass(ThreadSurface::class.java, this) == null }

    init {
        isOpaque = false
        add(content, BorderLayout.CENTER)
        object : HoverStateListener() {
            override fun hoverChanged(component: Component, hovered: Boolean) {
                isHovered = hovered
                repaint()
            }
        }.addTo(this)
    }

    /** Fills what it covers with [color]. */
    protected open fun fill(g: Graphics2D, color: Color) {
        g.color = color
        g.fillRect(0, 0, width, height)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            highlight?.let { fill(g2, it) }
        } finally {
            g2.dispose()
        }
    }
}

/**
 * [content] set apart in a rounded frame with space inside, on [CommentLook.OUTDATED_BACKGROUND] when the code it is
 * about has changed since.
 */
internal class ThreadFrame(content: JComponent, val outdated: Boolean) : ThreadSurface(content) {
    init {
        if (outdated) background = CommentLook.OUTDATED_BACKGROUND
        border = JBUI.Borders.compound(RoundedLineBorder(JBColor.border(), JBUI.scale(ARC), 1), JBUI.Borders.empty(PADDING))
    }

    override fun fill(g: Graphics2D, color: Color) {
        GraphicsUtil.setupAAPainting(g)
        g.color = color
        val arc = JBUI.scale(ARC)
        g.fillRoundRect(0, 0, width, height, arc, arc)
    }

    override fun paintComponent(g: Graphics) {
        if (outdated) {
            val g2 = g.create() as Graphics2D
            try {
                fill(g2, background)
            } finally {
                g2.dispose()
            }
        }
        super.paintComponent(g)
    }

    private companion object {
        const val ARC = 10
        const val PADDING = 6
    }
}

/**
 * The frame every field comments and tasks are written in has, open or not, with the space inside it, so a field looks
 * the same before and after its editor opens: a rounded line, or the ring of the focus around it while the component or
 * something in it has it. Inside the frame it fills in the component's background; what is around the frame stays as it is.
 */
internal object FieldFrame : Border {
    private const val VERTICAL = 8
    private const val HORIZONTAL = 11

    override fun getBorderInsets(c: Component): Insets = JBUI.insets(VERTICAL, HORIZONTAL)

    override fun isBorderOpaque(): Boolean = false

    override fun paintBorder(c: Component, g: Graphics, x: Int, y: Int, width: Int, height: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val ring = DarculaUIUtil.BW.float
            val line = DarculaUIUtil.LW.float
            val arc = DarculaUIUtil.COMPONENT_ARC.float
            // The ring is outside the line, which is as far from the edge as a button's.
            val outer = (JBUI.scale(CommentLook.FIELD_FRAME) - ring).toInt().coerceAtLeast(0)
            val inWidth = width - 2 * outer
            val inHeight = height - 2 * outer
            g2.translate(x + outer, y + outer)
            fun rounded(inset: Float, arc: Float) = RoundRectangle2D.Float(inset, inset, inWidth - 2 * inset, inHeight - 2 * inset, arc, arc)
            g2.color = c.background
            g2.fill(rounded(ring, arc))
            if (UIUtil.isFocusAncestor(c)) {
                DarculaUIUtil.paintFocusBorder(g2, inWidth, inHeight, arc, true)
            } else {
                g2.color = DarculaUIUtil.getOutlineColor(c.isEnabled, false)
                g2.fill(
                    Path2D.Float(Path2D.WIND_EVEN_ODD).apply {
                        append(rounded(ring, arc), false)
                        append(rounded(ring + line, arc - 2 * line), false)
                    },
                )
            }
        } finally {
            g2.dispose()
        }
    }

    /** Gives [editor], the text of a field, this frame, painted again when the focus comes or goes, and its font. */
    fun put(editor: EditorEx) {
        val component = editor.component
        component.border = null
        editor.setBorder(this)
        val font = JBUI.Fonts.label()
        editor.colorsScheme.editorFontName = font.name
        editor.colorsScheme.setEditorFontSize(font.size2D)
        // Not opaque: what is around the frame would be painted in a panel's colour, whatever is behind the field.
        component.isOpaque = false
        editor.scrollPane.isOpaque = false
        for (part in listOf(component, editor.scrollPane)) part.background = CommentLook.FIELD_BACKGROUND
        editor.backgroundColor = CommentLook.FIELD_BACKGROUND
        editor.addFocusListener(object : FocusChangeListener {
            override fun focusGained(editor: Editor) = component.repaint()

            override fun focusLost(editor: Editor) = component.repaint()
        })
    }
}

/**
 * A field showing [prompt] that runs [open] when pressed with the mouse, or on Enter or Space once it has the
 * keyboard focus; focus alone (moving through the view with Tab) opens nothing. It holds no text itself. It
 * looks as the editor it opens does before anything is typed: the same frame, height, and prompt at the same place. A
 * click does not give it the focus: the editor it opens takes it, so the focus never passes through other parts of the
 * view in between.
 */
internal class PromptField(prompt: String, private val open: () -> Unit) : JBTextField() {
    init {
        isOpaque = false
        background = CommentLook.FIELD_BACKGROUND
        isRequestFocusEnabled = false
        document = object : PlainDocument() {
            override fun insertString(offs: Int, str: String?, a: AttributeSet?) = Unit
        }
        emptyText.text = prompt
        getAccessibleContext().accessibleName = prompt
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = open()
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_SPACE) {
                    e.consume()
                    open()
                }
            }
        })
    }

    override fun updateUI() {
        super.updateUI()
        border = FieldFrame
        font = JBUI.Fonts.label()
    }

    override fun getPreferredSize(): Dimension =
        Dimension(super.getPreferredSize().width, insets.run { top + bottom } + getFontMetrics(font).height)

    override fun getMinimumSize(): Dimension = Dimension(super.getMinimumSize().width, preferredSize.height)

    /** How much of the hint there is room for. */
    private val room: Int get() = width - insets.left - insets.right

    // The hint can be read whole where it is cut off.
    override fun getToolTipText(event: MouseEvent?): String? =
        emptyText.text.takeIf { getFontMetrics(font).stringWidth(it) > room } ?: super.getToolTipText(event)

    // Painted as an editor paints itself and its hint, not as the look and feel paints a text field.
    override fun paint(g: Graphics) {
        FieldFrame.paintBorder(this, g, 0, 0, width, height)
        val g2 = g.create() as Graphics2D
        try {
            EditorUIUtil.setupAntialiasing(g2)
            g2.font = font
            g2.color = CommentLook.HINT
            val metrics = g2.fontMetrics
            val shown = SwingUtilities.layoutCompoundLabel(
                metrics, emptyText.text, null, 0, 0, 0, 0, Rectangle(0, 0, room, metrics.height), Rectangle(), Rectangle(), 0,
            )
            g2.drawString(shown, insets.left, insets.top + metrics.height - metrics.descent)
        } finally {
            g2.dispose()
        }
    }
}

/** A link that stays in its place, greyed, while it is off: left to itself it would hide and move what is beside it. */
internal fun steadyLink(text: String, action: () -> Unit): ActionLink = ActionLink(text) { action() }.apply { autoHideOnDisable = false }

/**
 * The row under a field: [leading], links, at its left end from where the field's frame starts; and at its right end what
 * is done with the text, [cancel], the link that gives it up, before the [buttons], of which the usual one is last. The
 * leading ones stay where they are whatever shows at the right: the row is as tall without buttons as with them, and
 * buttons that find no room go on lines below the links.
 */
internal class FieldRow(leading: List<JComponent> = emptyList(), cancel: JComponent? = null, buttons: List<JComponent> = emptyList(), gap: Int = JBUI.scale(GAP)) : JPanel() {
    private val aButton = JButton("A")

    init {
        isOpaque = false
        layout = TrailingRowLayout(gap, leading, JBUI.scale(LINK_GAP)) { aButton.preferredSize.height }
        border = JBUI.Borders.emptyLeft(CommentLook.FIELD_FRAME)
        leading.forEach(::add)
        cancel?.let(::add)
        buttons.forEach(::add)
    }

    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        val changed = width != this.width
        super.setBounds(x, y, width, height)
        if (changed && preferredSize.height != height) revalidate()
    }

    override fun updateUI() {
        super.updateUI()
        // Not in the row itself, so it hears of a new look and feel from here only.
        @Suppress("UNNECESSARY_SAFE_CALL")
        aButton?.updateUI()
    }

    private companion object {
        const val GAP = 8
        const val LINK_GAP = 12
    }
}

/** [icon] centred in [height] pixels, so it lines up with a line of that height beside it. */
internal class CentredIcon(private val icon: Icon, private val height: Int) : Icon {
    override fun getIconWidth(): Int = icon.iconWidth

    override fun getIconHeight(): Int = maxOf(height, icon.iconHeight)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) = icon.paintIcon(c, g, x, y + (iconHeight - icon.iconHeight) / 2)
}

/**
 * Lays its components out in one line [gap] pixels apart, vertically centred, each at its own width; when there is not
 * room for all, [shrinking] (or the first) gives way. The line is at least [height] pixels tall.
 */
internal class LineLayout(private val gap: Int, private val shrinking: Component? = null, private val height: () -> Int = { 0 }) : LayoutManager {
    override fun addLayoutComponent(name: String?, comp: Component?) = Unit

    override fun removeLayoutComponent(comp: Component?) = Unit

    private fun shown(parent: Container) = parent.components.filter { it.isVisible }

    override fun preferredLayoutSize(parent: Container): Dimension {
        val all = shown(parent)
        val width = all.sumOf { it.preferredSize.width } + gap * (all.size - 1).coerceAtLeast(0)
        return withInsets(parent, width, all.maxOfOrNull { it.preferredSize.height } ?: 0)
    }

    override fun minimumLayoutSize(parent: Container): Dimension = Dimension(0, preferredLayoutSize(parent).height)

    private fun withInsets(parent: Container, width: Int, tallest: Int): Dimension {
        val insets = parent.insets
        return Dimension(width + insets.left + insets.right, maxOf(height(), tallest) + insets.top + insets.bottom)
    }

    override fun layoutContainer(parent: Container) {
        val all = shown(parent)
        val giving = shrinking?.takeIf { it in all } ?: all.firstOrNull() ?: return
        val insets = parent.insets
        val room = parent.width - insets.left - insets.right
        val line = parent.height - insets.top - insets.bottom
        val missing = (all.sumOf { it.preferredSize.width } + gap * (all.size - 1) - room).coerceAtLeast(0)
        var x = insets.left
        for (component in all) {
            val wanted = component.preferredSize
            val width = if (component === giving) (wanted.width - missing).coerceAtLeast(0) else wanted.width
            val height = wanted.height.coerceAtMost(line)
            component.setBounds(x, insets.top + (line - height) / 2, width, height)
            x += width + gap
        }
    }
}

/**
 * Lays its components out in one line at the right end, [gap] pixels apart, each at its own size; those that do not fit
 * go on lines above, so the last ones, the most used, stay at the bottom right. Those among them that are [leading] are
 * at the left end of the top line instead, [leadingGap] pixels apart, and no wider than that line. Each line is at least [lineHeight] pixels tall.
 */
internal class TrailingRowLayout(
    private val gap: Int,
    private val leading: List<Component> = emptyList(),
    private val leadingGap: Int = gap,
    private val lineHeight: () -> Int = { 0 },
) : LayoutManager {
    override fun addLayoutComponent(name: String?, comp: Component?) = Unit

    override fun removeLayoutComponent(comp: Component?) = Unit

    private fun shownLeading(): List<Component> = leading.filter { it.isVisible }

    private fun width(line: List<Component>, gap: Int): Int = line.sumOf { it.preferredSize.width } + gap * (line.size - 1).coerceAtLeast(0)

    /** The lines, from the top, of the components at the right shown in [width] pixels; the top one leaves room for the leading ones. */
    private fun lines(parent: Container, width: Int): List<List<Component>> {
        val lines = ArrayDeque<ArrayDeque<Component>>()
        var used = 0
        for (component in parent.components.filter { it.isVisible && it !in leading }.asReversed()) {
            val wanted = component.preferredSize.width
            if (lines.isEmpty() || used + gap + wanted > width) {
                lines.addFirst(ArrayDeque(listOf(component)))
                used = wanted
            } else {
                lines.first().addFirst(component)
                used += gap + wanted
            }
        }
        val atLeft = width(shownLeading(), leadingGap)
        if (lines.isEmpty() || atLeft > 0 && atLeft + gap + used > width) lines.addFirst(ArrayDeque())
        return lines
    }

    private fun roomIn(parent: Container): Int = parent.width - parent.insets.left - parent.insets.right

    private fun height(line: List<Component>): Int = maxOf(lineHeight(), line.maxOfOrNull { it.preferredSize.height } ?: 0)

    private fun heights(lines: List<List<Component>>): List<Int> =
        lines.mapIndexed { index, line -> height(if (index == 0) shownLeading() + line else line) }

    override fun preferredLayoutSize(parent: Container): Dimension {
        val lines = lines(parent, if (parent.width > 0) roomIn(parent) else Int.MAX_VALUE / 2)
        val insets = parent.insets
        val atLeft = width(shownLeading(), leadingGap)
        val width = lines.withIndex().maxOfOrNull { (index, line) ->
            width(line, gap) + if (index == 0 && atLeft > 0) atLeft + (if (line.isEmpty()) 0 else gap) else 0
        } ?: 0
        val height = heights(lines).sum() + gap / 2 * (lines.size - 1).coerceAtLeast(0)
        return Dimension(width + insets.left + insets.right, height + insets.top + insets.bottom)
    }

    override fun minimumLayoutSize(parent: Container): Dimension = Dimension(0, preferredLayoutSize(parent).height)

    override fun layoutContainer(parent: Container) {
        val insets = parent.insets
        val lines = lines(parent, roomIn(parent))
        val heights = heights(lines)
        var y = insets.top
        lines.forEachIndexed { index, line ->
            val height = heights[index]
            fun put(component: Component, x: Int, room: Int = Int.MAX_VALUE) {
                val size = component.preferredSize
                component.setBounds(x, y + (height - size.height) / 2, size.width.coerceAtMost(room), size.height)
            }
            if (index == 0) {
                var x = insets.left
                for (component in shownLeading()) {
                    put(component, x, (parent.width - insets.right - x).coerceAtLeast(0))
                    x += component.width + leadingGap
                }
            }
            var x = parent.width - insets.right
            for (component in line.asReversed()) {
                x -= component.preferredSize.width
                put(component, x)
                x -= gap
            }
            y += height + gap / 2
        }
    }
}

/**
 * A row laid out by [TrailingRowLayout], [leading] at its left end and [trailing] at its right, that asks for its height
 * again when its width, and with it the number of its lines, changes.
 */
internal class TrailingRow(gap: Int, leading: List<Component>, trailing: List<Component>) : JPanel(TrailingRowLayout(gap, leading)) {
    init {
        isOpaque = false
        (leading + trailing).forEach(::add)
    }

    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        val changed = width != this.width
        super.setBounds(x, y, width, height)
        if (changed && preferredSize.height != height) revalidate()
    }
}

/**
 * Shows [now], what [flow] holds at the moment, at once, and each later value of [flow] on the UI thread, whatever
 * dialogs are open, while this scope runs. So a view built again for a change shows whole from its first painting.
 */
internal fun <T> CoroutineScope.showing(now: T, flow: Flow<T>, show: (T) -> Unit) {
    show(now)
    launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        var first = true
        flow.collect { value ->
            val known = first && value == now
            first = false
            if (!known) show(value)
        }
    }
}
