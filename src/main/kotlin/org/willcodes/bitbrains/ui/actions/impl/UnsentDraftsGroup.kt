package org.willcodes.bitbrains.ui.actions.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.ex.TooltipDescriptionProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.willcodes.bitbrains.ui.actions.UiActionsBundle
import org.willcodes.bitbrains.ui.actions.UnsentDrafts
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.font.FontRenderContext
import javax.swing.Icon
import kotlin.math.ceil

/**
 * The menu of what can be done with the unpublished drafts of the pull request in the context, named with how many
 * there are, also in a toolbar; hidden while there are none. It publishes nothing itself. Its tooltip names submitting
 * the review only while the pull request is open, as only then the menu has it.
 */
internal class UnsentDraftsGroup : DefaultActionGroup(), DumbAware, TooltipDescriptionProvider {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val context = PullRequestContext.of(e)
        val count = context?.unsentDrafts ?: 0
        e.presentation.isEnabledAndVisible = count > 0
        if (context == null || count == 0) return
        e.presentation.text = UnsentDrafts.text(count)
        e.presentation.description = if (context.permissions.open) templatePresentation.description else UiActionsBundle.message("drafts.description.closed")
        e.presentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
    }
}

/** [icon] with [count] written beside it, in the colour and font of labels. Equal for the same icon and number. */
internal data class CountedIcon(private val icon: Icon, private val count: Int) : Icon {
    private val text: String get() = count.toString()

    override fun getIconWidth(): Int =
        icon.iconWidth + JBUI.scale(GAP + END) + ceil(JBUI.Fonts.label().getStringBounds(text, FontRenderContext(null, true, true)).width).toInt()

    override fun getIconHeight(): Int = icon.iconHeight

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        icon.paintIcon(c, g, x, y)
        val own = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAntialiasing(own)
            own.font = JBUI.Fonts.label()
            own.color = UIUtil.getLabelForeground()
            val metrics = own.fontMetrics
            own.drawString(text, x + icon.iconWidth + JBUI.scale(GAP), y + (iconHeight - metrics.height) / 2 + metrics.ascent)
        } finally {
            own.dispose()
        }
    }

    private companion object {
        const val GAP = 2

        /** Free after the number, so it is not taken for the next button's. */
        const val END = 3
    }
}
