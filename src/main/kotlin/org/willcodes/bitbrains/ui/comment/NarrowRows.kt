package org.willcodes.bitbrains.ui.comment

import com.intellij.util.ui.JBUI
import org.willcodes.bitbrains.ui.text.OutsideText
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.LayoutManager
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * [parts] in one line, [gap] pixels apart and vertically centred, for a view that may be too narrow for them: those that
 * are [shrinking], texts that end in an ellipsis when cut, give way in the order given, each down to a few letters
 * before the next one does; every other part, such as a link or a button, keeps its width and so stays in sight. What
 * may be cut needs its full text as its tooltip ([fullTextTooltip]).
 */
internal class ShrinkingRow(gap: Int, parts: List<JComponent>, shrinking: List<JComponent>) : JPanel(ShrinkingRowLayout(gap, shrinking)) {
    init {
        isOpaque = false
        parts.forEach(::add)
    }
}

private class ShrinkingRowLayout(private val gap: Int, private val shrinking: List<Component>) : RowLayout() {
    override fun preferredLayoutSize(parent: Container): Dimension {
        val all = shown(parent)
        return withInsets(parent, all.sumOf { it.preferredSize.width } + gap * (all.size - 1).coerceAtLeast(0), all.maxOfOrNull { it.preferredSize.height } ?: 0)
    }

    override fun layoutContainer(parent: Container) {
        val all = shown(parent)
        val widths = all.associateWithTo(LinkedHashMap()) { it.preferredSize.width }
        var missing = widths.values.sum() + gap * (all.size - 1) - roomIn(parent)
        // First each down to a few letters, then, where even that is too much, to nothing.
        for (least in listOf(JBUI.scale(FEW_LETTERS), 0)) {
            for (text in shrinking.filter { it in widths }) {
                if (missing <= 0) break
                val given = missing.coerceAtMost((widths.getValue(text) - least).coerceAtLeast(0))
                widths[text] = widths.getValue(text) - given
                missing -= given
            }
        }
        val line = parent.height - parent.insets.top - parent.insets.bottom
        var x = parent.insets.left
        for ((part, width) in widths) {
            val height = part.preferredSize.height.coerceAtMost(line)
            part.setBounds(x, parent.insets.top + (line - height) / 2, width, height)
            x += width + gap
        }
    }

    private companion object {
        /** The width, unscaled, that a text keeps while another one can still give way. */
        const val FEW_LETTERS = 48
    }
}

/**
 * Its components from the left, [gap] pixels apart, those that find no room on further lines, so all of them stay in
 * sight; one that is wider than a whole line gets the line. With a [label], its first component, further lines start
 * where the first one does after it. Each line is at least [lineHeight] pixels tall.
 */
internal class WrappingRow(gap: Int, label: JComponent? = null, lineHeight: Int = 0) : JPanel(WrappingRowLayout(gap, label, lineHeight)) {
    init {
        isOpaque = false
        label?.let(::add)
        // The height follows the width, which is known only once it was laid out.
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                if (preferredSize.height != height) revalidate()
            }
        })
    }
}

private class WrappingRowLayout(private val gap: Int, private val label: Component?, private val lineHeight: Int) : RowLayout() {
    private fun indent(): Int = label?.takeIf { it.isVisible }?.let { it.preferredSize.width + gap } ?: 0

    private fun width(line: List<Component>): Int = line.sumOf { it.preferredSize.width } + gap * (line.size - 1).coerceAtLeast(0)

    /** The lines of what follows the label, in [room] pixels beside it. */
    private fun lines(parent: Container, room: Int): List<List<Component>> {
        val lines = mutableListOf(mutableListOf<Component>())
        for (part in shown(parent).filter { it !== label }) {
            if (lines.last().isNotEmpty() && width(lines.last() + part) > room) lines.add(mutableListOf())
            lines.last().add(part)
        }
        return lines
    }

    private fun height(line: List<Component>): Int = maxOf(lineHeight, line.maxOfOrNull { it.preferredSize.height } ?: 0)

    private fun heights(lines: List<List<Component>>): List<Int> =
        lines.mapIndexed { index, line -> height(if (index == 0) listOfNotNull(label?.takeIf { it.isVisible }) + line else line) }

    override fun preferredLayoutSize(parent: Container): Dimension {
        // As one line until its width is known.
        val lines = lines(parent, if (parent.width > 0) roomIn(parent) - indent() else Int.MAX_VALUE)
        return withInsets(parent, indent() + lines.maxOf(::width), heights(lines).sum() + lineGap() * (lines.size - 1))
    }

    override fun layoutContainer(parent: Container) {
        val insets = parent.insets
        val lines = lines(parent, roomIn(parent) - indent())
        val heights = heights(lines)
        var y = insets.top
        lines.forEachIndexed { index, line ->
            var x = insets.left
            fun put(part: Component) {
                val size = part.preferredSize
                part.setBounds(x, y + (heights[index] - size.height) / 2, size.width.coerceIn(0, (parent.width - insets.right - x).coerceAtLeast(0)), size.height)
                x += size.width + gap
            }
            if (index == 0) label?.takeIf { it.isVisible }?.let(::put)
            x = insets.left + indent()
            line.forEach(::put)
            y += heights[index] + lineGap()
        }
    }

    private fun lineGap(): Int = gap / 2
}

private abstract class RowLayout : LayoutManager {
    override fun addLayoutComponent(name: String?, comp: Component?) = Unit

    override fun removeLayoutComponent(comp: Component?) = Unit

    override fun minimumLayoutSize(parent: Container): Dimension = Dimension(0, preferredLayoutSize(parent).height)

    protected fun shown(parent: Container): List<Component> = parent.components.filter { it.isVisible }

    protected fun roomIn(parent: Container): Int = parent.width - parent.insets.left - parent.insets.right

    protected fun withInsets(parent: Container, width: Int, height: Int): Dimension =
        Dimension(width + parent.insets.left + parent.insets.right, height + parent.insets.top + parent.insets.bottom)
}

/**
 * The tooltip of a text that may be cut: all of [text], then [details] where there are any; null without a text. Both may
 * come from outside: they are shown literally, without control characters or any that change the direction of the text.
 */
internal fun fullTextTooltip(text: String, details: String? = null): String? {
    val shown = OutsideText.block(text)
    if (shown.isBlank()) return null
    return OutsideText.html(listOfNotNull(shown, details?.let(OutsideText::block)?.takeIf { it.isNotBlank() }).joinToString(" "))
}
