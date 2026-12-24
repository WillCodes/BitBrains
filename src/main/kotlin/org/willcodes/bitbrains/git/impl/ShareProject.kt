package org.willcodes.bitbrains.git.impl

import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.plus
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.core.account.AccountManagement
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.DefaultAccountSetting
import org.willcodes.bitbrains.core.account.OptionalScope
import org.willcodes.bitbrains.core.account.canUse
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.Workspace
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.git.GitIntegrationBundle
import org.willcodes.bitbrains.ui.account.BitbucketSignIn
import org.willcodes.bitbrains.ui.comment.SafeLinks
import org.willcodes.bitbrains.ui.text.inlineLabelText
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import java.awt.event.HierarchyEvent
import javax.swing.event.DocumentEvent

/** "Share Project on Bitbucket": asks in one dialog, whose Share button is the only confirmation. */
internal class ShareProjectAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = FeatureSwitch.SHARE_PROJECT.isOn && project != null && !project.isDefault && project.guessProjectDir() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        if (!FeatureSwitch.SHARE_PROJECT.isOn) return
        val project = e.project ?: return
        ShareProjectService.getInstance(project).showDialog()
    }
}

/**
 * Shares a project on Bitbucket: the dialog creates the repository, then the remote is added and the branch pushed
 * under a background progress, and a notification says how it ended. A project service.
 */
@Service(Service.Level.PROJECT)
internal class ShareProjectService(private val project: Project, private val scope: CoroutineScope) {
    /** Opens the share dialog for the project's folder. On the UI thread. */
    fun showDialog() {
        val folder = project.guessProjectDir() ?: return
        val git = Git4IdeaShareGit(project, folder)
        val remoteUrls = GitRepositoryManager.getInstance(project).repositories.flatMap { r -> r.remotes.flatMap { it.urls } }
        val dialog = ShareProjectDialog(project, folder) { dialogScope ->
            ShareViewModel(
                scope = dialogScope,
                work = scope,
                accounts = service<AccountRegistry>().accounts,
                service = service<RepositoryService>(),
                git = git,
                projectName = project.name,
                initialProtocol = CloneUrls.suggested(remoteUrls, null, service<AccountRegistry>().accounts.value),
                preferredAccount = project.service<DefaultAccountSetting>().defaultAccount.value,
                onCreated = { created, request -> publish(git, created, request, SharedRemote()) { flow -> flow.publish(created, request) } },
                onRefusedAfterClose = { error -> GitNotifications.show(project, GitIntegrationBundle.message("share.refused.after.close", error.message), NotificationType.ERROR) },
                onCreatedAfterCancel = { created, request -> report(git, ShareOutcome.CancelledAfterCreating(created, request.remoteName), request, SharedRemote()) },
            )
        }
        dialog.show()
    }

    /** Runs [step] of sharing [created] under a background progress, then reports how it ended. */
    private fun publish(git: ShareGit, created: Repository, request: ShareRequest, shared: SharedRemote, step: suspend (ShareFlow) -> ShareOutcome) {
        scope.launch {
            val outcome = withBackgroundProgress(project, GitIntegrationBundle.message("share.progress", created.ref.fullName), true) {
                step(ShareFlow(service<RepositoryService>(), git, sshHosts = { service<AccountRegistry>().find(it)?.sshHosts }, shared = shared))
            }
            report(git, outcome, request, shared)
        }
    }

