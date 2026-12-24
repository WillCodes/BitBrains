package org.willcodes.bitbrains.ui.details

import com.intellij.icons.AllIcons
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.ui.hover.HoverStateListener
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.ui.details.HangingLayout.Companion.hangingInMargin
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.LayoutManager2
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.event.FocusEvent
import java.awt.event.FocusListener
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.accessibility.AccessibleAction
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import javax.accessibility.AccessibleStateSet
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

/**
 * What a section's header says about what is in it: the short [text] with its [icon], coloured by [severity], and for
 * the tooltip the [details], a line each, such as what failed. The texts may come from outside and are shown literally.
 */
internal data class SectionStatus(@Nls val text: String, val icon: Icon?, val severity: Severity, val details: List<@Nls String> = emptyList()) {
    enum class Severity {
        ERROR, WARNING, NORMAL;

        val color: Color
            get() = when (this) {
                ERROR -> NamedColorUtil.getErrorForeground()
                WARNING -> JBUI.CurrentTheme.Label.warningForeground()
                NORMAL -> UIUtil.getContextHelpForeground()
            }
    }
}

/**
 * Lists components below each other like [VerticalLayout], and lets those [hangingInMargin] start at the container's left
 * edge instead of beside its border: what they put into that margin, such as an arrow, stands left of the others' text.
 */
internal class HangingLayout private constructor(private val rows: LayoutManager2) : LayoutManager2 by rows {
    constructor(gap: Int) : this(VerticalLayout(gap))

    override fun layoutContainer(container: Container) {
        rows.layoutContainer(container)
        for (part in container.components) {
            if ((part as? JComponent)?.getClientProperty(HANGS) == true) part.setBounds(0, part.y, part.x + part.width, part.height)
        }
    }

    companion object {
        /** The width of the margin, unscaled. */
        const val MARGIN = 12
        private const val HANGS = "BitBrains.HangsInMargin"

        /** Marks this component to start in the margin. */
        fun <C : JComponent> C.hangingInMargin(): C = apply { putClientProperty(HANGS, true) }
    }
}

/**
 * A part of the details view that folds away under its header: [title], how many things are in it, and at the right end
 * its status, which the header shows whether the section is expanded or not. A click anywhere on the header, or Enter or Space while it has
 * the focus, folds or unfolds it, and [choices] remembers that for the next pull request opened. The header is outlined while
 * the keyboard is used on it, not for a click.
 *
 * It hangs in the margin of a [HangingLayout]: the arrow is there, the title and the content line up with the parts around.
 */
