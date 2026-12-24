package org.willcodes.bitbrains.ui.jira.impl

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.service
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_MEDIUM
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.columns
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.jira.JiraConnection
import org.willcodes.bitbrains.core.jira.JiraConnectionState
import org.willcodes.bitbrains.core.jira.JiraIssueCache
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.core.settings.JiraSettings
import org.willcodes.bitbrains.ui.jira.ConnectionTest
import org.willcodes.bitbrains.ui.jira.JiraForm
import org.willcodes.bitbrains.ui.jira.JiraSettingsRules
import org.willcodes.bitbrains.ui.jira.TokenStored
import org.willcodes.bitbrains.ui.jira.UiJiraBundle
import org.willcodes.bitbrains.ui.settings.rowsWhileOn
import org.willcodes.bitbrains.ui.jira.storeToken
import org.willcodes.bitbrains.ui.jira.testConnection
import org.willcodes.bitbrains.ui.settings.settingsPage
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import java.awt.Dimension
import javax.swing.JLabel

/**
 * The Jira settings page, a child of the Bitbucket page: the site address, the account email, the API token (kept in
 * the IDE's password store, never in a settings file) and the project keys to match, with a connection test. The
 * token field stays empty; it says when a token is stored, and typing one replaces it. While the Jira integration is
 * off the page only says so, and keeps what is stored.
 */
internal class JiraSettingsConfigurable : BoundConfigurable(UiJiraBundle.message("settings.title")) {
    private var scope: CoroutineScope? = null
    private var pageDisposable: Disposable? = null
    private var site: JBTextField? = null
    private var email: JBTextField? = null
    private var token: JBPasswordField? = null
    private var keys: JBTextField? = null
    private var result: JLabel? = null
    private var test: Job? = null

    override fun getHelpTopic(): String? = null

    override fun createPanel(): DialogPanel {
        val pageScope = service<JiraUiScope>().scope.supervisedChildScope()
        scope = pageScope
        val parent = Disposer.newDisposable("BitBrains Jira settings")
        pageDisposable = parent
        val siteField = JBTextField()
        val emailField = JBTextField()
        val tokenField = JBPasswordField()
        val keysField = JBTextField()
        // A space keeps the line's height while nothing has been tested, so nothing moves when a result shows.
        // It asks for no width, so a long result never widens the page; the tooltip has it all.
        val resultLabel = object : JBLabel(" ") {
            override fun getPreferredSize(): Dimension = Dimension(0, super.getPreferredSize().height)
            override fun getMinimumSize(): Dimension = preferredSize
        }.withHtmlDisabled().apply { foreground = UIUtil.getContextHelpForeground() }
        site = siteField
        email = emailField
        token = tokenField
        keys = keysField
        result = resultLabel
        val page = settingsPage {
            rowsWhileOn(FeatureSwitch.JIRA, parent, turnedOff = ::turnedOff) {
                row { comment(UiJiraBundle.message("settings.intro"), MAX_LINE_LENGTH_WORD_WRAP) }
                row(UiJiraBundle.message("settings.site")) {
                    cell(siteField).columns(COLUMNS_MEDIUM).align(AlignX.FILL).comment(UiJiraBundle.message("settings.site.comment"), MAX_LINE_LENGTH_WORD_WRAP)
                        .validationOnInput { JiraSettingsRules.siteProblem(it.text)?.let(::error) }
                }
                row(UiJiraBundle.message("settings.email")) {
                    cell(emailField).columns(COLUMNS_MEDIUM).align(AlignX.FILL)
                }
                row(UiJiraBundle.message("settings.token")) {
                    cell(tokenField).columns(COLUMNS_MEDIUM).align(AlignX.FILL).comment(UiJiraBundle.message("settings.token.comment"), MAX_LINE_LENGTH_WORD_WRAP)
                }
                row("") {
                    browserLink(UiJiraBundle.message("settings.token.create"), TOKEN_PAGE)
                }
                row(UiJiraBundle.message("settings.keys")) {
                    cell(keysField).columns(COLUMNS_MEDIUM).align(AlignX.FILL).comment(UiJiraBundle.message("settings.keys.comment"), MAX_LINE_LENGTH_WORD_WRAP)
                        .validationOnInput { JiraSettingsRules.projectKeysProblem(it.text)?.let(::error) }
                }
                row {
                    button(UiJiraBundle.message("settings.test")) { runTest() }
                    cell(resultLabel).align(AlignX.FILL).resizableColumn()
                }
            }
        }
        reset()
        return page
    }

