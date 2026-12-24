package org.willcodes.bitbrains.ui.account

import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.ui.text.inlineLabelText
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/**
 * The SSH hosts part of the accounts settings: a field for a host or a pasted clone command with what it is read as
 * below it, and the hosts of the account with a remove button. [show] is called on the UI thread for each state.
 */
internal class SshHostsPanel(private val model: SshHostsModel) {
    /** Asks for no width, so a long name never widens the page; the tooltip has it all. */
    private val title = object : JBLabel() {
        override fun getPreferredSize(): Dimension = Dimension(0, super.getPreferredSize().height)
        override fun getMinimumSize(): Dimension = preferredSize
    }

    /** True while an account's hosts are shown; otherwise everything stays in its place, disabled. */
    private var isShown = false
    private var updatingText = false
    /** Asks for the width of its few columns, whatever is typed, and gets all the room beside the button. */
    private val field = JBTextField(FIELD_COLUMNS).apply {
        emptyText.text = UiAccountBundle.message("ssh.hosts.placeholder")
        accessibleContext.accessibleName = UiAccountBundle.message("ssh.hosts.field")
        toolTipText = UiAccountBundle.message("ssh.hosts.placeholder")
        isEnabled = false
    }
    private val addButton = JButton(UiAccountBundle.message("ssh.hosts.add"))

    /** Always takes its line and asks for no width, so nothing moves while the user types; the tooltip has it all. */
    private val reading = object : JBLabel(" ") {
        override fun getPreferredSize(): Dimension = Dimension(0, super.getPreferredSize().height)
        override fun getMinimumSize(): Dimension = preferredSize
    }
    private val listModel = CollectionListModel<SshHost>()
    private val list = object : JBList<SshHost>(listModel) {
        override fun getPreferredScrollableViewportSize(): Dimension = Dimension(0, super.getPreferredScrollableViewportSize().height)
        override fun getScrollableTracksViewportWidth(): Boolean = true
    }.apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        visibleRowCount = VISIBLE_HOSTS
        isEnabled = false
        emptyText.text = UiAccountBundle.message("ssh.hosts.none")
        cellRenderer = object : ColoredListCellRenderer<SshHost>() {
            override fun customizeCellRenderer(list: JList<out SshHost>, value: SshHost?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value == null) return
                append(value.text)
                toolTipText = value.text
            }
        }
    }
    private val editor = JPanel(VerticalLayout(GAP)).apply {
        isOpaque = false
        add(
            JPanel(BorderLayout(JBUI.scale(GAP), 0)).apply {
                isOpaque = false
                add(field, BorderLayout.CENTER)
                add(addButton, BorderLayout.EAST)
            },
        )
        add(reading)
        add(
            ToolbarDecorator.createDecorator(list)
                .disableAddAction()
                .disableUpDownActions()
                .setRemoveAction { list.selectedValue?.let(model::remove) }
                .setRemoveActionName(UiAccountBundle.message("ssh.hosts.remove"))
                .createPanel(),
        )
    }

    val component: JComponent = JPanel(VerticalLayout(GAP)).apply {
        isOpaque = false
        isVisible = false
        add(title)
        add(editor)
        add(panel { row { comment(UiAccountBundle.message("ssh.hosts.comment"), MAX_LINE_LENGTH_WORD_WRAP) } }.apply { isOpaque = false })
    }

    init {
        field.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!updatingText) model.type(field.text)
                showReading()
            }
        })
        field.addActionListener { addEntered() }
        addButton.addActionListener { addEntered() }
        showReading()
    }

    fun show(state: SshHostsState) {
        component.isVisible = state != SshHostsState.None
        model.forgetUnlisted()
        // Disabled rather than hidden, so selecting an account moves nothing on the page.
        isShown = state is SshHostsState.Shown
        field.isEnabled = isShown
        list.isEnabled = isShown
        val text = when (state) {
            SshHostsState.None -> ""
            SshHostsState.ChooseAccount -> UiAccountBundle.message("ssh.hosts.choose.account")
            is SshHostsState.Shown -> state.title
        }
        title.text = inlineLabelText(text)
        title.toolTipText = if (text.isEmpty()) null else HtmlBuilder().append(text).wrapWithHtmlBody().toString()
        val chosen = list.selectedValue
        listModel.replaceAll((state as? SshHostsState.Shown)?.hosts.orEmpty())
        if (chosen != null) list.setSelectedValue(chosen, false)
        showTyped()
    }

    /**
     * Shows the text typed for the account shown, which changes with the account and when the page is applied or reset.
     */
    fun showTyped() {
        if (field.text != model.text) {
            updatingText = true
            try {
                field.text = model.text
            } finally {
                updatingText = false
            }
        }
        showReading()
    }

    private fun addEntered() {
        if (model.add(field.text)) field.text = ""
    }

    private fun showReading() {
        val entry = model.read(field.text)
        reading.text = entry.message ?: " "
        reading.toolTipText = entry.message
        reading.foreground = if (entry.isProblem) UIUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
        addButton.isEnabled = isShown && entry.host != null
    }

    private companion object {
        const val GAP = 6
        const val FIELD_COLUMNS = 10
        const val VISIBLE_HOSTS = 3
    }
}
