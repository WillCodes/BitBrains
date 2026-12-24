package org.willcodes.bitbrains.core.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SettingsCategory
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.jdom.Element
import org.willcodes.bitbrains.core.links.LinkForm

private const val STORAGE_FILE = "bitbrains.xml"
private const val EXPERIMENTAL_FILE = "bitbrains-experimental.xml"
private const val AGENT_PERMISSIONS_FILE = "bitbrains-agent-permissions.xml"

/**
 * A settings service: an immutable state exposed as a flow, persisted through a mutable bean.
 * [update] applies a change atomically; stored values that are unknown or out of range fall back to defaults.
 */
internal abstract class SettingsService<S : Any, B : Any>(initial: S) : PersistentStateComponent<B> {
    private val mutableState = MutableStateFlow(initial)

    /** The current settings, updated on every change. */
    val stateFlow: StateFlow<S> = mutableState.asStateFlow()

    /** The current settings. */
    val current: S get() = mutableState.value

    /** Replaces the settings with [transform] applied to the current ones. */
    fun update(transform: (S) -> S) = mutableState.update(transform)

    protected abstract fun toBean(state: S): B

    protected abstract fun fromBean(bean: B): S

    override fun getState(): B = toBean(mutableState.value)

    override fun loadState(state: B) {
        mutableState.value = fromBean(state)
    }
}

private inline fun <reified E : Enum<E>> enumOrNull(name: String?): E? = enumValues<E>().firstOrNull { it.name == name }

/** General review settings. An application service. */
@State(name = "BitBrainsGeneralSettings", storages = [Storage(STORAGE_FILE)], category = SettingsCategory.TOOLS)
internal class BitBrainsSettings : SettingsService<GeneralSettingsState, BitBrainsSettings.Bean>(GeneralSettingsState()) {
    class Bean {
        var newCommentsAsDrafts: Boolean = true
        var linkForm: String = LinkForm.HTTP_LOCALHOST.name
        var reviewPrompt: String? = null
        var loadImagesFromOtherHosts: Boolean = false
    }

    override fun toBean(state: GeneralSettingsState) = Bean().apply {
        newCommentsAsDrafts = state.newCommentsAsDrafts
        linkForm = state.linkForm.name
        reviewPrompt = state.reviewPrompt
        loadImagesFromOtherHosts = state.loadImagesFromOtherHosts
    }

    override fun fromBean(bean: Bean) = GeneralSettingsState(
        newCommentsAsDrafts = bean.newCommentsAsDrafts,
        linkForm = enumOrNull<LinkForm>(bean.linkForm) ?: LinkForm.HTTP_LOCALHOST,
        reviewPrompt = bean.reviewPrompt?.takeIf { it.isNotBlank() },
        loadImagesFromOtherHosts = bean.loadImagesFromOtherHosts,
    )

    companion object {
        fun getInstance(): BitBrainsSettings = service()
    }
}

/**
 * Which [FeatureSwitch]es are on. An application service, and the only place that says so: everything that depends on
 * one reads or follows it, so a change takes effect without a restart.
 *
 * Stored in its own file that stays on this machine (not roamed, synced or exported): a change on one machine never
 * hides accounts or closes pull requests on another. Only what the user changed is stored, each choice as an option
 * named by the switch's key; an option that names no switch is ignored.
 */
@State(
    name = "BitBrainsExperimentalSettings",
    storages = [Storage(EXPERIMENTAL_FILE, roamingType = RoamingType.DISABLED, exportable = false)],
    category = SettingsCategory.OTHER,
    exportable = false,
)
internal class ExperimentalSettings : SettingsService<ExperimentalSettingsState, Element>(ExperimentalSettingsState()) {
    override fun toBean(state: ExperimentalSettingsState) = Element("state").apply {
        FeatureSwitch.entries.forEach { feature ->
            val on = state.choices[feature] ?: return@forEach
            addContent(Element(OPTION).setAttribute(NAME, feature.key).setAttribute(VALUE, on.toString()))
        }
    }

    override fun fromBean(bean: Element): ExperimentalSettingsState {
        val stored = bean.getChildren(OPTION).associate { it.getAttributeValue(NAME) to it.getAttributeValue(VALUE)?.toBooleanStrictOrNull() }
        return ExperimentalSettingsState(FeatureSwitch.entries.mapNotNull { feature -> stored[feature.key]?.let { feature to it } }.toMap())
    }

    companion object {
        private const val OPTION = "option"
        private const val NAME = "name"
        private const val VALUE = "value"

        fun getInstance(): ExperimentalSettings = service()
    }
}