    private fun report(git: ShareGit, outcome: ShareOutcome, request: ShareRequest, shared: SharedRemote) {
        val created = outcome.repository
        val retry = when (outcome) {
            is ShareOutcome.RemoteFailed, is ShareOutcome.InitFailed, is ShareOutcome.AccountNotListed, is ShareOutcome.CancelledAfterCreating -> GitNotifications.Offer(GitIntegrationBundle.message("share.retry.remote")) { publish(git, created, request, shared) { it.publish(created, request) } }
            is ShareOutcome.PushFailed -> GitNotifications.Offer(GitIntegrationBundle.message("share.retry.push")) { publish(git, created, request, shared) { it.pushBranch(created, request, expected = outcome.branch) } }
            is ShareOutcome.SshHostChanged -> GitNotifications.Offer(GitIntegrationBundle.message("share.retry.push")) { publish(git, created, request, shared) { it.pushBranch(created, request) } }
            else -> null
        }
        val open = SafeLinks.httpUrl(created.webUrl)?.let { url -> GitNotifications.Offer(GitIntegrationBundle.message("share.open")) { BrowserUtil.browse(url) } }
        val hosts = ShareOffers.sshHosts(outcome, request, { account, host -> service<AccountManagement>().addSshHost(account, host) }) { step ->
            publish(git, created, request, shared, step)
        }
        val offers = hosts + listOfNotNull(retry, open)
        val type = when (outcome) {
            is ShareOutcome.Pushed, is ShareOutcome.NothingToPush -> NotificationType.INFORMATION
            is ShareOutcome.DetachedHead, is ShareOutcome.AccountNotListed, is ShareOutcome.SshHostNotAccepted, is ShareOutcome.SshHostChanged, is ShareOutcome.CancelledAfterCreating, is ShareOutcome.BranchChanged, is ShareOutcome.RemoteChanged -> NotificationType.WARNING
            is ShareOutcome.NotPrivate, is ShareOutcome.RootChanged, is ShareOutcome.InitFailed, is ShareOutcome.RemoteFailed, is ShareOutcome.PushFailed -> NotificationType.ERROR
        }
        GitNotifications.show(project, ShareReports.text(outcome, request, shared.sshHost), type, offers)
    }

    companion object {
        fun getInstance(project: Project): ShareProjectService = project.service()
    }
}

/** Whether [account] cannot share until the user signs in: there is none, or its token is refused or lacks the scope. */
internal fun needsSignIn(account: BitbucketAccount?): Boolean =
    account == null || account.status == AccountStatus.NEEDS_SIGN_IN || !account.canUse(OptionalScope.SHARE_PROJECT)

/**
 * The share dialog: account (with more than one), workspace or project, name, private (on by default) and description
 * (both only where the server takes them), remote name and protocol. Its Share button creates the repository and
 * closes the dialog once Bitbucket has it; a refusal (name taken, no permission, a git failure) is shown in the
 * dialog, which stays open with everything entered. What takes more than a few words to say is shown whole, in as many
 * lines as it needs, near the top; the dialog's error line then only says that something is wrong.
 *
 * What stands in the way follows the form while it is edited: a problem goes once it is solved, and Share is enabled
 * whenever none is left. A refusal goes with the next edit of what it is about, and Share may be pressed again.
 */
