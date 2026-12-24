package org.willcodes.bitbrains.ui.jira

import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.CancellationException
import org.willcodes.bitbrains.core.jira.IssueKeyDetector
import org.willcodes.bitbrains.core.jira.JiraConnection
import org.willcodes.bitbrains.core.jira.JiraConnectionState
import org.willcodes.bitbrains.core.jira.JiraError
import org.willcodes.bitbrains.core.jira.JiraResult
import org.willcodes.bitbrains.core.jira.JiraSite
import org.willcodes.bitbrains.core.settings.JiraSettingsState
import java.security.MessageDigest

/**
 * What the Jira settings page holds: the site address, the account email, a token typed in (empty: keep the stored
 * one) and the project keys to match, as typed.
 */
internal data class JiraForm(val siteUrl: String, val email: String, val token: String, val projectKeys: String) {
    override fun toString(): String = "JiraForm(${JiraSite.of(siteUrl)?.host})"

    companion object {
        /** The form showing [settings], with no token typed in. */
        fun of(settings: JiraSettingsState): JiraForm =
            JiraForm(settings.siteUrl.orEmpty(), settings.email.orEmpty(), "", settings.projectKeys.joinToString(", "))
    }
}

/**
 * The rules of the Jira settings page. Jira stays off while the site address is empty; once one is given it must be a
 * valid `https` site address without credentials, an email is needed, and a token must be typed in whenever the site
 * or the email changes, since a stored token is only ever used for the site and email it was entered for.
 */
internal object JiraSettingsRules {
    private val KEY_SEPARATORS = Regex("""[\s,;]+""")

    /** What is wrong with the site address [text], or null when it is valid or empty. */
    fun siteProblem(text: String): String? = when (val parsed = JiraSite.parse(text)) {
        is JiraSite.Parsed.Valid -> null
        is JiraSite.Parsed.Invalid -> when (parsed.problem) {
            JiraSite.Problem.EMPTY -> null
            JiraSite.Problem.NOT_HTTPS -> UiJiraBundle.message("settings.site.not.https")
            JiraSite.Problem.CREDENTIALS -> UiJiraBundle.message("settings.site.credentials")
            JiraSite.Problem.NOT_A_SITE -> UiJiraBundle.message("settings.site.not.site")
            JiraSite.Problem.INVALID -> UiJiraBundle.message("settings.site.invalid")
        }
    }

    /** What is wrong with the email in [form], or null. */
    fun emailProblem(form: JiraForm): String? {
        if (form.siteUrl.isBlank()) return null
        val email = form.email.trim()
        return when {
            email.isEmpty() -> UiJiraBundle.message("settings.email.missing")
            email.any { it.isWhitespace() || it.isISOControl() } || '@' !in email -> UiJiraBundle.message("settings.email.invalid")
            else -> null
        }
    }

    /** What is wrong with the project keys typed in [text], or null when every one is a project key. */
    fun projectKeysProblem(text: String): String? {
        val wrong = words(text).filterNot(IssueKeyDetector::isProjectKey)
        return if (wrong.isEmpty()) null else UiJiraBundle.message("settings.keys.invalid", wrong.take(3).joinToString(", "))
    }

    /** What is wrong with the token in [form] given the saved [previous] settings, or null. */
    fun tokenProblem(previous: JiraSettingsState, form: JiraForm): String? {
        val next = JiraConnectionState.of(settingsOf(form)) as? JiraConnectionState.Configured ?: return null
        if (form.token.isNotEmpty()) return if (form.token.any { it.isWhitespace() }) UiJiraBundle.message("settings.token.invalid") else null
        val before = JiraConnectionState.of(previous) as? JiraConnectionState.Configured
        val sameAccount = before != null && before.site == next.site && before.email.equals(next.email, ignoreCase = true)
        return if (sameAccount) null else UiJiraBundle.message("settings.token.missing")
    }

