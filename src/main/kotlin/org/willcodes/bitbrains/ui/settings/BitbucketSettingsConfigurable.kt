package org.willcodes.bitbrains.ui.settings

import com.intellij.openapi.Disposable
import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bind
import com.intellij.ui.dsl.builder.bindSelected
import org.willcodes.bitbrains.core.links.LinkForm
import org.willcodes.bitbrains.core.settings.BitBrainsSettings
import org.willcodes.bitbrains.core.settings.SettingsPageIds
import org.willcodes.bitbrains.ui.account.AccountsPanel

/**
 * The root "Bitbucket" page under Version Control: the signed-in accounts, this project's default account, and the
 * IDE-wide settings of comments: whether new ones start as drafts, the form of links to them, and whether images in
 * them on hosts other than Bitbucket's load without being asked for. Last come the switches of whole features.
 * Every other BitBrains page is its child.
 */
public class BitbucketSettingsConfigurable(private val project: Project) :
    BoundSearchableConfigurable(UiSettingsBundle.message("settings.root.title"), SettingsPageIds.ROOT, SettingsPageIds.ROOT) {
    private var uiDisposable: Disposable? = null

    /** No help page exists for these settings, so the Help button is not shown. */
    override fun getHelpTopic(): String? = null
    private var accounts: AccountsPanel? = null

    override fun createPanel(): DialogPanel {
        val parent = Disposer.newDisposable("BitBrains settings")
        uiDisposable = parent
        val accountsPanel = AccountsPanel(project, parent)
        accounts = accountsPanel
        return settingsPage {
            group(UiSettingsBundle.message("settings.accounts.group")) {
                row { cell(accountsPanel.component).align(Align.FILL) }.resizableRow()
                row { comment(UiSettingsBundle.message("settings.accounts.comment"), MAX_LINE_LENGTH_WORD_WRAP) }
                row { cell(accountsPanel.sshHosts).align(AlignX.FILL) }
            }.resizableRow()
            group(UiSettingsBundle.message("settings.comments.group")) {
                row {
                    checkBox(UiSettingsBundle.message("settings.comments.as.drafts"))
                        .bindSelected(
                            { BitBrainsSettings.getInstance().current.newCommentsAsDrafts },
                            { value -> BitBrainsSettings.getInstance().update { it.copy(newCommentsAsDrafts = value) } },
                        )
                        .comment(UiSettingsBundle.message("settings.comments.as.drafts.comment"), MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
            buttonsGroup(UiSettingsBundle.message("settings.links.group")) {
                row {
                    radioButton(UiSettingsBundle.message("settings.links.http"), LinkForm.HTTP_LOCALHOST)
                        .comment(UiSettingsBundle.message("settings.links.http.comment"), MAX_LINE_LENGTH_WORD_WRAP)
                }
                row {
                    radioButton(UiSettingsBundle.message("settings.links.protocol"), LinkForm.JETBRAINS_PROTOCOL)
                        .comment(UiSettingsBundle.message("settings.links.protocol.comment"), MAX_LINE_LENGTH_WORD_WRAP)
                }
            }.bind(
                { BitBrainsSettings.getInstance().current.linkForm },
                { value -> BitBrainsSettings.getInstance().update { it.copy(linkForm = value) } },
            )
            group(UiSettingsBundle.message("settings.images.group")) {
                row {
                    checkBox(UiSettingsBundle.message("settings.images.other.hosts"))
                        .bindSelected(
                            { BitBrainsSettings.getInstance().current.loadImagesFromOtherHosts },
                            { value -> BitBrainsSettings.getInstance().update { it.copy(loadImagesFromOtherHosts = value) } },
                        )
                        .comment(UiSettingsBundle.message("settings.images.other.hosts.comment"), MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
            group(UiSettingsBundle.message("settings.experimental.group")) {
                featureSwitchRows()
            }
        }
    }

    override fun isModified(): Boolean = super.isModified() || accounts?.isModified() == true

    override fun apply() {
        // First, so that nothing on the page is stored when a typed host is refused.
        accounts?.checkEntries()
        super.apply()
        accounts?.apply()
    }

    override fun reset() {
        super.reset()
        accounts?.reset()
    }

    override fun disposeUIResources() {
        super.disposeUIResources()
        uiDisposable?.let(Disposer::dispose)
        uiDisposable = null
        accounts = null
    }
}
