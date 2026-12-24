package org.willcodes.bitbrains.ui.account.impl

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.text.StringUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.AccountManagement
import org.willcodes.bitbrains.core.account.UnreadableAccount
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.ui.account.UiAccountBundle

private val LOG = Logger.getInstance("bitbrains.ui.account")

/**
 * Signs accounts out in [scope], which outlives the page that asked, so closing the settings does not stop a
 * removal half-way. A failure (the credential store refused to delete the token) goes to [onFailure] with a retry.
 */
internal class AccountRemoval(
    private val scope: CoroutineScope,
    private val remove: suspend (AccountId) -> Unit,
    private val removeUnreadable: suspend (UnreadableAccount) -> Unit = {},
    private val onFailure: suspend (name: String, retry: () -> Unit) -> Unit,
) {
    /** Starts removing [account], named [name] in messages. */
    fun start(account: AccountId, name: String): Job = start("account $account", name) { remove(account) }

    /** Starts removing [account], which could not be read, named [name] in messages. */
    fun start(account: UnreadableAccount, name: String): Job = start("an account that cannot be read", name) { removeUnreadable(account) }

    private fun start(logged: String, name: String, remove: suspend () -> Unit): Job = scope.launch {
        try {
            remove()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("Could not remove $logged (${e.javaClass.name})")
            onFailure(name) { start(logged, name, remove) }
        }
    }

    companion object {
        /** Removal in the application's account scope through the account service, failures shown as a notification. */
        fun inApplication(): AccountRemoval =
            AccountRemoval(service<AccountUiScope>().scope, { service<AccountManagement>().remove(it) }, { service<AccountManagement>().removeUnreadable(it) }) { name, retry ->
                withContext(Dispatchers.EDT) { notifyFailure(name, retry) }
            }

        private fun notifyFailure(name: String, retry: () -> Unit) {
            NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP_ID)
                .createNotification(
                    UiAccountBundle.message("accounts.remove.failed.title"),
                    UiAccountBundle.message("accounts.remove.failed.content", StringUtil.escapeXmlEntities(name)),
                    NotificationType.ERROR,
                )
                .addAction(NotificationAction.createSimpleExpiring(UiAccountBundle.message("accounts.remove.failed.retry")) { retry() })
                .notify(null)
        }
    }
}

/** Id of the notification group for account messages, registered in the account descriptor. */
internal const val NOTIFICATION_GROUP_ID: String = "BitBrains Accounts"