    /** Every problem of [form], first one first; empty when it can be saved. */
    fun problems(previous: JiraSettingsState, form: JiraForm): List<String> =
        listOfNotNull(siteProblem(form.siteUrl), emailProblem(form), projectKeysProblem(form.projectKeys), tokenProblem(previous, form))

    /** The settings [form] saves: the site as its normalised address, the email trimmed, the project keys upper case. */
    fun settingsOf(form: JiraForm): JiraSettingsState {
        val site = JiraSite.of(form.siteUrl)
        return JiraSettingsState(
            siteUrl = site?.address ?: form.siteUrl.trim().takeIf { it.isNotEmpty() },
            email = form.email.trim().takeIf { it.isNotEmpty() },
            projectKeys = words(form.projectKeys).filter(IssueKeyDetector::isProjectKey).distinct(),
        )
    }

    private fun words(text: String): List<String> = text.split(KEY_SEPARATORS).filter { it.isNotEmpty() }.map { it.uppercase() }
}

/** What testing a connection found. */
internal sealed interface ConnectionTest {
    data class Connected(val displayName: String) : ConnectionTest

    data class Failed(val message: String) : ConnectionTest
}

/**
 * Tests [form]'s connection on [connection]: asks the site who the token belongs to. Uses the token typed in, or the one
 * stored for the form's site and email. Never throws, except for the caller's cancellation.
 */
internal suspend fun testConnection(connection: JiraConnection, form: JiraForm): ConnectionTest {
    val site = JiraSite.of(form.siteUrl) ?: return ConnectionTest.Failed(JiraSettingsRules.siteProblem(form.siteUrl) ?: UiJiraBundle.message("settings.site.missing"))
    JiraSettingsRules.emailProblem(form)?.let { return ConnectionTest.Failed(it) }
    val email = form.email.trim()
    val token = form.token.ifEmpty { null } ?: connection.token(site, email) ?: return ConnectionTest.Failed(UiJiraBundle.message("settings.token.missing"))
    return when (val result = connection.clientFor(site, email, token).myself()) {
        is JiraResult.Success -> ConnectionTest.Connected(result.value.displayName)
        is JiraResult.Failure -> ConnectionTest.Failed(failure(result.error))
    }
}

/** Why a connection test failed, for the settings page. */
internal fun failure(error: JiraError): String = UiJiraBundle.message(
    when (error) {
        JiraError.Unauthorized -> "test.failed.unauthorized"
        JiraError.Forbidden -> "test.failed.forbidden"
        JiraError.NotFound -> "test.failed.not.found"
        is JiraError.RateLimited -> "test.failed.rate.limited"
        JiraError.Redirected -> "test.failed.redirected"
        JiraError.Network -> "test.failed.network"
        is JiraError.Server -> "test.failed.server"
        JiraError.Unexpected -> "test.failed.unexpected"
    },
)

/**
 * Stores the token for the settings saved: removes the token of the [previous] connection when its site or email is no
 * longer the one configured, and stores [token] (when not empty) for the [next] one, then reads it back to be sure the
 * credential store kept it. Never throws, except for the caller's cancellation.
 */
internal suspend fun storeToken(connection: JiraConnection, previous: JiraSettingsState, next: JiraSettingsState, token: String): TokenStored {
    val before = JiraConnectionState.of(previous) as? JiraConnectionState.Configured
    val after = JiraConnectionState.of(next) as? JiraConnectionState.Configured
    return try {
        if (before != null && (after == null || after.site != before.site || !after.email.equals(before.email, ignoreCase = true))) {
            connection.setToken(before.site, before.email, null)
        }
        if (after == null || token.isEmpty()) return TokenStored.UNCHANGED
        connection.setToken(after.site, after.email, token)
        // The credential store may accept a write and keep nothing (for example when it is set to forget passwords).
        val kept = connection.token(after.site, after.email)
        if (kept != null && sameText(kept, token)) TokenStored.STORED else TokenStored.FAILED
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        TokenStored.FAILED
    }
}

/** What became of a token the settings page saved. */
internal enum class TokenStored { STORED, UNCHANGED, FAILED }

private fun sameText(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
