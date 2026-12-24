package org.willcodes.bitbrains.git.impl

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JTextArea
import javax.swing.plaf.TextUI
import javax.swing.text.View

/**
 * [text] shown whole and literally, never as markup: it takes as many lines as the width there is needs, and a word
 * longer than a line goes on in the next one, so no part of it is ever cut off.
 */
internal class WrappedText(text: String) : JTextArea(text) {
    init {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        font = JBUI.Fonts.label()
        foreground = UIUtil.getLabelForeground()
        addComponentListener(object : ComponentAdapter() {
            // The height follows the width, which is known only once the text was laid out.
            override fun componentResized(e: ComponentEvent) = revalidate()
        })
    }

    /** As high as the text needs in the width there is; asks for no width of its own. */
    override fun getPreferredSize(): Dimension {
        val available = generateSequence(parent) { it.parent }.map { it.width }.firstOrNull { it > 0 } ?: DEFAULT_WIDTH
        val width = if (this.width > 0) this.width else available
        val root = (getUI() as TextUI).getRootView(this)
        root.setSize(width.toFloat(), Short.MAX_VALUE.toFloat())
        return Dimension(0, root.getPreferredSpan(View.Y_AXIS).toInt())
    }

    /** Can always be narrower: it then takes more lines. A text area would keep the width it has. */
    override fun getMinimumSize(): Dimension = preferredSize

    private companion object {
        const val DEFAULT_WIDTH = 400
    }
}