/** Polling and notification settings. An application service. */
@State(name = "BitBrainsNotificationSettings", storages = [Storage(STORAGE_FILE)], category = SettingsCategory.TOOLS)
internal class NotificationSettings : SettingsService<NotificationSettingsState, NotificationSettings.Bean>(NotificationSettingsState()) {
    /** Stores disabled events, so an event kind added later starts enabled. */
    class Bean {
        var pollingEnabled: Boolean = true
        var pollingIntervalMinutes: Int = NotificationSettingsState.DEFAULT_INTERVAL_MINUTES
        var disabledEvents: MutableSet<String> = mutableSetOf()
        var statusBarIndicator: Boolean = true
    }

    override fun toBean(state: NotificationSettingsState) = Bean().apply {
        pollingEnabled = state.pollingEnabled
        pollingIntervalMinutes = state.pollingIntervalMinutes
        disabledEvents = (NotificationEvent.entries - state.enabledEvents).map { it.name }.toMutableSet()
        statusBarIndicator = state.statusBarIndicator
    }

    override fun fromBean(bean: Bean) = NotificationSettingsState(
        pollingEnabled = bean.pollingEnabled,
        pollingIntervalMinutes = NotificationSettingsState.clampInterval(bean.pollingIntervalMinutes),
        enabledEvents = NotificationEvent.entries.filterNot { it.name in bean.disabledEvents }.toSet(),
        statusBarIndicator = bean.statusBarIndicator,
    )

    companion object {
        fun getInstance(): NotificationSettings = service()
    }
}

/**
 * What agents may do, and whether the plugin has AI features at all ([AgentPermissionState.aiFeatures]). An application
 * service, and the only place that says so: everything that depends on it reads or follows [stateFlow], so a change
 * takes effect without a restart. Only the settings UI changes it, never an agent.
 *
 * Stored in its own file that stays on this machine: not roamed, not synced (category [SettingsCategory.OTHER])
 * and not exported, so a permission granted on one machine never reaches another.
 */
@State(
    name = "BitBrainsAgentPermissions",
    storages = [Storage(AGENT_PERMISSIONS_FILE, roamingType = RoamingType.DISABLED, exportable = false)],
    category = SettingsCategory.OTHER,
    exportable = false,
)
internal class AgentPermissionSettings : SettingsService<AgentPermissionState, AgentPermissionSettings.Bean>(AgentPermissionState()) {
    /** Stores the exceptions to the defaults, so an outward tool added later starts off and asking. */
    class Bean {
        var aiFeatures: Boolean = true
        var toolsetEnabled: Boolean = true
        var readTools: Boolean = true
        var draftTools: Boolean = true
        var navigationTools: Boolean = true
        var enabledOutwardTools: MutableSet<String> = mutableSetOf()
        var outwardToolsWithoutConfirmation: MutableSet<String> = mutableSetOf()
    }

    override fun toBean(state: AgentPermissionState) = Bean().apply {
        aiFeatures = state.aiFeatures
        toolsetEnabled = state.toolsetEnabled
        readTools = state.readTools
        draftTools = state.draftTools
        navigationTools = state.navigationTools
        enabledOutwardTools = OutwardTool.entries.filter { state.permissionOf(it).enabled }.map { it.name }.toMutableSet()
        outwardToolsWithoutConfirmation = OutwardTool.entries
            .filter { state.permissionOf(it).confirmation == ConfirmationMode.DONT_ASK }.map { it.name }.toMutableSet()
    }

    override fun fromBean(bean: Bean) = AgentPermissionState(
        aiFeatures = bean.aiFeatures,
        toolsetEnabled = bean.toolsetEnabled,
        readTools = bean.readTools,
        draftTools = bean.draftTools,
        navigationTools = bean.navigationTools,
        outwardTools = OutwardTool.entries.associateWith {
            OutwardToolPermission(
                enabled = it.name in bean.enabledOutwardTools,
                confirmation = if (it.name in bean.outwardToolsWithoutConfirmation) ConfirmationMode.DONT_ASK else ConfirmationMode.ASK_EVERY_TIME,
            )
        },
    )

    companion object {
        fun getInstance(): AgentPermissionSettings = service()
    }
}

/** The Jira connection, without its token. An application service. */
@State(name = "BitBrainsJiraSettings", storages = [Storage(STORAGE_FILE)], category = SettingsCategory.TOOLS)
internal class JiraSettings : SettingsService<JiraSettingsState, JiraSettings.Bean>(JiraSettingsState()) {
    class Bean {
        var siteUrl: String? = null
        var email: String? = null
        var projectKeys: MutableList<String> = mutableListOf()
    }

    override fun toBean(state: JiraSettingsState) = Bean().apply {
        siteUrl = state.siteUrl
        email = state.email
        projectKeys = state.projectKeys.toMutableList()
    }

    override fun fromBean(bean: Bean) = JiraSettingsState(
        siteUrl = bean.siteUrl?.takeIf { it.isNotBlank() },
        email = bean.email?.takeIf { it.isNotBlank() },
        projectKeys = bean.projectKeys.filter { it.isNotBlank() },
    )

    companion object {
        fun getInstance(): JiraSettings = service()
    }
}
