package org.willcodes.bitbrains.git.impl

import com.intellij.dvcs.ui.CloneDvcsValidationUtils
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vcs.CheckoutProvider
import com.intellij.openapi.vcs.ui.cloneDialog.VcsCloneDialogExtension
import com.intellij.openapi.vcs.ui.cloneDialog.VcsCloneDialogExtensionComponent
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import git4idea.checkout.GitCheckoutProvider
import git4idea.commands.Git
import git4idea.remote.GitRememberedInputs
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.flow.combine
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.core.account.AccountManagement
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.SshHost
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.git.GitIntegrationBundle
import org.willcodes.bitbrains.ui.account.BitbucketSignIn
import org.willcodes.bitbrains.ui.text.inlineLabelText
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Point
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.ButtonGroup
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JViewport
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/**
 * A Bitbucket tab for the IDE's clone dialog. It is not registered, so the dialog does not show it: Bitbucket Cloud no
 * longer offers the list of repositories across workspaces that the tab is filled from. It is compiled without the
 * bridges to the interface's default methods, so it neither overrides nor calls the deprecated one-argument component
 * factory.
 */
@JvmDefaultWithoutCompatibility
internal class BitbucketCloneExtension : VcsCloneDialogExtension {
    override fun getName(): String = GitIntegrationBundle.message("clone.tab.name")

    override fun getIcon(): Icon = ICON

    override fun getTooltip(): String = GitIntegrationBundle.message("clone.tab.tooltip")

    override fun createMainComponent(project: Project, modalityState: ModalityState): VcsCloneDialogExtensionComponent =
        BitbucketCloneComponent(project, modalityState)

    private companion object {
        val ICON: Icon by lazy { IconLoader.getIcon("/icons/bitbrains/pullRequests.svg", BitbucketCloneExtension::class.java) }
    }
}

/**
 * The tab's content: the account chooser (shown with more than one account), the filter, the repositories grouped by
 * workspace, the protocol and the folder. Cloning runs through the IDE's git clone, which asks for HTTPS credentials
 * itself when Bitbucket wants them; the URL it is given never holds any.
 */
internal class BitbucketCloneComponent(private val project: Project, modality: ModalityState) : VcsCloneDialogExtensionComponent() {
    private val cs = GitHostingScope.getInstance().childOf(this, modality)

    private val vm = CloneViewModel(
        scope = cs,
        accounts = service<AccountRegistry>().accounts,
        readPage = { account, after -> service<RepositoryService>().accessibleRepositoriesPage(account, after) },
        initialProtocol = CloneUrls.suggested(openBitbucketRemoteUrls(), rememberedProtocol(), service<AccountRegistry>().accounts.value),
        defaultParent = GitRememberedInputs.getInstance().cloneParentDir?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home").orEmpty(),
        addSshHost = { account, host -> service<AccountManagement>().addSshHost(account, host) },
    )

