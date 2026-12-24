package org.willcodes.bitbrains.ui.comment

import com.intellij.icons.AllIcons
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.AnimatedIcon
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import org.willcodes.bitbrains.ui.icons.ReviewIcons

/**
 * The icon controls of the rows of actions on comments and tasks (a comment's header, a task row), so every such row
 * looks and behaves the same: each control is as large as an inline action of the IDE, shows only its icon, has its
 * name as tooltip and as accessible name, shows a background while the pointer is over it, takes the keyboard focus
 * with Tab, and runs with Space as any button. While what it started runs, a busy icon shows in place of its own.
 */
internal object IconControls {
    val EDIT: Icon get() = AllIcons.Actions.Edit
    val PUBLISH: Icon get() = ReviewIcons.PUBLISH
    val DELETE: Icon get() = AllIcons.Actions.GC
    val RESOLVE: Icon get() = AllIcons.Actions.Checked
    val REOPEN: Icon get() = AllIcons.Actions.Rollback
    val ADD_TASK: Icon get() = AllIcons.Actions.AddList
    val MORE: Icon get() = AllIcons.Actions.More
    val RETRY: Icon get() = AllIcons.Actions.Refresh
    val DISMISS: Icon get() = AllIcons.Actions.Close

    /** Space between two controls of a row, unscaled. */
    const val GAP: Int = 4

    /** How wide and tall a control is, unscaled. */
    const val SIZE: Int = 22

    /**
     * A control showing [icon]; [name] is its tooltip and accessible name. A [primary] one, the usual action of its
     * row, is filled as a default button is. [action] gets the control itself.
     */
    fun button(icon: Icon, name: String, primary: Boolean = false, action: (JComponent) -> Unit): IconButton {
        val button = IconButton(icon, name, primary)
        button.addActionListener { if (!button.busy) action(button) }
        return button
    }

    /**
     * Shows [tooltip] on [control] (why it is disabled, for example) while its accessible name stays [name], what the
     * control does.
     */
    fun describe(control: JComponent, name: String, tooltip: String?) {
        control.toolTipText = tooltip ?: name
        control.accessibleContext?.accessibleName = name
        control.accessibleContext?.accessibleDescription = tooltip?.takeIf { it != name }
    }
}

/**
 * A square button showing only an icon, with the toolbar's hover and pressed backgrounds and a focus outline; a
 * [primary] one has the default button's fill. Its size never depends on its state.
 */
internal class IconButton(icon: Icon, name: String, val primary: Boolean = false) : JButton(icon) {
    private val spinner = AnimatedIcon.Default()

    /** While true a busy icon shows in place of the button's own, at the same place, and a press does nothing. */
    var busy: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    /** The icon showing now. */
    val shownIcon: Icon? get() = if (busy) spinner else icon

    init {
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        isOpaque = false
        isRolloverEnabled = true
        border = JBUI.Borders.empty()
        margin = JBUI.emptyInsets()
        toolTipText = name
        // Through the getter: the field of that name is created only by it.
        getAccessibleContext().accessibleName = name
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(IconControls.SIZE), JBUI.scale(IconControls.SIZE))

    override fun getMinimumSize(): Dimension = preferredSize

    override fun getMaximumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            val arc = JBUI.scale(ARC)
            val filled = primary && isEnabled && !busy
            val background = when {
                busy || !isEnabled -> null
                filled -> JBUI.CurrentTheme.Button.defaultButtonColorStart()
                model.isPressed && model.isArmed -> JBUI.CurrentTheme.ActionButton.pressedBackground()
                model.isRollover -> JBUI.CurrentTheme.ActionButton.hoverBackground()
                else -> null
            }
            if (background != null) {
                g2.color = if (filled && model.isRollover) background.brighter() else background
                g2.fillRoundRect(0, 0, width, height, arc, arc)
            }
            if (isFocusOwner) {
                g2.color = JBUI.CurrentTheme.Focus.focusColor()
                g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            }
            val shown = shownIcon?.let {
                when {
                    busy -> it
                    !isEnabled -> IconLoader.getDisabledIcon(it)
                    // The light icon a dark theme has, as the text of a default button is light in every theme.
                    filled -> IconLoader.getDarkIcon(it, true)
                    else -> it
                }
            } ?: return
            shown.paintIcon(this, g2, (width - shown.iconWidth) / 2, (height - shown.iconHeight) / 2)
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val ARC = 6
    }
}
