package org.willcodes.bitbrains.ui.details.impl

import com.intellij.ide.util.PropertiesComponent
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.willcodes.bitbrains.ui.details.DisplayState
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LayoutManager
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

/**
 * The colours of a pull request's state badge: a named colour per state, with light and dark defaults for themes
 * that do not name it. The text is the colour itself; the badge behind it is the same colour, faint.
 */
internal data class StateColor(val key: String, val light: Int, val dark: Int) {
    /** The colour in the current theme, opaque. */
    val color: Color get() = JBColor.namedColor(key, JBColor(light, dark)).let { ColorUtil.withAlpha(it, 1.0) }

    /** The badge's text colour; follows theme changes. */
    val foreground: Color get() = JBColor.lazy { color }

    /** The badge's background: the state's colour, faint; follows theme changes. */
    val background: Color get() = JBColor.lazy { ColorUtil.withAlpha(color, BACKGROUND_ALPHA) }

    companion object {
        const val BACKGROUND_ALPHA = 0.16

        val OPEN = StateColor("Label.successForeground", 0x208A3C, 0x5FAD65)
        val MERGED = StateColor("BitBrains.PullRequest.State.Merged", 0x3574F0, 0x548AF7)
        val DECLINED = StateColor("Label.errorForeground", 0xDB3B4B, 0xDB5C5C)
        val INACTIVE = StateColor("BitBrains.PullRequest.State.Inactive", 0x6C707E, 0x868A91)

        /** The colour of [state]'s badge: green while open, blue once merged, red when declined, grey as a draft or superseded. */
        fun of(state: DisplayState): StateColor = when (state) {
            DisplayState.OPEN -> OPEN
            DisplayState.MERGED -> MERGED
            DisplayState.DECLINED -> DECLINED
            DisplayState.DRAFT, DisplayState.SUPERSEDED -> INACTIVE
        }
    }
}

/**
 * The split between the details and the changed files: side by side (details on the left) while the view is wide,
 * one above the other while it is narrow. It follows the view's size as it changes, and remembers the divider's
 * position for each arrangement separately, each against its own default.
 */
internal class DetailsSplitter(private val keyPrefix: String) : OnePixelSplitter(true, STACKED_DEFAULT) {
    /** Whether the parts are side by side now; null until first arranged. */
    var sideBySide: Boolean? = null
        private set

    init {
        follow(width = 0, height = 1)
    }

    override fun doLayout() {
        follow(width, height)
        super.doLayout()
    }

    /** Arranges the parts for a view of [width] by [height] pixels. */
    fun follow(width: Int, height: Int) {
        val wanted = isSideBySide(width, height)
        if (wanted == sideBySide) return
        sideBySide = wanted
        orientation = !wanted
        splitterProportionKey = proportionKey(wanted)
        loadProportion()
    }

    override fun loadProportion() {
        val key = splitterProportionKey ?: return
        proportion = PropertiesComponent.getInstance().getFloat(key, currentDefault())
    }

    override fun saveProportion() {
        val key = splitterProportionKey ?: return
        PropertiesComponent.getInstance().setValue(key, proportion, currentDefault())
    }

    private fun currentDefault(): Float = if (sideBySide == true) SIDE_BY_SIDE_DEFAULT else STACKED_DEFAULT

    /** The key under which the divider's position is kept for one arrangement. */
    fun proportionKey(sideBySide: Boolean): String = keyPrefix + if (sideBySide) ".SideBySide" else ".Stacked"

    companion object {
        const val STACKED_DEFAULT = 0.55f
        const val SIDE_BY_SIDE_DEFAULT = 0.5f
        private const val SIDE_BY_SIDE_MIN_WIDTH = 640

        /** Side by side once the view is at least [SIDE_BY_SIDE_MIN_WIDTH] wide (scaled) and wider than tall. */
        fun isSideBySide(width: Int, height: Int): Boolean = width >= JBUI.scale(SIDE_BY_SIDE_MIN_WIDTH) && width > height
    }
}

/**
 * Holds the pull request's description on a background of its own, so it stands out from the parts around it: the
 * theme's border colour, which in most themes is a faint shade a little off the view's background. Where a theme's
 * borders are too strong to read text on (as in high contrast) the description keeps the view's background inside a line
 * of that colour.
 */
internal class DescriptionPanel : Wrapper() {
    init {
        isOpaque = false
        border = JBUI.Borders.empty(8, 10)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            val arc = JBUI.scale(ARC)
            g2.color = fill()
            g2.fillRoundRect(0, 0, width, height, arc, arc)
            g2.color = JBColor.border()
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }

    companion object {
        private const val ARC = 8

        /** The most contrast to the view's background that still is a faint shade of it. */
        private const val MAX_CONTRAST = 1.6

        /** The background in the current theme, or with [shade] as the colour of borders on a view of the colour [around]. */
        fun fill(shade: Color = JBColor.border(), around: Color = UIUtil.getPanelBackground()): Color =
            if (ColorUtil.getContrast(shade, around) <= MAX_CONTRAST) shade else around
    }
}

/**
 * The details' scrolling content: always as wide as the view, so long titles and texts wrap instead of pushing the
 * header's controls out of sight; it scrolls only vertically.
 */
internal class DetailsContentPanel(layout: LayoutManager) : JPanel(layout), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)

    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = false
}