    /**
     * What the page holds now. The token is copied out of its field only when [withToken] is true (on apply and when
     * testing), so the page's frequent modified checks leave no copies of it behind.
     */
    private fun form(withToken: Boolean): JiraForm = JiraForm(
        site?.text.orEmpty(),
        email?.text.orEmpty(),
        if (withToken) token?.password?.let { String(it) }.orEmpty() else "",
        keys?.text.orEmpty(),
    )

    /** Drops what was typed: the page no longer shows it, and a test still running would have no use. */
    private fun turnedOff() {
        test?.cancel()
        reset()
    }

    override fun isModified(): Boolean {
        if (!FeatureSwitch.JIRA.isOn) return false
        val tokenTyped = (token?.document?.length ?: 0) > 0
        val saved = JiraForm.of(JiraSettings.getInstance().current)
        return tokenTyped || JiraSettingsRules.settingsOf(form(withToken = false)) != JiraSettingsRules.settingsOf(saved)
    }

    override fun apply() {
        // Nothing of the page is shown, so nothing on it can be wrong or worth storing.
        if (!FeatureSwitch.JIRA.isOn) return
        val settings = JiraSettings.getInstance()
        val previous = settings.current
        val shown = form(withToken = true)
        JiraSettingsRules.problems(previous, shown).firstOrNull()?.let { throw ConfigurationException(it) }
        val next = JiraSettingsRules.settingsOf(shown)
        settings.update { next }
        token?.text = ""
        // The credential store may be the system's keychain: written off the UI thread, beyond this page's life.
        service<JiraUiScope>().scope.launch {
            val stored = try {
                storeToken(service<JiraConnection>(), previous, next, shown.token)
            } finally {
                service<JiraIssueCache>().clear()
            }
            // Only now: read any earlier, the token just typed may not be there yet.
            withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { showStoredToken() }
            if (stored == TokenStored.FAILED) tokenNotStored()
        }
        service<JiraIssueCache>().clear()
    }

    override fun reset() {
        val shown = JiraForm.of(JiraSettings.getInstance().current)
        site?.text = shown.siteUrl
        email?.text = shown.email
        token?.text = ""
        keys?.text = shown.projectKeys
        showResult(" ")
        showStoredToken()
    }

    /** Says in the empty token field whether a token is stored for the saved site and email; read off the UI thread. */
    private fun showStoredToken() {
        val field = token ?: return
        field.emptyText.clear()
        val configured = JiraConnectionState.of(JiraSettings.getInstance().current) as? JiraConnectionState.Configured ?: return
        scope?.launch {
            val stored = service<JiraConnection>().hasToken(configured.site, configured.email)
            launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                field.emptyText.clear()
                if (stored) field.emptyText.text = UiJiraBundle.message("settings.token.stored")
                field.repaint()
            }
        }
    }

    private fun runTest() {
        if (result == null) return
        val shown = form(withToken = true)
        test?.cancel()
        showResult(UiJiraBundle.message("settings.test.running"))
        test = scope?.launch {
            val outcome = testConnection(service<JiraConnection>(), shown)
            launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                showResult(
                    when (outcome) {
                        is ConnectionTest.Connected -> UiJiraBundle.message("settings.test.connected", OutsideText.line(outcome.displayName))
                        is ConnectionTest.Failed -> outcome.message
                    },
                )
            }
        }
    }

    /** Shows [text] on the result line, with the whole text as its tooltip in case the line is cut off. */
    private fun showResult(text: String) {
        val label = result ?: return
        label.text = text
        label.toolTipText = text.takeIf { it.isNotBlank() }?.let(OutsideText::html)
    }

    /** Says that the token could not be kept: on the page while it is open, and in a notification either way. */
    private suspend fun tokenNotStored() {
        val message = UiJiraBundle.message("settings.token.not.stored")
        withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
            showResult(message)
            Notification(NOTIFICATION_GROUP, UiJiraBundle.message("settings.title"), message, NotificationType.WARNING).notify(null)
        }
    }

    override fun disposeUIResources() {
        super.disposeUIResources()
        scope?.cancel()
        scope = null
        pageDisposable?.let(Disposer::dispose)
        pageDisposable = null
        site = null
        email = null
        token = null
        keys = null
        result = null
        test = null
    }

    private companion object {
        const val NOTIFICATION_GROUP = "BitBrains Jira"
        const val TOKEN_PAGE = "https://id.atlassian.com/manage-profile/security/api-tokens"
    }
}
