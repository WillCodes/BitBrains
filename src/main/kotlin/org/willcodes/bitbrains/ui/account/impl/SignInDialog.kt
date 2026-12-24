package org.willcodes.bitbrains.ui.account.impl

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.ui.account.UiAccountBundle
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.datatransfer.StringSelection
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.event.DocumentEvent

/**
 * Asks which Bitbucket to sign in to and for its token: Bitbucket Cloud with an Atlassian API token (stating the
 * scopes it needs), or a Bitbucket Data Center server by its address with an HTTP access token (stating where to
 * create it and the permissions it needs); without a choice of server only Cloud's part is there. The address is checked as it is typed; an http address needs an explicit
 * tick. Checks off the UI thread with visible progress, shows why a token was refused next to the field concerned,
 * and asks for the user name in the same dialog when the server does not say whose the token is. Closes with OK
 * once the account is added or re-authenticated. Both kinds' fields sit in cards of one size, so switching between
 * them or showing the user name field does not resize the dialog.
 */
internal class SignInDialog(
    project: Project?,
    parent: Component?,
    private val scope: CoroutineScope,
    private val model: SignInViewModel,
) : DialogWrapper(project, parent, false, IdeModalityType.IDE) {
    private val cloudToken = JBPasswordField().apply { columns = 40 }
    private val serverToken = JBPasswordField().apply { columns = 40 }
    private val addressField = JBTextField().apply { columns = 40 }
    // The note fills the width the fields give it and never widens the dialog itself, so a longer or shorter note
    // never resizes it; a note that does not fit is cut off and readable in full on hover.
    private val addressNote = object : JBLabel() {
        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { width = 0 }
    }.apply { putClientProperty("html.disable", true) }
    private val httpConsent = JBCheckBox(UiAccountBundle.message("signin.http.consent"))
    private val userNameField = JBTextField().apply { columns = 30 }
    private val cloudChoice = JBRadioButton(UiAccountBundle.message("signin.server.cloud"))
    private val serverChoice = JBRadioButton(UiAccountBundle.message("signin.server.data.center"))
    private val cards = JPanel(CardLayout())
    private val progress = JBLabel(UiAccountBundle.message("signin.checking"), AnimatedIcon.Default(), JBLabel.LEADING).apply { isVisible = false }

    /** Says that the scopes were copied; as wide while it says nothing. */
    private val copied = object : JBLabel() {
        override fun getPreferredSize(): Dimension = JBLabel(UiAccountBundle.message("signin.scopes.copied")).preferredSize
    }.apply { foreground = UIUtil.getContextHelpForeground() }
    private val copiedShown = Timer(COPIED_SHOWN_MILLIS) { copied.text = "" }.apply { isRepeats = false }
    private var fixedAnchor: JComponent? = null
    private var center: JComponent? = null
    private var collecting = false

    private val kind: ServerKind get() = if (serverChoice.isSelected) ServerKind.DATA_CENTER else ServerKind.CLOUD

    private val currentToken: JBPasswordField get() = if (kind == ServerKind.DATA_CENTER) serverToken else cloudToken

    init {
        title = UiAccountBundle.message(if (model.reauthenticate == null) "signin.title" else "signin.title.reauthenticate")
        setOKButtonText(UiAccountBundle.message("signin.button"))
        (if (model.initialKind == ServerKind.DATA_CENTER) serverChoice else cloudChoice).isSelected = true
        cloudChoice.addActionListener { showCard() }
        serverChoice.addActionListener { showCard() }
        addressField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                showAddressNote()
                model.formChanged(kind, addressField.text)
            }
        })
        httpConsent.isEnabled = false
        userNameField.isEnabled = false
        init()
        showCard()
        showAddressNote()
    }

    override fun createCenterPanel(): JComponent {
        cards.add(cloudCard(), ServerKind.CLOUD.name)
        if (model.choosesServer || model.initialKind == ServerKind.DATA_CENTER) cards.add(serverCard(), ServerKind.DATA_CENTER.name)
        return panel {
            model.reauthenticate?.let { account ->
                // text() renders HTML; the name comes from Bitbucket and is shown as plain text.
                row { text(UiAccountBundle.message("signin.reauthenticate.intro", StringUtil.escapeXmlEntities(account.user.displayName))) }
            }
            if (model.choosesServer) {
                buttonsGroup {
                    row(UiAccountBundle.message("signin.server.label")) {
                        cell(cloudChoice)
                        cell(serverChoice)
                    }
                }
            }
            row { cell(cards).align(AlignX.FILL) }
            row { cell(progress) }
        }.also { center = it }
    }

    /** The dialog's content as built, for inspection without showing the dialog. */
    fun content(): JComponent? = center

    private fun cloudCard(): JComponent = panel {
        row { text(UiAccountBundle.message("signin.intro")) }
        row(UiAccountBundle.message("signin.token.label")) { cell(cloudToken).align(AlignX.FILL) }
        row { browserLink(UiAccountBundle.message("signin.token.link"), ATLASSIAN_TOKEN_PAGE) }
        scopes()
    }

    private fun serverCard(): JComponent = panel {
        val fixed = model.fixedServer
        if (fixed == null) {
            row(UiAccountBundle.message("signin.address.label")) { cell(addressField).align(AlignX.FILL) }
            row("") { cell(addressNote).align(AlignX.FILL) }
        } else {
            row {
                fixedAnchor = label(UiAccountBundle.message("signin.dc.server.fixed", fixed.asString())).component
            }
            row { cell(addressNote).align(AlignX.FILL) }
        }
        row("") { cell(httpConsent) }
        row(UiAccountBundle.message("signin.dc.token.label")) { cell(serverToken).align(AlignX.FILL) }
        row { text(escaped("signin.dc.token.where")) }
        row { text(escaped("signin.dc.token.permissions")) }
        row { text(UiAccountBundle.message("signin.dc.version", SignInViewModel.minimumDataCenterVersion)) }
        // Both rows are always laid out, so nothing below them moves when they apply; they are enabled only then.
        row(UiAccountBundle.message("signin.user.name.label")) {
            cell(userNameField).comment(UiAccountBundle.message("signin.user.name.comment"))
        }
    }

    private fun escaped(key: String): String = StringUtil.escapeXmlEntities(UiAccountBundle.message(key))

    private fun Panel.scopes() {
        group(UiAccountBundle.message("signin.scopes.required")) {
            model.requiredScopes.forEachIndexed { index, scope ->
                row {
                    val name = label(scope)
                    if (index == 0) {
                        name.resizableColumn()
                        // Before the link, which so stays where it is when this shows.
                        cell(copied)
                        cell(ActionLink(UiAccountBundle.message("signin.scopes.copy")) { copyScopes() }).applyToComponent {
                            toolTipText = UiAccountBundle.message("signin.scopes.copy.tooltip")
                        }
                    }
                }
            }
        }
        group(UiAccountBundle.message("signin.scopes.optional")) {
            model.optionalScopes.forEach { optional ->
                row { text(StringUtil.escapeXmlEntities(UiAccountBundle.message("signin.scopes.optional.item", optional.scope, model.purposeOf(optional)))) }
            }
        }
    }

    /** Copies the required scopes, one on each line, and says so beside the link for a moment. */
    private fun copyScopes() {
        CopyPasteManager.getInstance().setContents(StringSelection(model.requiredScopes.joinToString("\n")))
        copied.text = UiAccountBundle.message("signin.scopes.copied")
        copiedShown.restart()
    }

    private fun showCard() {
        (cards.layout as CardLayout).show(cards, kind.name)
        model.formChanged(kind, addressField.text)
    }

    /** Says under the address what is wrong with it, or that http sends the token unencrypted; the tick shows only for http. */
    private fun showAddressNote() {
        val text = model.fixedServer?.asString() ?: addressField.text
        val note = SignInViewModel.addressNote(text)
        val hint = if (model.fixedServer == null) UiAccountBundle.message("signin.address.comment") else ""
        when (note) {
            AddressNote.Empty, is AddressNote.Fine -> setNote(hint, null, UIUtil.getContextHelpForeground())
            is AddressNote.Unencrypted -> setNote(note.warning, AllIcons.General.Warning, UIUtil.getContextHelpForeground())
            is AddressNote.Problem -> setNote(note.message, AllIcons.General.Error, NamedColorUtil.getErrorForeground())
        }
        httpConsent.isEnabled = note is AddressNote.Unencrypted
        if (note !is AddressNote.Unencrypted) httpConsent.isSelected = false
    }

    private fun setNote(text: String, icon: javax.swing.Icon?, color: java.awt.Color) {
        addressNote.text = text
        // A long note may be cut off at the dialog's edge; the whole text stays readable on hover.
        addressNote.toolTipText = text.ifEmpty { null }
        // An empty icon of the same size keeps the line's height the same with or without a marker.
        addressNote.icon = icon ?: EmptyIcon.ICON_16
        addressNote.foreground = color
    }

    override fun getPreferredFocusedComponent(): JComponent = when {
        kind == ServerKind.CLOUD -> cloudToken
        model.fixedServer != null -> serverToken
        else -> addressField
    }

    override fun doOKAction() {
        if (!collecting) {
            collecting = true
            // Started here, inside the dialog's modality, so updates reach the dialog while it is shown.
            scope.launch(Dispatchers.EDT + ModalityState.current().asContextElement()) { model.state.collect(::render) }
            scope.launch(Dispatchers.EDT + ModalityState.current().asContextElement()) { model.askUserName.collect(::showUserName) }
        }
        val chars = currentToken.password
        try {
            model.submit(
                SignInForm(
                    kind = kind,
                    token = String(chars),
                    address = addressField.text,
                    allowHttp = httpConsent.isSelected,
                    userName = userNameField.text,
                ),
            )
        } finally {
            chars.fill('\u0000')
        }
    }

    override fun doCancelAction() {
        model.cancel()
        super.doCancelAction()
    }

    override fun dispose() {
        copiedShown.stop()
        cloudToken.text = ""
        serverToken.text = ""
        super.dispose()
    }

    /** Enables the user name field while the chosen server has asked for it, and empties it when it no longer applies. */
    private fun showUserName(ask: Boolean) {
        if (ask && userNameField.text.isBlank()) userNameField.text = model.suggestedUserName
        if (!ask) userNameField.text = ""
        userNameField.isEnabled = ask
    }

    private fun render(state: SignInState) {
        val checking = state == SignInState.Checking
        progress.isVisible = checking
        listOf<JComponent>(cloudToken, serverToken, addressField, cloudChoice, serverChoice).forEach { it.isEnabled = !checking }
        httpConsent.isEnabled = !checking && SignInViewModel.addressNote(model.fixedServer?.asString() ?: addressField.text) is AddressNote.Unencrypted
        userNameField.isEnabled = !checking && model.askUserName.value
        isOKActionEnabled = !checking
        when (state) {
            is SignInState.Failed -> setErrorText(state.message, anchorOf(state.field))
            is SignInState.Done -> {
                setErrorText(null)
                close(OK_EXIT_CODE)
            }
            else -> setErrorText(null)
        }
    }

    private fun anchorOf(field: SignInField): JComponent = when (field) {
        SignInField.SERVER_ADDRESS -> fixedAnchor ?: addressField
        SignInField.HTTP_CONSENT -> httpConsent
        SignInField.TOKEN -> currentToken
        SignInField.USER_NAME -> userNameField
    }

    companion object {
        /** Atlassian's page for creating API tokens. */
        const val ATLASSIAN_TOKEN_PAGE: String = "https://id.atlassian.com/manage-profile/security/api-tokens"

        private const val COPIED_SHOWN_MILLIS = 3_000
    }
}
