package org.willcodes.bitbrains.git.impl

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SettingsCategory
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bindSelected
import org.willcodes.bitbrains.git.GitIntegrationBundle
import org.willcodes.bitbrains.ui.settings.settingsPage

/** Settings of the git integration. An application service. */
@Service(Service.Level.APP)
@State(name = "BitBrainsGitSettings", storages = [Storage("bitbrains.xml")], category = SettingsCategory.TOOLS)
internal class GitIntegrationSettings : SimplePersistentStateComponent<GitIntegrationSettings.Options>(Options()) {
    class Options : BaseState() {
        /** Whether a push to Bitbucket is followed by the offer to create or view the branch's pull request. */
        var pushPrompt by property(true)
    }

    var pushPrompt: Boolean
        get() = state.pushPrompt
        set(value) {
            state.pushPrompt = value
        }

    companion object {
        fun getInstance(): GitIntegrationSettings = service()
    }
}

/** The git integration's settings page, a child of the Bitbucket page. */
internal class GitIntegrationConfigurable : BoundConfigurable(GitIntegrationBundle.message("settings.title")) {
    override fun createPanel(): DialogPanel = settingsPage {
        val settings = GitIntegrationSettings.getInstance()
        row {
            checkBox(GitIntegrationBundle.message("settings.push.prompt")).bindSelected(settings::pushPrompt)
        }
    }
}
