package org.willcodes.bitbrains.ui.actions.impl

import com.intellij.icons.AllIcons
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.ui.actions.UiActionsBundle
import org.willcodes.bitbrains.ui.actions.UnsentDrafts
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.LayoutManager
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * One line with [drafts] at its left end and [buttons] at its right one, [warning] before them. The buttons are always
 * whole. Where there is too little room, the drafts are the first to be only a number, then the warning, and then the
 * drafts go; with too little even for the buttons, the line is cut off at its left.
 */
internal class BottomRow(private val drafts: DraftsLink, private val warning: WarningLabel, private val buttons: JComponent) : JPanel(null) {
    init {
        isOpaque = false
        layout = Line()
        add(drafts)
        add(warning)
        add(buttons)
    }

    override fun getMaximumSize(): Dimension = Dimension(Short.MAX_VALUE.toInt(), preferredSize.height)

    private inner class Line : LayoutManager {
        override fun addLayoutComponent(name: String?, comp: Component?) = Unit

        override fun removeLayoutComponent(comp: Component?) = Unit

        private fun gap(): Int = JBUI.scale(GAP)

        /** The width of what is at the right end, with the warning [warningWidth] wide. */
        private fun rightEnd(warningWidth: Int): Int =
            (if (buttons.isVisible) buttons.preferredSize.width else 0) + if (warning.isVisible) warningWidth + gap() else 0

        override fun preferredLayoutSize(parent: Container): Dimension {
            val shown = parent.components.filter { it.isVisible }
            val left = if (drafts.isVisible) drafts.widthOfWords() + if (buttons.isVisible) gap() else 0 else 0
            return Dimension(left + rightEnd(warning.preferredSize.width), shown.maxOfOrNull { it.preferredSize.height } ?: 0)
        }

        override fun minimumLayoutSize(parent: Container): Dimension = Dimension(0, preferredLayoutSize(parent).height)

        override fun layoutContainer(parent: Container) {
            val height = parent.height
            var left = 0
            if (drafts.isVisible) {
                val room = parent.width - if (buttons.isVisible) gap() else 0
                val width = when {
                    drafts.widthOfWords() + rightEnd(warning.preferredSize.width) <= room -> drafts.widthOfWords()
                    drafts.widthOfNumber() + rightEnd(warning.widthOfNumber()) <= room -> drafts.widthOfNumber()
                    else -> 0
                }
                val tall = drafts.preferredSize.height.coerceAtMost(height)
                drafts.setBounds(0, (height - tall) / 2, width, tall)
                if (width > 0) left = width + gap()
            }
            if (!buttons.isVisible) return
            val start = parent.width - buttons.preferredSize.width
            buttons.setBounds(start, 0, buttons.preferredSize.width, height)
            if (warning.isVisible) warning.setBounds(left, 0, (start - gap() - left).coerceAtLeast(0), height)
        }
    }

    private companion object {
        const val GAP = 8
    }
}

/**
 * How many drafts the pull request has, as a link that calls [open]: "3 Drafts" where there is room for it, else the
 * number alone, with the tooltip saying what it counts. It is not reached with the keyboard while there is no room for it.
 */
internal class DraftsLink(open: () -> Unit) : ActionLink("", { open() }) {
    private var words = ""
    private var number = ""

    init {
        withHtmlDisabled()
        isVisible = false
    }

    /** Shows [count] drafts; hidden with none. */
    fun show(count: Int) {
        isVisible = count > 0
        if (count == 0) return
        words = UnsentDrafts.text(count)
        number = count.toString()
        toolTipText = UiActionsBundle.message("details.drafts.tooltip", count)
        getAccessibleContext().accessibleName = words
        chooseText()
        revalidate()
    }

    fun widthOfWords(): Int = widthOf(words)

    fun widthOfNumber(): Int = widthOf(number)

    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        super.setBounds(x, y, width, height)
        chooseText()
        isFocusable = width > 0
    }

    private fun chooseText() {
        val shown = if (width == 0 || width >= widthOfWords()) words else number
        if (text != shown) text = shown
    }

    /** The width [shown] asks for: what the link asks for now, with the words exchanged. */
    private fun widthOf(@Nls shown: String): Int = getFontMetrics(font).let { preferredSize.width - it.stringWidth(text) + it.stringWidth(shown) }
}

/**
 * What speaks against merging, in words where there is room for all of them, else only as a number beside the icon. It
 * asks for the room of the words either way, so it shows them again as soon as there is enough.
 */
internal class WarningLabel : JBLabel(AllIcons.General.Warning) {
    private var words = ""
    private var number = ""

    init {
        withHtmlDisabled()
        isVisible = false
        horizontalAlignment = SwingConstants.TRAILING
        // Beside buttons that leave no room even for the number, the icon is left.
        minimumSize = JBUI.size(16)
    }

    fun show(words: String, count: Int) {
        this.words = words
        number = count.toString()
        // Through the getter: the field of that name is created only by it.
        getAccessibleContext().accessibleName = words
        chooseText()
        revalidate()
    }

    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        super.setBounds(x, y, width, height)
        chooseText()
    }

    /** The width it needs to show its number whole. */
    fun widthOfNumber(): Int = widthOf(number)

    override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { width = widthOfWords() }

    private fun chooseText() {
        val shown = if (width == 0 || width >= widthOfWords()) words else number
        if (text != shown) text = shown
    }

    private fun widthOfWords(): Int = widthOf(words)

    private fun widthOf(text: String): Int = insets.left + insets.right + icon.iconWidth + iconTextGap + getFontMetrics(font).stringWidth(text)
}
