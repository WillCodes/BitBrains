package org.willcodes.bitbrains.core.jira.impl

import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SettingsCategory
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.jira.JiraConnection
import org.willcodes.bitbrains.core.jira.JiraConnectionState
import org.willcodes.bitbrains.core.jira.JiraSite
import org.willcodes.bitbrains.core.settings.JiraSettings
import org.willcodes.bitbrains.core.settings.SettingsService
import java.util.concurrent.atomic.AtomicBoolean

/** A [site] and [email] a token was stored for. */
internal data class JiraTokenPlace(val site: JiraSite, val email: String) {
    /** Whether this is the place for [otherSite] and [otherEmail]; letter case in an email does not matter. */
    fun isFor(otherSite: JiraSite, otherEmail: String): Boolean = site == otherSite && email.equals(otherEmail, ignoreCase = true)

    fun isFor(configured: JiraConnectionState.Configured): Boolean = isFor(configured.site, configured.email)
}

/** Remembers which places this machine's credential store holds a Jira token for; never the tokens. */
internal interface JiraTokenPlaces {
    fun all(): Set<JiraTokenPlace>

    /** Notes [place]; the credential store keeps one token for each site, so it takes the place of the site's earlier one. */
    fun add(place: JiraTokenPlace)

    fun remove(place: JiraTokenPlace)
}

/**
 * The places, kept in a file of their own. An application service. The site and email in the Jira settings can change
 * by any route (synchronised from another machine, edited in the file), while the tokens they refer to stay here, so
 * this file does too: not roamed, not synchronised and not exported.
 */
@State(
    name = "BitBrainsJiraTokenPlaces",
    storages = [Storage("bitbrains-jira-places.xml", roamingType = RoamingType.DISABLED, exportable = false)],
    category = SettingsCategory.OTHER,
    exportable = false,
)
internal class LocalJiraTokenPlaces : SettingsService<Set<JiraTokenPlace>, LocalJiraTokenPlaces.Bean>(emptySet()), JiraTokenPlaces {
    class Bean {
        @XCollection(style = XCollection.Style.v2)
        var places: MutableList<PlaceBean> = mutableListOf()
    }

    @Tag("place")
    class PlaceBean {
        var site: String? = null
        var email: String? = null
    }

    override fun toBean(state: Set<JiraTokenPlace>) = Bean().apply {
        state.mapTo(places) { PlaceBean().apply { site = it.site.address; email = it.email } }
    }

    override fun fromBean(bean: Bean): Set<JiraTokenPlace> = bean.places.mapNotNull {
        JiraTokenPlace(JiraSite.of(it.site) ?: return@mapNotNull null, it.email?.takeIf(String::isNotBlank) ?: return@mapNotNull null)
    }.toSet()

    override fun all(): Set<JiraTokenPlace> = current

    override fun add(place: JiraTokenPlace) = update { places -> if (place in places) places else places.filterNot { it.site == place.site }.toSet() + place }

    override fun remove(place: JiraTokenPlace) = update { places -> places - place }
}

/** Places kept in memory only. */
internal class MemoryJiraTokenPlaces : JiraTokenPlaces {
    private val places = LocalJiraTokenPlaces()

    override fun all(): Set<JiraTokenPlace> = places.all()

    override fun add(place: JiraTokenPlace) = places.add(place)

    override fun remove(place: JiraTokenPlace) = places.remove(place)
}

/** Removes the tokens left behind whenever the Jira settings change, whoever changed them. An application service. */
internal class JiraTokenCleanup(private val scope: CoroutineScope) {
    private val started = AtomicBoolean()

    /** Starts following the settings, once; the first look also covers changes made while the IDE was closed. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch { JiraSettings.getInstance().stateFlow.collect { service<JiraConnection>().removeTokensLeftBehind() } }
    }
}

/** Starts the cleanup when a project opens. */
internal class JiraTokenCleanupActivity : ProjectActivity {
    override suspend fun execute(project: Project) = service<JiraTokenCleanup>().start()
}