internal class ShareProjectDialog(
    private val project: Project,
    private val folder: VirtualFile,
    /** Signs in to an account, or in again to the one given, over the component. */
    private val signIn: (AccountId?, JComponent?) -> Unit = { account, parent ->
        if (account != null) BitbucketSignIn.reauthenticate(project, account, parent) else BitbucketSignIn.signIn(project, parent)
    },
    viewModel: (CoroutineScope) -> ShareViewModel,
) : DialogWrapper(project) {
    private val lifetime = Disposer.newDisposable(disposable, "BitBrains share dialog")
    /** The form's work: no modality, as it never touches Swing itself. */
    private val cs = GitHostingScope.getInstance().childOf(lifetime)
    private val vm = viewModel(cs)
    private var bound = false

    /** Share was pressed before everything it needs was read; the form says so until it was. */
    private var waiting = false

    /** The repository is being created and the form cannot be edited; [focused] is the field that had the focus. */
    private var creating = false
    private var focused: JComponent? = null

    private var updatingAccounts = false
    private var accountRow: Row? = null
    private var visibilityRows: List<Row> = emptyList()
    private val workspaceLabel = JBLabel()
    private var updatingWorkspaces = false

    private val accountChooser = ComboBox<BitbucketAccount>().apply {
        renderer = object : ColoredListCellRenderer<BitbucketAccount>() {
            override fun customizeCellRenderer(list: JList<out BitbucketAccount>, value: BitbucketAccount?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value != null) append(inlineLabelText(AccountTitles.of(value, value.user.displayName)))
            }
        }
        addActionListener { if (!updatingAccounts) (selectedItem as? BitbucketAccount)?.let { vm.selectAccount(it.id) } }
    }
    private val workspaceChooser = ComboBox<Workspace>().apply {
        renderer = object : ColoredListCellRenderer<Workspace>() {
            override fun customizeCellRenderer(list: JList<out Workspace>, value: Workspace?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value == null) return
                append(inlineLabelText(value.name.ifBlank { value.slug }))
                if (value.name != value.slug) append("  " + value.slug, com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        addActionListener { if (!updatingWorkspaces) (selectedItem as? Workspace)?.let { vm.selectWorkspace(it.slug) } }
    }
    private val nameField = JBTextField(vm.name.value, 30).apply { onChange { vm.setName(text) } }
    private val privateBox = JBCheckBox(GitIntegrationBundle.message("share.private"), true).apply { addActionListener { vm.setPrivate(isSelected) } }
    private val descriptionArea = JBTextArea(3, 30).apply {
        lineWrap = true
        wrapStyleWord = true
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = vm.setDescription(text)
        })
    }
    private val remoteField = JBTextField(vm.remoteName.value, 12).apply { onChange { if (!updatingRemote) vm.setRemoteName(text) } }
    private val https = JBRadioButton(GitIntegrationBundle.message("clone.protocol.https"))
    private val ssh = JBRadioButton(GitIntegrationBundle.message("clone.protocol.ssh"))
    private val targetNote = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val explanation = WrappedText("").apply {
        foreground = UIUtil.getErrorForeground()
        isVisible = false
    }
    private val retryOwners = ActionLink(GitIntegrationBundle.message("share.owners.retry")) { vm.retryWorkspaces() }.apply { isVisible = false }
    private val repositoryNote = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        isVisible = false
    }
    private var updatingRemote = false

    init {
        title = GitIntegrationBundle.message("share.title")
        setOKButtonText(GitIntegrationBundle.message("share.button"))
        ButtonGroup().apply {
            add(https)
            add(ssh)
        }
        https.addActionListener { vm.setProtocol(CloneProtocol.HTTPS) }
        ssh.addActionListener { vm.setProtocol(CloneProtocol.SSH) }
        init()
        // Cancel, Esc and closing the window all dispose the dialog: a share still running is cancelled with it.
        Disposer.register(lifetime) { vm.cancel() }
    }

    private fun JBTextField.onChange(change: JBTextField.() -> Unit) {
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = change()
        })
    }

    // Public so the dialog's content can be had without its window.
    public override fun createCenterPanel(): JComponent = panel {
        accountRow = row(GitIntegrationBundle.message("share.account")) { cell(accountChooser).align(AlignX.FILL) }.visible(vm.accounts.value.size > 1)
        row {
            cell(explanation).align(AlignX.FILL + AlignY.TOP).resizableColumn()
            cell(retryOwners).align(AlignY.TOP)
        }
        workspaceLabel.text = workspaceLabelText()
        row(workspaceLabel) { cell(workspaceChooser).align(AlignX.FILL) }
        row(GitIntegrationBundle.message("share.name")) { cell(nameField).align(AlignX.FILL).focused() }
        row("") { cell(targetNote) }
        visibilityRows = listOf(
            row("") { cell(privateBox) },
            row(GitIntegrationBundle.message("share.description")) { cell(JBScrollPane(descriptionArea)).align(AlignX.FILL) },
        ).onEach { it.visible(vm.asksVisibility.value) }
        row(GitIntegrationBundle.message("share.remote")) { cell(remoteField) }
        // The radio buttons sit in a plain panel: their group is the ButtonGroup made in init, not one of the DSL's.
        row(GitIntegrationBundle.message("share.protocol")) {
            cell(JPanel(HorizontalLayout(PROTOCOL_GAP)).apply {
                isOpaque = false
                add(https)
                add(ssh)
            })
        }
        row { cell(repositoryNote) }
    }.apply {
        border = JBUI.Borders.empty()
        // Rendering starts once the dialog shows, in the dialog's own modality, so the UI thread reaches it.
        addHierarchyListener { event ->
            if (!bound && event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) {
                bound = true
                bindAll(CoroutineScope(cs.coroutineContext + ModalityState.stateForComponent(this).asContextElement()))
            }
        }
    }

    private fun workspaceLabelText(): String = ownerText("share.workspace")

    /**
     * The text [key] for the chosen account's server, which may hold repositories in projects rather than workspaces.
     */
    private fun ownerText(key: String, vararg params: Any): String =
        GitIntegrationBundle.message(ShareOwners.key(key, vm.account.value?.server ?: ServerAddress.Cloud), *params)

    /** Follows the view model, writing into the form in [ui], whose dispatcher context must reach the dialog. */
    internal fun bindAll(ui: CoroutineScope) {
        ui.bind(vm.asksVisibility) { asks ->
            visibilityRows.forEach { it.visible(asks) }
            workspaceLabel.text = workspaceLabelText()
        }
        ui.bind(combine(vm.accounts, vm.account, ::Pair)) { (accounts, current) ->
            updatingAccounts = true
            try {
                accountChooser.removeAllItems()
                accounts.forEach(accountChooser::addItem)
                accountChooser.selectedItem = current
            } finally {
                updatingAccounts = false
            }
            accountRow?.visible(accounts.size > 1)
        }
        ui.bind(combine(vm.workspaces, vm.workspace, ::Pair)) { (choices, current) ->
            updatingWorkspaces = true
            try {
                workspaceChooser.removeAllItems()
                (choices as? WorkspaceChoices.Loaded)?.workspaces?.forEach(workspaceChooser::addItem)
                workspaceChooser.selectedItem = (choices as? WorkspaceChoices.Loaded)?.workspaces?.firstOrNull { it.slug == current }
            } finally {
                updatingWorkspaces = false
            }
            workspaceChooser.isEnabled = choices is WorkspaceChoices.Loaded && !creating
        }
        ui.bind(vm.target) { ref ->
            targetNote.text = ref?.let { GitIntegrationBundle.message("share.target", it.fullName) }.orEmpty()
            targetNote.toolTipText = targetNote.text.takeIf { it.isNotEmpty() }
        }
        ui.bind(vm.repository) { repository ->
            val text = when (repository) {
                FolderRepository.Checking -> null
                FolderRepository.None -> GitIntegrationBundle.message("share.init.note", folder.presentableUrl)
                is FolderRepository.At -> if (repository.isFolder) null else GitIntegrationBundle.message("share.root.note", repository.root.toString())
            }
            repositoryNote.text = text.orEmpty()
            repositoryNote.toolTipText = text
            repositoryNote.isVisible = text != null
        }
        ui.bind(vm.remoteName) { name ->
            if (remoteField.text != name) {
                updatingRemote = true
                try {
                    remoteField.text = name
                } finally {
                    updatingRemote = false
                }
            }
        }
        ui.bind(vm.account) { account ->
            if (::signInAction.isInitialized) getButton(signInAction)?.isVisible = needsSignIn(account)
        }
        ui.bind(vm.protocol) { protocol ->
            https.isSelected = protocol == CloneProtocol.HTTPS
            ssh.isSelected = protocol == CloneProtocol.SSH
        }
        // Every flow the shown problems are read from, so none stays shown once it is solved.
        ui.bind(combine(vm.shareState, combine(vm.problems, vm.workspaces, vm.remoteName, ::Triple), vm.workspace, vm.repository, vm.target) { state, _, _, _, _ -> state }) { state ->
            if (state is ShareState.Created) {
                if (!isDisposed) close(OK_EXIT_CODE)
            } else {
                holdForm(state is ShareState.Creating)
                showProblems()
            }
        }
    }

    /**
     * Keeps the form as it was sent while the repository is being created, so that a refusal is about what the form
     * holds; afterwards it can be edited again, with the focus where it was.
     */
    private fun holdForm(hold: Boolean) {
        if (creating == hold) return
        creating = hold
        val fields = listOf(accountChooser, nameField, privateBox, descriptionArea, remoteField, https, ssh)
        if (hold) focused = (fields + workspaceChooser).firstOrNull { it.isFocusOwner }
        fields.forEach { it.isEnabled = !hold }
        workspaceChooser.isEnabled = !hold && vm.workspaces.value is WorkspaceChoices.Loaded
        if (::signInAction.isInitialized) signInAction.isEnabled = !hold
        if (!hold) focused?.requestFocusInWindow()
    }

    /** Shows what stands in the way of sharing now, in place of what was shown, and enables Share to match. */
    private fun showProblems() {
        val found = doValidateAll()
        val problem = vm.problems.value.firstOrNull()
        // "Try Again" reads the workspaces, which helps only when that is what stands in the way.
        retryOwners.isVisible = vm.workspaces.value is WorkspaceChoices.Failed && (problem == null || problem == ShareFormProblem.NO_WORKSPACE)
        explain(explanationText())
        setErrorInfoAll(found)
        isOKActionEnabled = vm.shareState.value !is ShareState.Creating && found.all { it.okEnabled }
    }

    /** Shows [text] whole, or nothing when it is null; the dialog grows when it is not high enough, and never shrinks. */
    private fun explain(text: String?) {
        if (explanation.text == text.orEmpty() && explanation.isVisible == (text != null)) return
        explanation.text = text.orEmpty()
        explanation.isVisible = text != null
        if (!isShowing) return
        // Its width is known only once laid out, and the lines it needs follow from that.
        validate()
        explanation.invalidate()
        val needed = preferredSize.height
        if (needed > size.height) setSize(size.width, needed)
    }

    /** The whole text of what stands in the way now, when it is too long for the dialog's error line; null otherwise. */
    private fun explanationText(): String? {
        val state = vm.shareState.value
        val problem = vm.problems.value.firstOrNull()
        val unread = vm.workspaces.value as? WorkspaceChoices.Failed
        return when {
            state is ShareState.Creating -> null
            problem == ShareFormProblem.NO_SCOPE -> OptionalScope.SHARE_PROJECT.unavailableMessage()
            unread != null -> unread.error.message
            problem == ShareFormProblem.DETACHED_HEAD -> GitIntegrationBundle.message("share.problem.detached")
            problem == null && state is ShareState.Refused && componentFor(state.problem) == null -> state.error.message
            else -> null
        }
    }

    /** The field a refusal is about, which then shows it; null when it is about none, and [explanation] shows it. */
    private fun componentFor(problem: ShareProblem): JComponent? = when (problem) {
        ShareProblem.INVALID_NAME, ShareProblem.NAME_TAKEN -> nameField
        ShareProblem.REMOTE_TAKEN -> remoteField
        ShareProblem.NO_PERMISSION, ShareProblem.DETACHED_HEAD, ShareProblem.INIT_FAILED, ShareProblem.FAILED -> null
    }

    // Public so what the dialog says can be had without its window.
    public override fun doValidateAll(): List<ValidationInfo> {
        if (vm.shareState.value is ShareState.Creating) return emptyList()
        val problems = vm.problems.value
        if (problems.isEmpty()) {
            // What refused it may be gone by now, so sharing can be tried again with the form as it is.
            (vm.shareState.value as? ShareState.Refused)?.let { refused ->
                val field = componentFor(refused.problem)
                val text = if (field != null) refused.error.message else GitIntegrationBundle.message("share.error.refused")
                return listOf(ValidationInfo(text, field).withOKEnabled())
            }
            if (waiting && vm.request() == null) return listOf(ValidationInfo(GitIntegrationBundle.message("share.wait")).asWarning().withOKEnabled())
        }
        return problems.take(1).map { problem ->
            when (problem) {
                ShareFormProblem.NO_ACCOUNT -> ValidationInfo(GitIntegrationBundle.message("share.problem.no.account"))
                ShareFormProblem.NEEDS_SIGN_IN -> ValidationInfo(GitIntegrationBundle.message("share.problem.needs.sign.in"), accountChooser.takeIf { vm.accounts.value.size > 1 })
                ShareFormProblem.NO_SCOPE -> ValidationInfo(GitIntegrationBundle.message("share.error.scope"))
                ShareFormProblem.NO_WORKSPACE ->
                    // There is nothing to choose from while they could not be read; why is said above, beside "Try Again".
                    if (vm.workspaces.value is WorkspaceChoices.Failed) ValidationInfo(ownerText("share.error.owners"))
                    else ValidationInfo(ownerText("share.problem.no.workspace"), workspaceChooser)
                ShareFormProblem.INVALID_NAME -> ValidationInfo(GitIntegrationBundle.message("share.problem.name.invalid"), nameField)
                ShareFormProblem.NAME_TAKEN -> ValidationInfo(ownerText("share.problem.name.taken", vm.target.value?.fullName.orEmpty()), nameField)
                ShareFormProblem.INVALID_REMOTE -> ValidationInfo(GitIntegrationBundle.message("share.problem.remote.invalid", remoteField.text), remoteField)
                ShareFormProblem.REMOTE_TAKEN -> ValidationInfo(GitIntegrationBundle.message("share.problem.remote.taken", remoteField.text), remoteField)
                ShareFormProblem.DETACHED_HEAD -> ValidationInfo(GitIntegrationBundle.message("share.error.detached"))
            }
        }
    }

    /**
     * The sign-in action the buttons were built from. Set by [createLeftSideActions], which the dialog calls while it
     * is being built, so it is never read from a field not yet initialised; lateinit keeps it from being reset after.
     */
    private lateinit var signInAction: javax.swing.Action

    /** Signs in, or in again for the chosen account; shown only while [needsSignIn] holds for it. */
    override fun createLeftSideActions(): Array<javax.swing.Action> = arrayOf<javax.swing.Action>(
        object : DialogWrapperAction(GitIntegrationBundle.message("share.sign.in")) {
            override fun doAction(e: java.awt.event.ActionEvent?) {
                signIn(vm.account.value?.takeIf(::needsSignIn)?.id, contentPanel)
                // The new token may read what the old one could not, and the account is still the same one.
                if (vm.workspaces.value is WorkspaceChoices.Failed) vm.retryWorkspaces()
            }
        }.also { signInAction = it },
    )

    /**
     * The dialog's buttons as actions: sign in, then Share and Cancel. The sign-in action is the one the buttons were
     * built from; it is made here only when the dialog never built its buttons, as when it is not shown.
     */
    internal fun buttonActions(): List<javax.swing.Action> {
        if (!::signInAction.isInitialized) createLeftSideActions()
        return listOf(signInAction, okAction, cancelAction)
    }

    /** Starts sharing; the dialog closes by itself once the repository exists on Bitbucket. */
    override fun doOKAction() {
        if (!isOKActionEnabled) return
        if (vm.problems.value.isNotEmpty()) return
        if (vm.request() == null) {
            // Still reading the workspaces or the folder's repository: say so rather than doing nothing.
            waiting = true
            showProblems()
            return
        }
        waiting = false
        vm.share()
    }

    private companion object {
        const val PROTOCOL_GAP = 6
    }
}