internal class CollapsibleSection(
    private val section: FoldingSection,
    @Nls private val title: String,
    private val choices: SectionChoices = SectionChoices.getInstance(),
) {
    private val arrow = JBLabel().apply {
        // Narrower than the icon, whose sides are empty.
        horizontalAlignment = SwingConstants.CENTER
        preferredSize = JBUI.size(HangingLayout.MARGIN, 16)
    }
    private val count = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val status = plainLabel().apply {
        horizontalAlignment = SwingConstants.TRAILING
        // Cut short in a narrow view, down to its icon; the tooltip says it all.
        minimumSize = JBUI.size(16)
    }
    private val body = Wrapper().apply {
        isOpaque = false
        border = JBUI.Borders.empty(2, HangingLayout.MARGIN, 0, 0)
    }

    /** The whole line that folds and unfolds the section. */
    val header: JComponent get() = line

    private val line = Header()

    val component: JComponent = JPanel(VerticalLayout(0)).apply {
        isOpaque = false
        add(header)
        add(body)
    }.hangingInMargin()

    var expanded: Boolean = choices.isExpanded(section)
        private set

    init {
        follow()
        describe(null, null)
    }

    /** Shows [content] below the header while the section is expanded. */
    fun setContent(content: JComponent) {
        body.setContent(content)
        body.revalidate()
        body.repaint()
    }

    /** Shows how many things are in the section and their [status]; null for either leaves it out. */
    fun describe(number: Int?, status: SectionStatus?) {
        count.text = number?.let { UiDetailsBundle.message("section.count", it) }.orEmpty()
        count.isVisible = number != null
        this.status.text = status?.text.orEmpty()
        this.status.icon = status?.icon
        this.status.foreground = (status?.severity ?: SectionStatus.Severity.NORMAL).color
        header.toolTipText = tooltip(status)
        header.accessibleContext.accessibleName = listOfNotNull(title, number?.toString(), status?.text).joinToString(", ")
        header.revalidate()
        header.repaint()
    }

    /** Folds or unfolds the section, and remembers it. */
    fun toggle() {
        show(!expanded)
        choices.setExpanded(section, expanded)
    }

    /** Unfolds the section for something in it that was asked for, such as a field to write in; what the user chose for the next one stays. */
    fun reveal() {
        if (!expanded) show(true)
    }

    private fun show(isExpanded: Boolean) {
        expanded = isExpanded
        // Otherwise the focus would go to whatever comes next, which may be far away.
        val focused = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        if (!expanded && focused != null && SwingUtilities.isDescendingFrom(focused, body)) line.takeFocus()
        follow()
        val states = listOf(AccessibleState.COLLAPSED, AccessibleState.EXPANDED).let { if (expanded) it else it.reversed() }
        header.accessibleContext.firePropertyChange(AccessibleContext.ACCESSIBLE_STATE_PROPERTY, states[0], states[1])
        component.revalidate()
        component.repaint()
    }

    private fun follow() {
        arrow.icon = if (expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
        body.isVisible = expanded
    }

    private fun tooltip(status: SectionStatus?): String? {
        if (status == null) return null
        val shown = status.details.take(MAX_TOOLTIP_LINES)
        val more = status.details.size - shown.size
        val lines = listOf(UiDetailsBundle.message("section.tooltip", title, status.text)) + shown.map(OutsideText::line) +
            listOfNotNull(more.takeIf { it > 0 }?.let { UiDetailsBundle.message("section.tooltip.more", it) })
        return HtmlBuilder().appendWithSeparators(HtmlChunk.br(), lines.map(HtmlChunk::text)).wrapWith(HtmlChunk.html()).toString()
    }

    /** Its labels have no listeners or tooltips of their own, so the mouse over any of them is over the header. */
    private inner class Header : JPanel(BorderLayout()) {
        private var hovered = false

        /** Whether it is outlined, as it has the focus and the keyboard is what it is used with. */
        private var outlined = false
            set(value) {
                field = value
                repaint()
            }

        /** True while a click folds or unfolds the section. */
        private var clicked = false

        init {
            isOpaque = false
            isFocusable = true
            border = JBUI.Borders.empty(2, 0)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val names = JPanel(HorizontalLayout(GAP, SwingConstants.CENTER)).apply {
                isOpaque = false
                add(JBLabel(title).apply { font = JBUI.Fonts.label().asBold() })
                add(count)
            }
            add(arrow, BorderLayout.WEST)
            add(JPanel(BorderLayout(JBUI.scale(GAP), 0)).apply {
                isOpaque = false
                add(names, BorderLayout.WEST)
                add(status, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
            addMouseListener(object : MouseAdapter() {
                // On release, so a click that moves the mouse a little counts as well.
                override fun mouseReleased(e: MouseEvent) {
                    if (e.button != MouseEvent.BUTTON1 || !contains(e.point)) return
                    clicked = true
                    try {
                        outlined = false
                        takeFocus()
                        toggle()
                    } finally {
                        clicked = false
                    }
                }
            })
            for (key in listOf(KeyEvent.VK_ENTER, KeyEvent.VK_SPACE)) registerKeyboardAction({ outlined = true; toggle() }, KeyStroke.getKeyStroke(key, 0), WHEN_FOCUSED)
            addFocusListener(object : FocusListener {
                private var outlinedInWindow = false

                override fun focusGained(e: FocusEvent) {
                    outlined = when (e.cause) {
                        FocusEvent.Cause.MOUSE_EVENT -> false
                        // Back in the window it is as it was when the window was left.
                        FocusEvent.Cause.ACTIVATION -> outlinedInWindow
                        else -> true
                    }
                }

                override fun focusLost(e: FocusEvent) {
                    outlinedInWindow = outlined
                    outlined = false
                }
            })
            object : HoverStateListener() {
                override fun hoverChanged(component: Component, hovered: Boolean) {
                    this@Header.hovered = hovered
                    repaint()
                }
            }.addTo(this)
        }

        fun takeFocus() {
            requestFocusInWindow(if (clicked) FocusEvent.Cause.MOUSE_EVENT else FocusEvent.Cause.UNKNOWN)
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            if (!hovered && !outlined) return
            val g2 = g.create() as Graphics2D
            try {
                GraphicsUtil.setupAAPainting(g2)
                val arc = JBUI.scale(ARC)
                if (hovered) {
                    g2.color = JBUI.CurrentTheme.ActionButton.hoverBackground()
                    g2.fillRoundRect(0, 0, width, height, arc, arc)
                }
                if (outlined) {
                    g2.color = JBUI.CurrentTheme.Focus.focusColor()
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
            } finally {
                g2.dispose()
            }
        }

        override fun getAccessibleContext(): AccessibleContext {
            if (accessibleContext == null) accessibleContext = AccessibleHeader()
            return accessibleContext
        }

        /** For screen readers, a button that says whether it is expanded. */
        private inner class AccessibleHeader : AccessibleJPanel(), AccessibleAction {
            override fun getAccessibleRole(): AccessibleRole = AccessibleRole.PUSH_BUTTON

            override fun getAccessibleStateSet(): AccessibleStateSet = super.getAccessibleStateSet().apply {
                add(AccessibleState.EXPANDABLE)
                add(if (expanded) AccessibleState.EXPANDED else AccessibleState.COLLAPSED)
            }

            override fun getAccessibleAction(): AccessibleAction = this

            override fun getAccessibleActionCount(): Int = 1

            override fun getAccessibleActionDescription(i: Int): String = UiDetailsBundle.message(if (expanded) "section.collapse" else "section.expand")

            override fun doAccessibleAction(i: Int): Boolean {
                if (i != 0) return false
                toggle()
                return true
            }
        }
    }

    private companion object {
        const val GAP = 4
        const val ARC = 6

        /** The most lines of details in the tooltip. */
        const val MAX_TOOLTIP_LINES = 10
    }
}
