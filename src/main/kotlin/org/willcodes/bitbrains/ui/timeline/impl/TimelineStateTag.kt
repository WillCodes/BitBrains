package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.ui.timeline.TimelineHeader
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints

/**
 * The pull request's state in the timeline's header, as its tab shows it: the state's name in its colour (green for
 * open, blue for merged, red for declined, grey for a draft or superseded) on a light round tag of the same colour.
 */
internal class TimelineStateTag : JBLabel() {
    init {
        isOpaque = false
        border = JBUI.Borders.empty(1, 6)
        isVisible = false
    }

    /** The colour the tag is drawn in, following [header]'s state. */
    var color: Color = UIUtil.getContextHelpForeground()
        private set

    fun show(header: TimelineHeader) {
        text = TimelinePresentation.stateText(header)
        color = colorOf(header)
        foreground = color
        isVisible = true
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = Color(color.red, color.green, color.blue, BACKGROUND_ALPHA)
            val arc = JBUI.scale(ARC)
            g2.fillRoundRect(0, 0, width, height, arc, arc)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }

    companion object {
        private const val BACKGROUND_ALPHA = 41
        private const val ARC = 8

        private val OPEN = JBColor.namedColor("Label.successForeground", JBColor(0x208A3C, 0x5FAD65))
        private val MERGED = JBColor.namedColor("BitBrains.PullRequest.State.Merged", JBColor(0x3574F0, 0x548AF7))
        private val DECLINED = JBColor.namedColor("Label.errorForeground", JBColor(0xDB3B4B, 0xDB5C5C))
        private val INACTIVE = JBColor.namedColor("BitBrains.PullRequest.State.Inactive", JBColor(0x6C707E, 0x868A91))

        fun colorOf(header: TimelineHeader): Color = when {
            header.state == PullRequestState.OPEN && header.draft -> INACTIVE
            header.state == PullRequestState.OPEN -> OPEN
            header.state == PullRequestState.MERGED -> MERGED
            header.state == PullRequestState.DECLINED -> DECLINED
            else -> INACTIVE
        }
    }
}
