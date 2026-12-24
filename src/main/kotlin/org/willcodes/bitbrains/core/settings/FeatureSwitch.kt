package org.willcodes.bitbrains.core.settings

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The parts of the plugin the user can turn off as a whole, in the order the settings list them under "Experimental".
 * Each entry is all there is to a switch: the setting is stored and its check box made from it, with the texts
 * `settings.experimental.<textKey>` and `settings.experimental.<textKey>.comment`.
 *
 * [key] names the stored choice; [onByDefault] counts until the user makes one.
 */
internal enum class FeatureSwitch(val key: String, val onByDefault: Boolean) {
    /** Accounts on Bitbucket Data Center servers. */
    DATA_CENTER("dataCenter", onByDefault = true),

    /** Issue keys as links to a Jira site, and the details of the issues. */
    JIRA("jira", onByDefault = true),

    /** Looking for other people's activity in the background, and telling about it. */
    ACTIVITY_NOTIFICATIONS("activityNotifications", onByDefault = true),

    /** Creating a Bitbucket repository for a project that has none. */
    SHARE_PROJECT("shareProject", onByDefault = false),
    ;

    /** The part of the settings page's text keys that names this switch. */
    val textKey: String get() = name.lowercase().replace('_', '.')

    /** Whether the feature is on now, in the application's settings. */
    val isOn: Boolean get() = ExperimentalSettings.getInstance().current.isOn(this)

    /** Whether the feature is on in the application's settings: now, and again on every change. */
    val states: Flow<Boolean> get() = ExperimentalSettings.getInstance().stateFlow.map { it.isOn(this) }.distinctUntilChanged()
}
