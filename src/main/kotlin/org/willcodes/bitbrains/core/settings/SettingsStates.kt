package org.willcodes.bitbrains.core.settings

import org.willcodes.bitbrains.core.links.LinkForm
import org.willcodes.bitbrains.core.model.ServerAddress

/** Ids of the settings pages, so pages registered by different components can name their parent. */
internal object SettingsPageIds {
    /** The root "Bitbucket" page under Version Control; every BitBrains page is its child (`parentId`). */
    const val ROOT: String = "org.willcodes.bitbrains.settings"
}

/** General review settings. */
internal data class GeneralSettingsState(
    /** When true, the comment editor saves new comments as local drafts by default instead of posting them. */
    val newCommentsAsDrafts: Boolean = true,
    /** The form of links handed to agents and copied to the clipboard. */
    val linkForm: LinkForm = LinkForm.HTTP_LOCALHOST,
    /** The user's own "review with agent" prompt, or null to use the built-in one. */
    val reviewPrompt: String? = null,
    /**
     * When true, images in comments and descriptions on hosts other than Bitbucket's load as Bitbucket's own do;
     * when false (the default) each loads only when the user asks for it, so those hosts learn nothing until then.
     */
    val loadImagesFromOtherHosts: Boolean = false,
)

/** Which [FeatureSwitch]es are on. [choices] holds those the user has changed; every other one has its default. */
internal data class ExperimentalSettingsState(val choices: Map<FeatureSwitch, Boolean> = emptyMap()) {
    /** Whether [feature] is on. */
    fun isOn(feature: FeatureSwitch): Boolean = choices[feature] ?: feature.onByDefault

    /** These settings with [feature] turned [on]; the same settings when it already is, so a default stays one. */
    fun with(feature: FeatureSwitch, on: Boolean): ExperimentalSettingsState = if (isOn(feature) == on) this else copy(choices = choices + (feature to on))

    /** Whether accounts on [server] can be added and used: always on Bitbucket Cloud, on any other only while Data Center is on. */
    fun supports(server: ServerAddress): Boolean = server == ServerAddress.Cloud || isOn(FeatureSwitch.DATA_CENTER)
}

/** Kinds of background notification, each switchable on its own. */
internal enum class NotificationEvent {
    REVIEW_REQUESTED,
    NEW_COMMENT,
    NEW_TASK,
    APPROVAL,
    CHANGES_REQUESTED,
    THREAD_REPLY,
    BUILD_RESULT,
}

/** Background polling and notification settings. */
internal data class NotificationSettingsState(
    val pollingEnabled: Boolean = true,
    val pollingIntervalMinutes: Int = DEFAULT_INTERVAL_MINUTES,
    val enabledEvents: Set<NotificationEvent> = NotificationEvent.entries.toSet(),
    val statusBarIndicator: Boolean = true,
) {
    init {
        require(pollingIntervalMinutes in MIN_INTERVAL_MINUTES..MAX_INTERVAL_MINUTES) { "Polling interval out of range" }
    }

    companion object {
        const val DEFAULT_INTERVAL_MINUTES: Int = 60

        /** The shortest interval allowed, to stay well inside Bitbucket's rate limits. */
        const val MIN_INTERVAL_MINUTES: Int = 15
        const val MAX_INTERVAL_MINUTES: Int = 24 * 60

        /** Brings any requested interval into the allowed range. */
        fun clampInterval(minutes: Int): Int = minutes.coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES)
    }
}

/** Agent tools that act outside this IDE. Each is off until the user enables it. */
internal enum class OutwardTool {
    PUBLISH_DRAFTS,
    POST_COMMENT,
    RESOLVE_THREAD,
    RESOLVE_TASK,
    APPROVE,
    REQUEST_CHANGES,
    MERGE,
    DECLINE,
}

/** How an enabled outward tool asks before acting. */
internal enum class ConfirmationMode { ASK_EVERY_TIME, DONT_ASK }

/** Whether an outward tool is enabled and how it confirms. */
internal data class OutwardToolPermission(
    val enabled: Boolean = false,
    val confirmation: ConfirmationMode = ConfirmationMode.ASK_EVERY_TIME,
)

/**
 * What agents may do. Read, draft and navigation tools are on; every outward tool is off and, once enabled,
 * asks every time. Agents can neither read nor change these settings.
 *
 * [aiFeatures] stands above everything else here: while it is off no tool may run and the views offer nothing that
 * involves an agent. The other choices keep their values meanwhile and count again once it is on. Drafts an agent
 * wrote are not affected by it.
 */
internal data class AgentPermissionState(
    val aiFeatures: Boolean = true,
    val toolsetEnabled: Boolean = true,
    val readTools: Boolean = true,
    val draftTools: Boolean = true,
    val navigationTools: Boolean = true,
    val outwardTools: Map<OutwardTool, OutwardToolPermission> = OutwardTool.entries.associateWith { OutwardToolPermission() },
) {
    /** The permission of [tool]; tools missing from the map are off. */
    fun permissionOf(tool: OutwardTool): OutwardToolPermission = outwardTools[tool] ?: OutwardToolPermission()

    /** True when agents may use tools at all: the AI features and the toolset are both on. */
    val toolsAllowed: Boolean get() = aiFeatures && toolsetEnabled

    /** True when [tool] may run at all: tools are allowed and the tool is enabled. */
    fun isEnabled(tool: OutwardTool): Boolean = toolsAllowed && permissionOf(tool).enabled
}

/**
 * The Jira connection. Not configured by default, and then nothing Jira-related appears or is requested.
 * The Jira API token lives in the IDE's credential store, never here.
 */
internal data class JiraSettingsState(
    val siteUrl: String? = null,
    val email: String? = null,
    val projectKeys: List<String> = emptyList(),
) {
    /** True when a site and an account are set; the token's presence is checked separately. */
    val isConfigured: Boolean get() = !siteUrl.isNullOrBlank() && !email.isNullOrBlank()
}
