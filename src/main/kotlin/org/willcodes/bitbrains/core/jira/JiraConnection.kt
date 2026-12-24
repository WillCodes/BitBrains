package org.willcodes.bitbrains.core.jira

import com.intellij.openapi.components.service
import kotlinx.coroutines.flow.Flow
import org.willcodes.bitbrains.core.settings.JiraSettingsState

/**
 * Whether Jira is set up. Jira is off until the user enters a valid site address and an account email in the
 * settings (the token is checked when it is needed), and while the Jira integration is turned off as a whole; while it
 * is off, nothing Jira-related is shown and no Jira request is made.
 */
internal sealed interface JiraConnectionState {
    data object NotConfigured : JiraConnectionState

    /** Set up for [site] with the account [email]; [detector] finds the keys of the configured projects. */
    data class Configured(val site: JiraSite, val email: String, val detector: IssueKeyDetector) : JiraConnectionState {
        override fun toString(): String = "Configured(${site.host})"
    }

    companion object {
        /** The connection [settings] describe: [NotConfigured] unless the site address is valid and an email is set. */
        fun of(settings: JiraSettingsState): JiraConnectionState {
            val site = JiraSite.of(settings.siteUrl) ?: return NotConfigured
            val email = settings.email?.trim()?.takeIf { it.isNotEmpty() } ?: return NotConfigured
            return Configured(site, email, IssueKeyDetector(settings.projectKeys))
        }
    }
}

/**
 * The configured Jira connection and its API token. An application service.
 *
 * The token is kept in the IDE's credential store (Password Safe), stored for one site and one email together, so a
 * token entered for one site is never sent to another: changing the site or the email needs the token again. It is
 * never written to a settings file or a log.
 */
internal interface JiraConnection {
    /** The current state, read from the settings; cheap, no I/O. */
    val state: JiraConnectionState

    /** The state, emitted again whenever the settings change or the integration is turned on or off. */
    val states: Flow<JiraConnectionState>

    /**
     * A client for the configured connection, or null when Jira is not set up or no token is stored for it. May read
     * the credential store (off the caller's thread); the token is then remembered in memory.
     */
    suspend fun client(): JiraClient?

    /** A client for [site] with [email] and [token] as given, for testing a connection before it is saved. */
    fun clientFor(site: JiraSite, email: String, token: String): JiraClient

    /** Whether a token is stored for [site] and [email]. Reads the credential store, off the caller's thread. */
    suspend fun hasToken(site: JiraSite, email: String): Boolean

    /** The token stored for [site] and [email], or null. Reads the credential store, off the caller's thread. */
    suspend fun token(site: JiraSite, email: String): String?

    /** Stores [token] for [site] and [email], or removes the stored token when null. Completes once stored. */
    suspend fun setToken(site: JiraSite, email: String, token: String?)

    /**
     * Removes every token stored on this machine for another site or email than the configured one, however the settings
     * came to change; all of them while Jira is not set up. Reads the credential store only when there is one to remove.
     * One that cannot be removed now stays noted and is tried again the next time.
     */
    suspend fun removeTokensLeftBehind()

    companion object {
        fun getInstance(): JiraConnection = service()
    }
}
