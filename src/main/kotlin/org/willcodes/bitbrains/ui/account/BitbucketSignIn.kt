package org.willcodes.bitbrains.ui.account

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import org.willcodes.bitbrains.core.account.AccountManagement
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.OptionalScope
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.ui.account.impl.AccountUiScope
import org.willcodes.bitbrains.ui.account.impl.NOTIFICATION_GROUP_ID
import org.willcodes.bitbrains.ui.account.impl.SignInDialog
import org.willcodes.bitbrains.ui.account.impl.SignInState
import org.willcodes.bitbrains.ui.account.impl.SignInViewModel
import java.awt.Component

/** Starts sign-in from anywhere in the UI. Call on the UI thread; each function shows a modal dialog. */
internal object BitbucketSignIn {
    /** Id of the notification group for account messages. */
    const val NOTIFICATION_GROUP: String = NOTIFICATION_GROUP_ID

    /**
     * Asks for the server (Bitbucket Cloud or, where the user turned that on, a Data Center server) and a token, and adds the account (or
     * re-authenticates the user's existing one on that server). Returns it, or null when cancelled.
     */
    fun signIn(project: Project?, parent: Component? = null): BitbucketAccount? = show(project, parent, null)

    /**
     * Asks for a new token for [account], for example after Bitbucket refused the old one; the account's server is
     * shown and kept. Returns the account, or null when cancelled or when the account no longer exists.
     */
    fun reauthenticate(project: Project?, account: AccountId, parent: Component? = null): BitbucketAccount? {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val existing = service<AccountRegistry>().find(account) ?: return null
        return show(project, parent, existing)
    }

    private fun show(project: Project?, parent: Component?, existing: BitbucketAccount?): BitbucketAccount? {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val disposable = Disposer.newDisposable("BitBrains sign-in")
        try {
            val scope = AccountUiScope.childOf(disposable)
            val model = SignInViewModel(scope, existing, offersDataCenter = FeatureSwitch.DATA_CENTER.isOn, offersSharing = FeatureSwitch.SHARE_PROJECT.isOn) { server, token, reauthenticate, userName, allowPlainHttp ->
                service<AccountManagement>().signIn(server, token, reauthenticate, userName, allowPlainHttp)
            }
            val dialog = SignInDialog(project, parent, scope, model)
            if (!dialog.showAndGet()) return null
            val done = model.state.value as? SignInState.Done ?: return null
            val missing = scopesToTellOf(done.missingOptionalScopes)
            if (missing.isNotEmpty()) notifyMissingScopes(project, done.account, missing)
            return done.account
        } finally {
            Disposer.dispose(disposable)
        }
    }

    /** Those of the [missing] scopes to tell of after signing in: not the broad one, which the dialog advises to leave out. */
    internal fun scopesToTellOf(missing: List<OptionalScope>): List<OptionalScope> = missing - OptionalScope.SHARE_PROJECT

    private fun notifyMissingScopes(project: Project?, account: BitbucketAccount, missing: List<OptionalScope>) {
        val content = missing.joinToString("<br>") { it.unavailableMessage() }
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(
                UiAccountBundle.message("signin.optional.missing.title", StringUtil.escapeXmlEntities(account.user.displayName)),
                content,
                NotificationType.INFORMATION,
            )
            .notify(project)
    }
}
