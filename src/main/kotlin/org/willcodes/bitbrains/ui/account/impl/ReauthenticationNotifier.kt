package org.willcodes.bitbrains.ui.account.impl

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.text.StringUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.ui.account.BitbucketSignIn
import org.willcodes.bitbrains.ui.account.UiAccountBundle
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decides when to prompt for re-authentication: once when an account comes to need sign-in (or is first seen
 * needing it), never again while it stays so, and the prompt is withdrawn once the account works again or is removed.
 */
internal class ReauthenticationPrompts {
    private val prompted = mutableSetOf<AccountId>()

    /** What to do after the accounts changed to [accounts]. */
    data class Changes(val prompt: List<BitbucketAccount>, val withdraw: List<AccountId>)

    fun update(accounts: List<BitbucketAccount>): Changes {
        val needing = accounts.filter { it.status == AccountStatus.NEEDS_SIGN_IN }
        val needingIds = needing.map { it.id }.toSet()
        val withdraw = prompted.filterNot { it in needingIds }
        prompted.removeAll(withdraw.toSet())
        val prompt = needing.filter { prompted.add(it.id) }
        return Changes(prompt, withdraw)
    }
}

/**
 * Shows one notification with a "sign in again" action for each account whose token Bitbucket refused.
 * An application service, started by the first project that opens.
 */
@Service(Service.Level.APP)
internal class ReauthenticationNotifier(private val scope: CoroutineScope) {
    private val started = AtomicBoolean(false)
    private val prompts = ReauthenticationPrompts()
    private val notifications = mutableMapOf<AccountId, Notification>()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            service<AccountRegistry>().accounts.collect { accounts ->
                val changes = prompts.update(accounts)
                if (changes.prompt.isNotEmpty() || changes.withdraw.isNotEmpty()) {
                    withContext(Dispatchers.EDT) { apply(changes) }
                }
            }
        }
    }

    private fun apply(changes: ReauthenticationPrompts.Changes) {
        changes.withdraw.forEach { notifications.remove(it)?.expire() }
        changes.prompt.forEach { account ->
            val notification = NotificationGroupManager.getInstance().getNotificationGroup(BitbucketSignIn.NOTIFICATION_GROUP)
                .createNotification(
                    UiAccountBundle.message("reauth.notification.title"),
                    UiAccountBundle.message("reauth.notification.content", StringUtil.escapeXmlEntities(account.user.displayName)),
                    NotificationType.WARNING,
                )
                .addAction(
                    NotificationAction.createSimpleExpiring(UiAccountBundle.message("reauth.notification.action")) {
                        BitbucketSignIn.reauthenticate(null, account.id)
                    },
                )
            notifications.put(account.id, notification)?.expire()
            notification.notify(null)
        }
    }
}

/** Starts the re-authentication prompts when a project opens. */
public class ReauthenticationStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        service<ReauthenticationNotifier>().start()
    }
}
