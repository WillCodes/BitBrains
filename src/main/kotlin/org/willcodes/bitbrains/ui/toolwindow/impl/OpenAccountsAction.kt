package org.willcodes.bitbrains.ui.toolwindow.impl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import org.willcodes.bitbrains.ui.list.PullRequestListUi
import org.willcodes.bitbrains.ui.settings.BitbucketSettingsConfigurable
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.inlineLabelText
import org.willcodes.bitbrains.ui.toolwindow.UiToolwindowBundle

/** Id of the action that opens the Bitbucket settings page with the accounts. */
internal const val OPEN_ACCOUNTS_ACTION_ID: String = "BitBrains.ToolWindow.Accounts"

/** Id of the group shown in the pull requests tool window's options (gear) menu. */
internal const val GEAR_ACTIONS_GROUP_ID: String = "BitBrains.ToolWindow.Gear"

/** Id of the group shown as buttons in the pull requests tool window's title bar; other components add their actions here. */
internal const val TOOLBAR_ACTIONS_GROUP_ID: String = "BitBrains.ToolWindow.Toolbar"

/**
 * Opens the Bitbucket settings page, where accounts are added, removed and signed in again. Shown in the pull
 * requests tool window's options menu and available from Search Everywhere; it names the account the list is read
 * through, once that is known.
 */
public class OpenAccountsAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null
        val account = project?.let { PullRequestListUi.getInstance(it).viewModel.header.value?.accountName }
        // The account's name comes from Bitbucket: one line, never read as markup or as a mnemonic.
        val text = account?.let { UiToolwindowBundle.message("gear.accounts.with.account", inlineLabelText(OutsideText.line(it))) }
            ?: templatePresentation.text
        e.presentation.setText(text, false)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ShowSettingsUtil.getInstance().showSettingsDialog(project, BitbucketSettingsConfigurable::class.java)
    }
}
