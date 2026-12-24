package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.icons.AllIcons
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.ui.timeline.TimelineEventKind
import org.willcodes.bitbrains.ui.timeline.TimelineItem
import org.willcodes.bitbrains.ui.timeline.UiTimelineBundle
import java.awt.Dimension
import java.awt.Graphics
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.swing.Icon
import javax.swing.JComponent

/**
 * The timeline's left rail beside one entry: a thin vertical line down the entry's whole height, joining the rails of
 * the entries above and below, with the icon of the entry's type on it at [iconTop] (unscaled) from the top. The icon
 * is named for screen readers by [name].
 */
internal open class RailMarker(val icon: Icon, @Nls private val name: String, private val iconTop: Int) : JComponent() {
    init {
        isOpaque = false
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(WIDTH), icon.iconHeight + JBUI.scale(iconTop))

    override fun getMinimumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val x = width / 2
        g.color = LINE
        g.fillRect(x - JBUI.scale(1) / 2, 0, maxOf(1, JBUI.scale(1)), height)
        val top = JBUI.scale(iconTop)
        // The line stops behind the icon, which sits on a disc of the background so it reads clearly.
        g.color = UIUtil.findNearestOpaque(this)?.background ?: JBColor.background()
        g.fillOval(x - icon.iconWidth / 2 - JBUI.scale(2), top - JBUI.scale(2), icon.iconWidth + JBUI.scale(4), icon.iconHeight + JBUI.scale(4))
        icon.paintIcon(this, g, x - icon.iconWidth / 2, top)
    }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext = object : AccessibleJComponent() {
                override fun getAccessibleRole(): AccessibleRole = AccessibleRole.ICON
            }
        }
        return accessibleContext.also { it.accessibleName = name }
    }

    companion object {
        const val WIDTH = 28

        private val LINE = JBColor.namedColor("BitBrains.Timeline.Rail", JBColor.border())

        /** The marker of [item]: its event kind's icon for an event, a speech balloon for a thread, a branch for the description. */
        fun of(item: TimelineItem, iconTop: Int): RailMarker = when (item) {
            is TimelineItem.Event -> EventKindLabel(item.kind, iconTop)
            is TimelineItem.Description -> RailMarker(AllIcons.Vcs.Branch, UiTimelineBundle.message("rail.description"), iconTop)
            is TimelineItem.GeneralThread, is TimelineItem.CodeThread -> RailMarker(AllIcons.General.Balloon, UiTimelineBundle.message("rail.comment"), iconTop)
        }
    }
}

/** The rail marker of an event: the icon of its kind, named by the kind for screen readers. */
internal class EventKindLabel(val kind: TimelineEventKind, iconTop: Int) :
    RailMarker(TimelinePresentation.eventIcon(kind), TimelinePresentation.eventKindName(kind), iconTop)