/**
 * The title row: the title on the left, the state badge right after the title's text, and the actions at the far
 * right. A long title wraps in the room left between them, and the badge then follows the title's box. The badge and
 * the actions are centred on the title's first line. When the row is too narrow to leave the title [MIN_TITLE_WIDTH]
 * beside them, the title gets the whole width and the badge and the actions take a line of their own below it, the
 * badge aligned left like the branch and author lines under them and the actions at the right. The components are,
 * in order, the title, the badge and the actions.
 */
internal class TitleRowLayout(private val gap: Int = 8) : LayoutManager {
    override fun addLayoutComponent(name: String?, comp: Component) = Unit

    override fun removeLayoutComponent(comp: Component) = Unit

    private class Parts(val title: Component, val badge: Component, val actions: Component)

    private fun parts(parent: Container): Parts? =
        if (parent.componentCount >= 3) Parts(parent.getComponent(0), parent.getComponent(1), parent.getComponent(2)) else null

    /** Whether [badge] and [actions] fit beside a title of at least [MIN_TITLE_WIDTH] in [width]. */
    fun fitsBeside(badge: Component, actions: Component, width: Int): Boolean =
        width - badge.preferredSize.width - actions.preferredSize.width - 2 * JBUI.scale(gap) >= JBUI.scale(MIN_TITLE_WIDTH)

    private fun innerWidth(parent: Container): Int = parent.width - parent.insets.left - parent.insets.right

    /** Where each part goes, relative to the parent's inner top left corner, for an inner [width]. */
    private fun place(p: Parts, width: Int): Triple<Rectangle, Rectangle, Rectangle> {
        val gap = JBUI.scale(gap)
        val badge = p.badge.preferredSize
        val actions = p.actions.preferredSize
        val controlsHeight = maxOf(badge.height, actions.height)
        return if (width <= 0 || fitsBeside(p.badge, p.actions, width)) {
            val room = if (width <= 0) Int.MAX_VALUE else width - badge.width - actions.width - 2 * gap
            val titleWidth = minOf(p.title.preferredSize.width, room)
            val titleHeight = heightAt(p.title, titleWidth)
            val lineCentre = firstLineCentre(p.title, titleWidth, titleHeight)
            val centre = maxOf(lineCentre, (controlsHeight + 1) / 2)
            val titleY = centre - lineCentre
            val actionsX = if (width <= 0) titleWidth + gap + badge.width + gap else width - actions.width
            Triple(
                Rectangle(0, titleY, titleWidth, titleHeight),
                Rectangle(titleWidth + gap, centre - badge.height / 2, badge.width, badge.height),
                Rectangle(actionsX, centre - actions.height / 2, actions.width, actions.height),
            )
        } else {
            val titleHeight = heightAt(p.title, width)
            val y = titleHeight + gap / 2
            val centre = y + controlsHeight / 2
            val badgeWidth = minOf(badge.width, width)
            val actionsX = maxOf(badgeWidth + gap, width - actions.width)
            Triple(
                Rectangle(0, 0, width, titleHeight),
                Rectangle(0, centre - badge.height / 2, badgeWidth, badge.height),
                Rectangle(actionsX, centre - actions.height / 2, maxOf(0, minOf(actions.width, width - actionsX)), actions.height),
            )
        }
    }

    /** The height [title] needs at [width]: wrapped text knows its height only once it has its width. */
    private fun heightAt(title: Component, width: Int): Int {
        if (width > 0 && title.width != width) title.setSize(width, maxOf(title.height, 1))
        return title.preferredSize.height
    }

    /**
     * The middle of the title's first line of text, from the title's top, at [width] and [height]: measured on the
     * text pane inside the title (its own font and insets), where the title has one; else on the title itself.
     */
    private fun firstLineCentre(title: Component, width: Int, height: Int): Int {
        val pane = (title as? JComponent)?.let { UIUtil.findComponentOfType(it, JEditorPane::class.java) }
        val text: JComponent = pane ?: (title as? JComponent) ?: return height / 2
        var top = 0
        if (pane != null && width > 0) {
            title.setSize(width, height)
            layOutDown(title, pane)
            top = SwingUtilities.convertPoint(pane, 0, 0, title).y
        }
        val line = text.getFontMetrics(text.font)?.height ?: return height / 2
        return minOf(height, top + text.insets.top + line / 2)
    }

    /** Lays out the containers from [root] down to [target], so the target's place within the root is known. */
    private fun layOutDown(root: Component, target: Component) {
        val chain = generateSequence(target.parent) { it.parent }.takeWhile { it !== root.parent }.toList().asReversed()
        chain.forEach { it.doLayout() }
    }

    override fun preferredLayoutSize(parent: Container): Dimension = size(parent)

    override fun minimumLayoutSize(parent: Container): Dimension = size(parent)

    private fun size(parent: Container): Dimension {
        val insets = parent.insets
        val p = parts(parent) ?: return Dimension(insets.left + insets.right, insets.top + insets.bottom)
        val (title, badge, actions) = place(p, innerWidth(parent))
        val union = title.union(badge).union(actions)
        return Dimension(union.width + insets.left + insets.right, union.maxY.toInt() + insets.top + insets.bottom)
    }

    override fun layoutContainer(parent: Container) {
        val p = parts(parent) ?: return
        val insets = parent.insets
        val (title, badge, actions) = place(p, innerWidth(parent))
        for ((component, bounds) in listOf(p.title to title, p.badge to badge, p.actions to actions)) {
            bounds.translate(insets.left, insets.top)
            component.bounds = bounds
        }
    }

    companion object {
        const val MIN_TITLE_WIDTH = 200
    }
}
