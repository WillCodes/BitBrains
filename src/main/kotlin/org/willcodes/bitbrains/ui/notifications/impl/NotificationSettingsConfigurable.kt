package org.willcodes.bitbrains.ui.notifications.impl

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.layout.selected
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.core.settings.NotificationEvent
import org.willcodes.bitbrains.core.settings.NotificationSettings
import org.willcodes.bitbrains.core.settings.NotificationSettingsState
import org.willcodes.bitbrains.ui.notifications.UiNotificationsBundle
import org.willcodes.bitbrains.ui.settings.rowsWhileOn
import org.willcodes.bitbrains.ui.settings.settingsPage
import java.awt.Dimension

/** Id of the notifications settings page, a child of the Bitbucket page. */
internal const val NOTIFICATION_SETTINGS_ID: String = "org.willcodes.bitbrains.settings.notifications"

/** The words for each kind of notification on the settings page. */
internal fun NotificationEvent.settingText(): String = when (this) {
    NotificationEvent.REVIEW_REQUESTED -> UiNotificationsBundle.message("settings.event.review.requested")
    NotificationEvent.NEW_COMMENT -> UiNotificationsBundle.message("settings.event.comment")
    NotificationEvent.NEW_TASK -> UiNotificationsBundle.message("settings.event.task")
    NotificationEvent.APPROVAL -> UiNotificationsBundle.message("settings.event.approval")
    NotificationEvent.CHANGES_REQUESTED -> UiNotificationsBundle.message("settings.event.changes.requested")
    NotificationEvent.THREAD_REPLY -> UiNotificationsBundle.message("settings.event.thread.reply")
    NotificationEvent.BUILD_RESULT -> UiNotificationsBundle.message("settings.event.build")
}

/**
 * The kinds of notification offered with [accounts] signed in: all but those none of their servers can give, such as
 * build results where no server's builds are shown. A kind left out keeps its setting.
 */
internal fun offeredEvents(accounts: List<BitbucketAccount>): List<NotificationEvent> {
    val builds = accounts.isEmpty() || accounts.any { it.capabilities.buildStatuses }
    return NotificationEvent.entries.filter { builds || it != NotificationEvent.BUILD_RESULT }
}

/**
 * The notifications page: background checks on or off and how often, a switch per kind of notification, and the status
 * bar indicator. Changes apply when the dialog applies them, and polling follows them at once. While activity
 * notifications are off as a whole the page only says so, and keeps what is stored.
 */
internal class NotificationSettingsConfigurable :
    BoundSearchableConfigurable(UiNotificationsBundle.message("settings.title"), NOTIFICATION_SETTINGS_ID, NOTIFICATION_SETTINGS_ID) {
    private var pageDisposable: Disposable? = null

    /** No help page exists for these settings, so the Help button is not shown. */
    override fun getHelpTopic(): String? = null

    override fun createPanel(): DialogPanel {
        val parent = Disposer.newDisposable("BitBrains notification settings")
        pageDisposable = parent
        return settingsPage { rowsWhileOn(FeatureSwitch.ACTIVITY_NOTIFICATIONS, parent, turnedOff = ::reset) { settingRows() } }
    }

    override fun isModified(): Boolean = FeatureSwitch.ACTIVITY_NOTIFICATIONS.isOn && super.isModified()

    override fun apply() {
        if (FeatureSwitch.ACTIVITY_NOTIFICATIONS.isOn) super.apply()
    }

    override fun disposeUIResources() {
        super.disposeUIResources()
        pageDisposable?.let(Disposer::dispose)
        pageDisposable = null
    }

    private fun Panel.settingRows() {
        val settings = NotificationSettings.getInstance()
        lateinit var polling: Cell<JBCheckBox>
        row {
            polling = checkBox(UiNotificationsBundle.message("settings.polling"))
                .bindSelected({ settings.current.pollingEnabled }, { value -> settings.update { it.copy(pollingEnabled = value) } })
        }
        indent {
            row(UiNotificationsBundle.message("settings.interval")) {
                spinner(NotificationSettingsState.MIN_INTERVAL_MINUTES..NotificationSettingsState.MAX_INTERVAL_MINUTES, 5)
                    .bindIntValue(
                        { settings.current.pollingIntervalMinutes },
                        { value -> settings.update { it.copy(pollingIntervalMinutes = NotificationSettingsState.clampInterval(value)) } },
                    )
                    .gap(RightGap.SMALL)
                label(UiNotificationsBundle.message("settings.interval.unit"))
            }
        }.enabledIf(polling.component.selected)
        group(UiNotificationsBundle.message("settings.events.group")) {
            offeredEvents(service<AccountRegistry>().accounts.value).forEach { kind ->
                row {
                    checkBox(kind.settingText()).bindSelected(
                        { kind in settings.current.enabledEvents },
                        { on -> settings.update { it.copy(enabledEvents = if (on) it.enabledEvents + kind else it.enabledEvents - kind) } },
                    )
                }
            }
        }
        row {
            // The longest line of the page: a narrow dialog cuts it off rather than scrolls sideways, and the tooltip has it all.
            checkBox(UiNotificationsBundle.message("settings.status.bar")).resizableColumn().applyToComponent {
                toolTipText = text
                minimumSize = Dimension(0, minimumSize.height)
            }.bindSelected(
                { settings.current.statusBarIndicator },
                { value ->
                    if (value != settings.current.statusBarIndicator) {
                        settings.update { it.copy(statusBarIndicator = value) }
                        WaitingReviewsWidgetFactory.settingChanged()
                    }
                },
            )
        }
    }
}
