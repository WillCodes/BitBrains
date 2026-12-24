package org.willcodes.bitbrains.ui.account

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBList
import com.intellij.util.text.DateFormatUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.AccountManagement
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.DefaultAccountSetting
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.ui.account.impl.AccountRemoval
import org.willcodes.bitbrains.ui.account.impl.AccountUiScope
import java.awt.Dimension
import java.time.Instant
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.ListSelectionModel

/**
 * The accounts list for a settings page: add (sign in), remove (after confirmation), set as the project's default,
 * and sign in again; and, apart from the list, the SSH hosts of the selected account ([sshHosts]). Lives until
 * [parent] is disposed.
 */
internal class AccountsPanel(private val project: Project, parent: Disposable) {
    private val scope = AccountUiScope.childOf(parent)

    // The stored accounts are first read off the UI thread, in case this page opens before anything else loaded them.
    val model = AccountsPanelModel(
        scope,
        flow { emitAll(service<AccountRegistry>().accounts) }.flowOn(Dispatchers.Default),
        project.service<DefaultAccountSetting>(),
        flow { emitAll(service<AccountRegistry>().unreadable) }.flowOn(Dispatchers.Default),
        isStored = { it in service<AccountRegistry>().stored.value },
        offersSharing = FeatureSwitch.SHARE_PROJECT.states,
    ) { row ->
        val removal = AccountRemoval.inApplication()
        when (row) {
            is AccountRow -> removal.start(row.id, row.title)
            is UnreadableAccountRow -> removal.start(row.account, row.title)
        }
    }

    // Changes run in the application's account scope, so closing the settings does not stop one half-way.
    private val sshHostsModel = SshHostsModel(
        scope,
        model.rows,
        add = { account, host -> service<AccountUiScope>().scope.launch { service<AccountManagement>().addSshHost(account, host) } },
        remove = { account, host -> service<AccountUiScope>().scope.launch { service<AccountManagement>().removeSshHost(account, host) } },
    )
    private val sshHostsPanel = SshHostsPanel(sshHostsModel)

    /** The SSH hosts of the selected Data Center account; hidden while no account is on such a server. */
    val sshHosts: JComponent get() = sshHostsPanel.component

    /** True while something chosen or typed here is not stored yet. */
    fun isModified(): Boolean = model.isModified() || sshHostsModel.isModified()

    /** Stores what was chosen and typed; throws, storing nothing, when a typed SSH host cannot be read. */
    @Throws(ConfigurationException::class)
    fun apply() {
        checkEntries()
        model.apply()
        sshHostsModel.apply()
        sshHostsPanel.showTyped()
    }

    /** Throws when a typed SSH host cannot be read. */
    @Throws(ConfigurationException::class)
    fun checkEntries() {
        sshHostsModel.problem()?.let { throw ConfigurationException(it) }
    }

    fun reset() {
        model.reset()
        sshHostsModel.reset()
        sshHostsPanel.showTyped()
    }

    /** True while the rows are being replaced, so the selection lost meanwhile is not taken as the user's. */
    private var updatingRows = false

