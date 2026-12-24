package org.willcodes.bitbrains.core.jira.impl

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.jira.JiraClient
import org.willcodes.bitbrains.core.jira.JiraConnection
import org.willcodes.bitbrains.core.jira.JiraConnectionState
import org.willcodes.bitbrains.core.jira.JiraIssueCache
import org.willcodes.bitbrains.core.jira.JiraSite
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.core.settings.JiraSettings
import org.willcodes.bitbrains.core.settings.JiraSettingsState
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

private val LOG = Logger.getInstance("bitbrains.jira")

/** Where Jira tokens are kept: one per site and email. */
internal interface JiraTokenStore {
    suspend fun get(site: JiraSite, email: String): String?

    suspend fun set(site: JiraSite, email: String, token: String?)
}

/**
 * Jira tokens in the IDE's credential store, one entry per site, holding the email the token belongs to; a stored
 * token whose email differs is not returned. Reads and writes run on the IO dispatcher, since the store may be the
 * operating system's keychain.
 */
internal object PasswordSafeJiraTokenStore : JiraTokenStore {
    private const val SERVICE = "BitBrains Jira"

    private fun attributes(site: JiraSite) = CredentialAttributes(generateServiceName(SERVICE, site.host))

    override suspend fun get(site: JiraSite, email: String): String? = withContext(Dispatchers.IO) {
        val stored = PasswordSafe.instance.get(attributes(site)) ?: return@withContext null
        if (!stored.userName.equals(email, ignoreCase = true)) return@withContext null
        stored.getPasswordAsString()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun set(site: JiraSite, email: String, token: String?) = withContext(Dispatchers.IO) {
        PasswordSafe.instance.set(attributes(site), token?.let { Credentials(email, it) })
    }
}

/**
 * The connection's behaviour with its parts replaceable in tests: [settings] gives the current settings, [settingsFlow]
 * their changes, [tokens] the credential store, [places] what it holds a token for and [transport] the HTTP transport. Tokens read are remembered in
 * memory per site and email, so the credential store is read once.
 *
 * While the Jira integration is off ([isOn], [onStates] its changes) nothing is configured for anyone who asks, and no
 * client sends a request, not even one handed out before. The settings and the token stay for when it is on again.
 */
internal class JiraConnectionCore(
    private val settings: () -> JiraSettingsState,
    private val settingsFlow: () -> Flow<JiraSettingsState>,
    private val tokens: JiraTokenStore,
    private val places: JiraTokenPlaces = MemoryJiraTokenPlaces(),
    private val isOn: () -> Boolean = { true },
    private val onStates: () -> Flow<Boolean> = { flowOf(true) },
    private val transport: () -> JiraTransport,
) : JiraConnection {
    // Held while tokens are written or removed, so one being stored is not taken for one left behind.
    private val writing = Mutex()

    // Remembered tokens by "host email"; an empty string records that none is stored.
    private val remembered = ConcurrentHashMap<String, String>()

    @Volatile
    private var lastState: Pair<JiraSettingsState, JiraConnectionState>? = null

    override val state: JiraConnectionState get() = if (isOn()) configured else JiraConnectionState.NotConfigured

    /** What the settings describe, whether or not the integration is on. */
    private val configured: JiraConnectionState
        get() {
            val current = settings()
            lastState?.let { (seen, state) -> if (seen == current) return state }
            return JiraConnectionState.of(current).also { lastState = current to it }
        }

    override val states: Flow<JiraConnectionState>
        get() = combine(settingsFlow(), onStates()) { current, on -> if (on) JiraConnectionState.of(current) else JiraConnectionState.NotConfigured }

    override suspend fun client(): JiraClient? {
        val configured = state as? JiraConnectionState.Configured ?: return null
        val token = token(configured.site, configured.email) ?: return null
        return clientFor(configured.site, configured.email, token)
    }

    override fun clientFor(site: JiraSite, email: String, token: String): JiraClient =
        JiraRestClient(site, email, token, SwitchedJiraTransport(isOn, transport))

    override suspend fun hasToken(site: JiraSite, email: String): Boolean = token(site, email) != null

    override suspend fun token(site: JiraSite, email: String): String? {
        val id = id(site, email)
        remembered[id]?.let { return it.ifEmpty { null } }
        val token = tokens.get(site, email)
        remembered[id] = token.orEmpty()
        // Also one stored before places were noted.
        if (token != null) places.add(JiraTokenPlace(site, email))
        return token
    }

    override suspend fun setToken(site: JiraSite, email: String, token: String?) = writing.withLock { write(site, email, token?.takeIf { it.isNotEmpty() }) }

    private suspend fun write(site: JiraSite, email: String, token: String?) {
        val id = id(site, email)
        remembered.remove(id)
        try {
            // Noted before it is written: a place without a token is harmless, a token without a place is never removed.
            if (token != null) places.add(JiraTokenPlace(site, email))
            tokens.set(site, email, token)
            if (token == null) places.all().filter { it.isFor(site, email) }.forEach(places::remove)
        } finally {
            // Read again on next use, whatever the store holds now.
            remembered.remove(id)
        }
    }

    override suspend fun removeTokensLeftBehind() = writing.withLock {
        for (place in places.all()) {
            // By the settings alone: turning the integration off must not cost the user the token.
            val configured = configured as? JiraConnectionState.Configured
            if (configured != null && place.isFor(configured)) continue
            try {
                // The site's entry may by now hold the token of another email, which stays.
                if (tokens.get(place.site, place.email) != null) write(place.site, place.email, null) else places.remove(place)
                remembered.remove(id(place.site, place.email))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Could not remove a Jira token no longer used (${e.javaClass.simpleName})")
            }
        }
    }

    private fun id(site: JiraSite, email: String) = "${site.host} ${email.lowercase()}"
}

/** Sends through [transport] while [isOn], asked for every request; otherwise the request fails and nothing is sent. */
private class SwitchedJiraTransport(private val isOn: () -> Boolean, private val transport: () -> JiraTransport) : JiraTransport {
    override suspend fun send(request: JiraRequest): JiraReply {
        if (!isOn()) throw IOException("the Jira integration is off")
        return transport().send(request)
    }
}

/** The application's Jira connection: the Jira settings, Password Safe and the IDE's HTTP settings; one transport, stopped with the plugin. */
internal class JiraConnectionService private constructor(private val transport: JdkJiraTransport) :
    JiraConnection by JiraConnectionCore(
        settings = { JiraSettings.getInstance().current },
        settingsFlow = { JiraSettings.getInstance().stateFlow },
        tokens = PasswordSafeJiraTokenStore,
        places = service<LocalJiraTokenPlaces>(),
        isOn = { FeatureSwitch.JIRA.isOn },
        onStates = { FeatureSwitch.JIRA.states },
        transport = { transport },
    ),
    Disposable {
    @Suppress("unused") // The platform creates the service.
    constructor() : this(JdkJiraTransport())

    override fun dispose() = transport.close()
}

/** The application's issue cache; requests run in the service's scope, through the configured connection. */
internal class JiraIssueCacheService(scope: CoroutineScope) : JiraIssueCache by IssueStore(
    scope,
    client = { service<JiraConnection>().client() },
    now = { System.nanoTime() / 1_000_000 },
)
