package org.willcodes.bitbrains.agent.handoff

import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.DslComponentProperty
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.RowsRange
import com.intellij.ui.dsl.builder.panel as dialogPanel
import com.intellij.ui.dsl.gridLayout.UnscaledGaps
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * A settings page of the agent features, made of [rows], that takes the width the Settings dialog has for it.
 *
 * The dialog puts a page in a scroll pane and never makes it narrower than its preferred width. That is the width of
 * its longest line, up to 70 characters for a comment that wraps, so a plain page gets a horizontal scroll bar and
 * runs under the vertical one long before its rows run out of room. This page asks only for the width its rows cannot
 * do without. Comments longer than a line need `MAX_LINE_LENGTH_WORD_WRAP`: by default they are 70 characters wide
 * at any width of the page.
 */
internal fun agentSettingsPage(rows: Panel.() -> Unit): DialogPanel {
    val content = dialogPanel(rows)
    return dialogPanel {
        row { cell(Shrinking(content, wantsAll = false)).align(Align.FILL) }.resizableRow()
    }.apply {
        // The page itself is what the dialog stores, resets and checks, so it answers for the rows inside it.
        applyCallbacks = content.applyCallbacks
        resetCallbacks = content.resetCallbacks
        isModifiedCallbacks = content.isModifiedCallbacks
        validationRequestors = content.validationRequestors
        validationsOnInput = content.validationsOnInput
        validationsOnApply = content.validationsOnApply
        preferredFocusedComponent = content.preferredFocusedComponent
    }
}

/**
 * Rows of a [agentSettingsPage] that never take more width than they need, and less when the page is narrower: columns
 * that hold a `resizableColumn` give way then, down to the minimum size of what is in them. On their own such columns
 * would also take the room a wide page has left, and move what follows them away. The rows are stored, reset and
 * switched off with the page; they cannot have checks of what is typed in them, as the page would not run those.
 */
internal fun Panel.rowsGivingWay(rows: Panel.() -> Unit) {
    lateinit var all: RowsRange
    val content = dialogPanel { all = rowsRange(rows) }
    check(content.validationsOnInput.isEmpty() && content.validationsOnApply.isEmpty()) { "Checks in these rows would never run" }
    row {
        cell(Shrinking(content, wantsAll = true) { all.enabled(it) })
            .resizableColumn()
            .onApply(content::apply)
            .onReset(content::reset)
            .onIsModified(content::isModified)
    }
}

/**
 * Shows [content] at any width down to the least it can do with. It asks for the width of all lines whole when it
 * [wantsAll], otherwise only for that least width. [onEnabled] passes on being switched on or off.
 */
private class Shrinking(
    private val content: DialogPanel,
    private val wantsAll: Boolean,
    private val onEnabled: (Boolean) -> Unit = {},
) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        // The outlines around check boxes and fields reach a little beyond the rows. They get room here, which then
        // counts as an outline of this panel, so the rows start and end where they would without it.
        content.border = JBUI.Borders.empty(OUTLINE)
        putClientProperty(DslComponentProperty.VISUAL_PADDINGS, UnscaledGaps(OUTLINE, OUTLINE, OUTLINE, OUTLINE))
        add(content, BorderLayout.CENTER)
    }

    override fun getPreferredSize(): Dimension =
        if (wantsAll) content.preferredSize else Dimension(content.minimumSize.width, content.preferredSize.height)

    override fun getMinimumSize(): Dimension = content.minimumSize

    /**
     * A text knows its height only once it has its width, which is after the rows were given their heights. Those that
     * got another width are laid out again: the size of the page, which would bring that about, may well be the same.
     * Only widths are looked at here, as asking a text for its height can undo the layout going on.
     */
    override fun validateTree() {
        val before = texts().associateWith { it.width }
        super.validateTree()
        val changed = before.filter { (text, width) -> text.width != width }.keys
        if (changed.isNotEmpty()) SwingUtilities.invokeLater { changed.forEach { it.revalidate() } }
    }

    private fun texts(): List<JEditorPane> = UIUtil.findComponentsOfType(content, JEditorPane::class.java)

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        onEnabled(enabled)
    }

    private companion object {
        const val OUTLINE = 5
    }
}