    private val listModel = CollectionListModel<AccountListRow>()
    /** Asks for no width of its own, so a long account never widens the page; its row has it all as a tooltip. */
    private val list = object : JBList<AccountListRow>(listModel) {
        override fun getPreferredScrollableViewportSize(): Dimension = Dimension(0, super.getPreferredScrollableViewportSize().height)
        override fun getScrollableTracksViewportWidth(): Boolean = true
    }.apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = Renderer()
        emptyText.text = UiAccountBundle.message("accounts.empty")
        addListSelectionListener { if (!updatingRows) showSshHostsOfSelected() }
    }

    val component: JComponent = ToolbarDecorator.createDecorator(list)
        .disableUpDownActions()
        .setAddAction { BitbucketSignIn.signIn(project, list) }
        .setAddActionName(UiAccountBundle.message("accounts.add"))
        .setRemoveAction { removeSelected() }
        .setRemoveActionName(UiAccountBundle.message("accounts.remove"))
        .addExtraAction(SetDefaultAction())
        .addExtraAction(ClearDefaultAction())
        .addExtraAction(SignInAgainAction())
        .createPanel()

    init {
        scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
            model.listed.collect(::show)
        }
        scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
            sshHostsModel.state.collect(sshHostsPanel::show)
        }
    }

    private val selectedAccount: AccountRow? get() = list.selectedValue as? AccountRow

    private fun show(rows: List<AccountListRow>) {
        val selected = list.selectedValue?.key
        updatingRows = true
        try {
            listModel.replaceAll(rows)
            val index = rows.indexOfFirst { it.key == selected }
            if (index >= 0) list.selectedIndex = index
        } finally {
            updatingRows = false
        }
        showSshHostsOfSelected()
    }

    private fun showSshHostsOfSelected() = sshHostsModel.select(selectedAccount?.id)

    private fun removeSelected() {
        val row = list.selectedValue ?: return
        // Some message dialogs always render HTML and others only when the text is marked as HTML, so the text is
        // marked as HTML here and the escaped name reads the same in both.
        val message = HtmlBuilder()
            .append(
                when (row) {
                    is AccountRow -> UiAccountBundle.message("accounts.remove.confirm.message", UiAccountBundle.message("accounts.title.on.server", row.title, row.server))
                    is UnreadableAccountRow -> UiAccountBundle.message("accounts.remove.confirm.message", row.title)
                },
            )
            .wrapWithHtmlBody()
            .toString()
        val confirmed = Messages.showYesNoDialog(
            list,
            message,
            UiAccountBundle.message("accounts.remove.confirm.title"),
            Messages.getQuestionIcon(),
        ) == Messages.YES
        if (confirmed) model.remove(row)
    }

    private inner class ClearDefaultAction : DumbAwareAction(
        UiAccountBundle.lazyMessage("accounts.clear.default"),
        UiAccountBundle.lazyMessage("accounts.clear.default.description"),
        AllIcons.Actions.Cancel,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = model.hasListedDefault
        }

        override fun actionPerformed(e: AnActionEvent) = model.setDefault(null)
    }

    private inner class SetDefaultAction : DumbAwareAction(
        UiAccountBundle.lazyMessage("accounts.set.default"),
        UiAccountBundle.lazyMessage("accounts.set.default.description"),
        AllIcons.Actions.Checked,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            val row = selectedAccount
            e.presentation.isEnabled = row != null && !row.isDefault
        }

        override fun actionPerformed(e: AnActionEvent) {
            selectedAccount?.let { model.setDefault(it.id) }
        }
    }

    private inner class SignInAgainAction : DumbAwareAction(
        UiAccountBundle.lazyMessage("accounts.sign.in.again"),
        UiAccountBundle.lazyMessage("accounts.sign.in.again.description"),
        AllIcons.Actions.Refresh,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = selectedAccount != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            selectedAccount?.let { BitbucketSignIn.reauthenticate(project, it.id, list) }
        }
    }

    private class Renderer : ColoredListCellRenderer<AccountListRow>() {
        override fun customizeCellRenderer(list: JList<out AccountListRow>, value: AccountListRow?, index: Int, selected: Boolean, hasFocus: Boolean) {
            if (value == null) return
            append(value.title, if (value.needsAttention) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
            val notes = value.notes(Instant.now()) { DateFormatUtil.formatDate(it.toEpochMilli()) }
            if (notes.isNotEmpty()) append("  " + notes.joinToString(" · "), SimpleTextAttributes.GRAYED_ATTRIBUTES)
            // A row cut off by a narrow page stays readable on hover.
            // Names come from Bitbucket: escaped, so a name can never be read as markup.
            toolTipText = HtmlBuilder().append((listOf(value.title) + notes).joinToString(" · ")).wrapWithHtmlBody().toString()
        }
    }
}