    private val accountChooser = ComboBox<BitbucketAccount>().apply {
        renderer = object : ColoredListCellRenderer<BitbucketAccount>() {
            override fun customizeCellRenderer(list: JList<out BitbucketAccount>, value: BitbucketAccount?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value != null) append(inlineLabelText(accountTitle(value)))
            }
        }
        addActionListener { if (!updatingAccounts) (selectedItem as? BitbucketAccount)?.let { vm.selectAccount(it.id) } }
    }
    private val accountRow = JPanel(HorizontalLayout(GAP)).apply {
        isOpaque = false
        add(JBLabel(GitIntegrationBundle.message("clone.account")))
        add(accountChooser)
    }
    private val search = SearchTextField(false).apply {
        textEditor.emptyText.text = GitIntegrationBundle.message("clone.filter.placeholder")
        addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = vm.setFilter(text)
        })
    }
    /** Kept here: the list wraps the renderer it is given, so it cannot be had back from the list. */
    private val rowRenderer = RepositoryRenderer()
    private val list = JBList<Repository>().apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = rowRenderer
        addListSelectionListener { if (!it.valueIsAdjusting && !updatingList) vm.select(selectedValue) }
    }
    private val note = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val https = JBRadioButton(GitIntegrationBundle.message("clone.protocol.https"))
    private val ssh = JBRadioButton(GitIntegrationBundle.message("clone.protocol.ssh"))
    /**
     * The ssh host in use when the user named it, then a text with the whole host and a link for each ssh host the
     * server offers and the user has not accepted.
     */
    private val sshOffers = JPanel(VerticalLayout(GAP)).apply {
        isOpaque = false
        isVisible = false
    }
    private val directory = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle(GitIntegrationBundle.message("clone.directory.title")))
        textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!updatingDirectory) vm.setDirectory(text)
            }
        })
    }

    /** True while the list's rows are being replaced, so the selection it loses meanwhile is not taken as the user's. */
    private var updatingList = false
    private var updatingDirectory = false
    private var updatingAccounts = false

    private val view: JComponent = build()

    init {
        ButtonGroup().apply {
            add(https)
            add(ssh)
        }
        https.addActionListener { vm.setProtocol(CloneProtocol.HTTPS) }
        ssh.addActionListener { vm.setProtocol(CloneProtocol.SSH) }
        bindAll()
    }

    private fun build(): JComponent {
        val refresh = object : DumbAwareAction(GitIntegrationBundle.message("clone.refresh"), GitIntegrationBundle.message("clone.refresh.description"), AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = vm.refresh()
        }
        val refreshButton = ActionButton(refresh, refresh.templatePresentation.clone(), ActionPlaces.UNKNOWN, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE).apply { isFocusable = true }
        val top = JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            add(accountRow)
            add(JPanel(BorderLayout(JBUI.scale(GAP), 0)).apply {
                isOpaque = false
                add(search, BorderLayout.CENTER)
                add(refreshButton, BorderLayout.EAST)
            })
        }
        val protocolRow = JPanel(HorizontalLayout(GAP)).apply {
            isOpaque = false
            add(JBLabel(GitIntegrationBundle.message("clone.protocol")))
            add(https)
            add(ssh)
        }
        val directoryRow = JPanel(BorderLayout(JBUI.scale(GAP), 0)).apply {
            isOpaque = false
            add(JBLabel(GitIntegrationBundle.message("clone.directory")), BorderLayout.WEST)
            add(directory, BorderLayout.CENTER)
        }
        val bottom = JPanel(VerticalLayout(GAP)).apply {
            isOpaque = false
            add(note)
            // Above the choice, so what the user clicks stays where it is when the offers appear.
            add(sshOffers)
            add(protocolRow)
            add(directoryRow)
        }
        return JPanel(BorderLayout(0, JBUI.scale(GAP))).apply {
            border = JBUI.Borders.empty(GAP)
            add(top, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(list), BorderLayout.CENTER)
            add(bottom, BorderLayout.SOUTH)
        }
    }

    private fun bindAll() {
        cs.bind(combine(vm.accounts, vm.account, ::Pair)) { (accounts, current) ->
            updatingAccounts = true
            try {
                accountChooser.removeAllItems()
                accounts.forEach(accountChooser::addItem)
                accountChooser.selectedItem = current
            } finally {
                updatingAccounts = false
            }
            accountRow.isVisible = accounts.size > 1
            search.textEditor.emptyText.text =
                GitIntegrationBundle.message(ShareOwners.key("clone.filter.placeholder", current?.server ?: ServerAddress.Cloud))
        }
        cs.bind(vm.groups) { groups -> showRows(groups) }
        cs.bind(vm.listing) { listing -> showListing(listing) }
        cs.bind(vm.protocol) { protocol ->
            https.isSelected = protocol == CloneProtocol.HTTPS
            ssh.isSelected = protocol == CloneProtocol.SSH
        }
        cs.bind(vm.directory) { text ->
            if (directory.text != text) {
                updatingDirectory = true
                try {
                    directory.text = text
                } finally {
                    updatingDirectory = false
                }
            }
        }
        cs.bind(vm.selected) { dialogStateListener.onListItemChanged() }
        cs.bind(vm.cloneUrl) { url -> dialogStateListener.onOkActionEnabled(url != null) }
        cs.bind(combine(vm.sshHostInUse, vm.sshOffers, ::Pair)) { (inUse, offers) -> showSshHosts(inUse, offers) }
    }

    private fun showSshHosts(inUse: SshHost?, offers: List<SshHostOffer>) {
        sshOffers.removeAll()
        if (inUse != null) sshOffers.add(WrappedText(GitIntegrationBundle.message("ssh.host.in.use", inUse.text)))
        for (offer in offers) {
            val text = GitIntegrationBundle.message("clone.ssh.offer", offer.host.text)
            sshOffers.add(WrappedText(text))
            sshOffers.add(
                ActionLink(GitIntegrationBundle.message("ssh.host.use", offer.host.shortText)) { vm.accept(offer) }.apply {
                    toolTipText = GitIntegrationBundle.message("ssh.host.use", offer.host.text)
                },
            )
        }
        sshOffers.isVisible = inUse != null || offers.isNotEmpty()
        view.revalidate()
        view.repaint()
    }

    /**
     * Replaces the rows, keeping the chosen repository selected and the first visible row where it was on screen. Rows
     * only ever arrive after those shown, so this keeps the view still; the anchor covers a refresh or a filter too.
     */
    private fun showRows(groups: List<RepositoryGroup>) {
        val rows = groups.flatMap { it.repositories }
        val chosen = vm.selected.value?.ref ?: list.selectedValue?.ref
        val viewport = list.parent as? JViewport
        val firstVisible = list.firstVisibleIndex
        val anchor = if (firstVisible >= 0 && firstVisible < list.model.size) list.model.getElementAt(firstVisible).ref else null
        val offset = list.getCellBounds(firstVisible, firstVisible)?.let { it.y - (viewport?.viewPosition?.y ?: 0) } ?: 0
        updatingList = true
        try {
            rowRenderer.groupStarts = groups.mapNotNull { it.repositories.firstOrNull()?.ref }.toSet()
            list.setListData(rows.toTypedArray())
            val index = rows.indexOfFirst { it.ref == chosen }
            if (index >= 0) list.selectedIndex = index
            val anchorIndex = rows.indexOfFirst { it.ref == anchor }
            val bounds = if (anchorIndex >= 0) list.getCellBounds(anchorIndex, anchorIndex) else null
            if (viewport != null && bounds != null) {
                list.validate()
                viewport.viewPosition = Point(viewport.viewPosition.x, (bounds.y - offset).coerceAtLeast(0))
            }
        } finally {
            updatingList = false
        }
    }

    private fun showListing(listing: RepositoryListing) {
        val empty = list.emptyText
        empty.clear()
        note.isVisible = false
        when (listing) {
            RepositoryListing.NoAccount -> {
                empty.appendLine(GitIntegrationBundle.message("clone.no.account"))
                empty.appendLine(GitIntegrationBundle.message("clone.sign.in"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    BitbucketSignIn.signIn(project, view)
                }
            }
            is RepositoryListing.NeedsSignIn -> {
                empty.appendLine(GitIntegrationBundle.message("clone.needs.sign.in"))
                empty.appendLine(GitIntegrationBundle.message("clone.sign.in.again"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    BitbucketSignIn.reauthenticate(project, listing.account, view)
                }
            }
            is RepositoryListing.Shown -> {
                val error = listing.error
                when {
                    error != null && listing.repositories.isEmpty() -> {
                        empty.appendLine(error.message, SimpleTextAttributes.ERROR_ATTRIBUTES, null)
                        empty.appendLine(GitIntegrationBundle.message("clone.retry"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { vm.refresh() }
                    }
                    listing.loading && listing.repositories.isEmpty() -> empty.appendLine(GitIntegrationBundle.message("clone.loading"))
                    listing.repositories.isEmpty() -> empty.appendLine(GitIntegrationBundle.message("clone.none"))
                    else -> empty.appendLine(GitIntegrationBundle.message("clone.no.match"))
                }
                val noteText = when {
                    error != null && listing.repositories.isNotEmpty() -> GitIntegrationBundle.message("clone.partly.failed", error.message)
                    listing.loading && listing.repositories.isNotEmpty() -> GitIntegrationBundle.message("clone.loading.more", listing.repositories.size)
                    listing.truncated -> GitIntegrationBundle.message("clone.truncated", listing.repositories.size)
                    else -> null
                }
                note.text = noteText.orEmpty()
                note.toolTipText = noteText
                note.foreground = if (error != null) UIUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
                note.isVisible = noteText != null
            }
        }
        list.repaint()
    }

    override fun getView(): JComponent = view

    override fun getPreferredFocusedComponent(): JComponent = search.textEditor

    override fun onComponentSelected() {
        dialogStateListener.onOkActionNameChanged(GitIntegrationBundle.message("clone.button"))
        dialogStateListener.onOkActionEnabled(vm.cloneUrl.value != null)
    }

    override fun doValidateAll(): List<ValidationInfo> = buildList {
        if (vm.selected.value == null) add(ValidationInfo(GitIntegrationBundle.message("clone.choose.repository"), list).withOKEnabled())
        val offer = vm.sshOffers.value.firstOrNull()
        if (offer != null && vm.cloneUrl.value == null) add(ValidationInfo(GitIntegrationBundle.message("clone.ssh.not.accepted", offer.host.text), ssh))
        CloneDvcsValidationUtils.checkDirectory(directory.text, directory as JComponent)?.let(::add)
    }

    override fun doClone(checkoutListener: CheckoutProvider.Listener) {
        val url = vm.cloneUrl.value ?: return
        if (!CloneUrls.isSafeForGit(url)) return cannotClone(GitIntegrationBundle.message("git.address.refused"))
        val target = try {
            Path.of(directory.text.trim()).toAbsolutePath()
        } catch (_: InvalidPathException) {
            return cannotClone(GitIntegrationBundle.message("clone.folder.invalid", directory.text.trim()))
        }
        val parent = target.parent ?: return cannotClone(GitIntegrationBundle.message("clone.folder.invalid", target.toString()))
        val name = target.fileName?.toString() ?: return cannotClone(GitIntegrationBundle.message("clone.folder.invalid", target.toString()))
        CloneDvcsValidationUtils.createDestination(parent.toString())?.let { problem -> return cannotClone(problem.message) }
        val parentFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(parent)
            ?: return cannotClone(GitIntegrationBundle.message("clone.folder.not.created", parent.toString()))
        GitRememberedInputs.getInstance().cloneParentDir = parent.toString()
        PropertiesComponent.getInstance().setValue(PROTOCOL_KEY, vm.protocol.value.name)
        GitCheckoutProvider.clone(project, Git.getInstance(), checkoutListener, parentFile, url, name, parent.toString())
    }

    /** Says why nothing was cloned: the clone dialog has already closed, so in a notification. */
    private fun cannotClone(reason: String) {
        GitNotifications.show(project, GitIntegrationBundle.message("clone.failed.folder", reason), NotificationType.ERROR)
    }

    /** Repository rows: the name, and the workspace's heading above the first repository of each workspace. */
    private class RepositoryRenderer : ListCellRendererWithHeading() {
        var groupStarts: Set<RepoRef> = emptySet()

        override fun heading(value: Repository, index: Int): String? = value.ref.workspace.takeIf { value.ref in groupStarts }

        override fun customize(row: ColoredListCellRenderer<Repository>, value: Repository) {
            row.icon = if (value.isPrivate) AllIcons.Nodes.Padlock else null
            row.append(inlineLabelText(value.name))
            if (!value.name.equals(value.ref.slug, ignoreCase = true)) row.append("  " + value.ref.slug, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            row.toolTipText = value.ref.fullName
        }
    }

    /** A list renderer that can put a heading above a row. */
    private abstract class ListCellRendererWithHeading : javax.swing.ListCellRenderer<Repository> {
        private val row = object : ColoredListCellRenderer<Repository>() {
            override fun customizeCellRenderer(list: JList<out Repository>, value: Repository?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value != null) customize(this, value)
            }
        }
        private val separator = JBLabel().apply {
            font = JBUI.Fonts.smallFont().asBold()
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.empty(6, 4, 2, 4)
        }
        private val panel = JPanel(BorderLayout())

        abstract fun heading(value: Repository, index: Int): String?

        abstract fun customize(row: ColoredListCellRenderer<Repository>, value: Repository)

        override fun getListCellRendererComponent(list: JList<out Repository>, value: Repository?, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
            val rendered = row.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
            val heading = value?.let { heading(it, index) } ?: return rendered
            separator.text = inlineLabelText(heading)
            panel.removeAll()
            panel.background = list.background
            panel.add(separator, BorderLayout.NORTH)
            panel.add(rendered, BorderLayout.CENTER)
            panel.toolTipText = (rendered as? JComponent)?.toolTipText
            return panel
        }
    }

    private companion object {
        const val GAP = 6
        const val PROTOCOL_KEY = "BitBrains.Clone.Protocol"

        fun rememberedProtocol(): CloneProtocol? =
            PropertiesComponent.getInstance().getValue(PROTOCOL_KEY)?.let { name -> CloneProtocol.entries.firstOrNull { it.name == name } }

        /** The remote URLs of the git repositories of every open project. */
        fun openBitbucketRemoteUrls(): List<String> = ProjectManager.getInstance().openProjects
            .filterNot { it.isDisposed }
            .flatMap { GitRepositoryManager.getInstance(it).repositories }
            .flatMap { repository -> repository.remotes.flatMap { it.urls } }

        fun accountTitle(account: BitbucketAccount): String = AccountTitles.of(
            account,
            account.user.nickname?.takeIf { it.isNotBlank() && it != account.user.displayName }
                ?.let { GitIntegrationBundle.message("clone.account.title", account.user.displayName, it) }
                ?: account.user.displayName,
        )
    }
}
