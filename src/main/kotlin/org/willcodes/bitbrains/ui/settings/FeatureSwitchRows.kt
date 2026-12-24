package org.willcodes.bitbrains.ui.settings

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.observable.properties.AtomicBooleanProperty
import com.intellij.openapi.observable.util.not
import com.intellij.openapi.util.Disposer
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.bindSelected
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.settings.ExperimentalSettings
import org.willcodes.bitbrains.core.settings.FeatureSwitch

/** What the settings call this feature. */
internal val FeatureSwitch.displayName: String get() = UiSettingsBundle.message("settings.experimental.$textKey")

/** One check box for each [FeatureSwitch], with a line on what it turns on. */
internal fun Panel.featureSwitchRows() {
    FeatureSwitch.entries.forEach { feature ->
        row {
            checkBox(feature.displayName)
                .bindSelected({ feature.isOn }, { on -> ExperimentalSettings.getInstance().update { it.with(feature, on) } })
                .comment(UiSettingsBundle.message("settings.experimental.${feature.textKey}.comment"), MAX_LINE_LENGTH_WORD_WRAP)
        }
    }
}

/**
 * The rows of a settings page about [feature]: [rows] while it is on, otherwise only a line saying that it is off and
 * where to turn it on. Follows the switch until [parent] is disposed; [turnedOff] runs when it goes off meanwhile.
 */
internal fun Panel.rowsWhileOn(feature: FeatureSwitch, parent: Disposable, turnedOff: () -> Unit, rows: Panel.() -> Unit) {
    val on = AtomicBooleanProperty(feature.isOn)
    row { comment(UiSettingsBundle.message("settings.experimental.off", feature.displayName), MAX_LINE_LENGTH_WORD_WRAP) }.visibleIf(on.not())
    rowsRange(rows).visibleIf(on)
    val following = service<SettingsPageScope>().scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        feature.states.collect { now ->
            val before = on.get()
            on.set(now)
            if (before && !now) turnedOff()
        }
    }
    Disposer.register(parent) { following.cancel() }
}

/** The coroutine scope that open settings pages follow the settings in. */
@Service(Service.Level.APP)
internal class SettingsPageScope(val scope: CoroutineScope)
