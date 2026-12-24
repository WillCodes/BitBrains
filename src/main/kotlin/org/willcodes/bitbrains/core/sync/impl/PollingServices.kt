package org.willcodes.bitbrains.core.sync.impl

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.CredentialsProvider
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.api.BitbucketApi
import org.willcodes.bitbrains.core.api.BitbucketApiFactory
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.isUsable
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.settings.FeatureSwitch
import org.willcodes.bitbrains.core.settings.NotificationSettings
import org.willcodes.bitbrains.core.settings.NotificationSettingsState
import org.willcodes.bitbrains.core.sync.PollTarget
import org.willcodes.bitbrains.core.sync.PollingScheduler
import java.time.Instant
import kotlin.time.Duration

/** The environment of the running IDE: application services, every open project, IO on the IO dispatcher, real time. */
internal object PlatformSyncEnvironment : SyncEnvironment {
    override fun client(account: AccountId): BitbucketApi? {
        if (accountRegistry().find(account)?.isUsable() != true) return null
        val credentials = service<CredentialsProvider>().credentials(account) ?: return null
        return service<BitbucketApiFactory>().create(credentials)
    }

    override fun accountRegistry(): AccountRegistry = service()

    override fun settings(): StateFlow<NotificationSettingsState> = NotificationSettings.getInstance().stateFlow

    override fun localState(): LocalStateStore = service()

    override fun marks(): PollMarkStore = service<PersistentPollMarks>()

    override fun openSession(key: ReviewKey): PullRequestSession? = openProjects().firstNotNullOfOrNull { project ->
        project.serviceIfCreated<PullRequestSessions>()?.find(key)
    }

    override fun isIdeActive(): Boolean = ApplicationManager.getApplication().isActive

    override val ioDispatcher: CoroutineDispatcher get() = Dispatchers.IO

    override fun now(): Instant = Instant.now()

    override suspend fun delay(duration: Duration) = kotlinx.coroutines.delay(duration)

    private fun openProjects(): List<Project> = ProjectManager.getInstance().openProjects.filterNot { it.isDisposed }
}

/** The application service. */
internal class PollingSchedulerImpl(scope: CoroutineScope) : PollingScheduler by PollingCore(scope, PlatformSyncEnvironment)

/** A coroutine scope that lives as long as its project; the project's polling follows its repository within it. */
@Service(Service.Level.PROJECT)
internal class SyncProjectScope(val scope: CoroutineScope)

/**
 * Has the project's repository polled through the project's account, following every change of either. While activity
 * notifications are off the project names no repository, which ends a poll under way as well.
 */
internal class PollingStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val target = combine(project.service<RepositoryResolver>().target, FeatureSwitch.ACTIVITY_NOTIFICATIONS.states) { resolved, on ->
            resolved?.takeIf { on }?.let { PollTarget(it.account, it.repository) }
        }
        service<PollingScheduler>().follow(target, project.service<SyncProjectScope>().scope)
    }
}
