package org.willcodes.bitbrains.core.localstate.impl

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.localstate.LocalLoad
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.localstate.PullRequestLocalState
import org.willcodes.bitbrains.core.localstate.ReviewMark
import org.willcodes.bitbrains.core.localstate.SeenMarks
import org.willcodes.bitbrains.core.localstate.StorageProblem
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where local state is kept: `bitbrains/localstate` in the IDE's system folder ([PathManager.getSystemDir]), so each
 * IDE product and version has its own, it is never synced or exported with settings, and it is never in a project.
 * In unit-test mode the system folder is the test run's own.
 */
internal object LocalStateLocation {
    /** The folder, or null when it cannot be found (the platform reports that by throwing). */
    fun rootOrNull(): Path? = try {
        rootIn(PathManager.getSystemDir())
    } catch (e: RuntimeException) {
        LOCAL_STATE_LOG.warn("The local state folder is not available: ${e.javaClass.simpleName}")
        null
    }

    fun rootIn(systemDir: Path): Path = systemDir.resolve("bitbrains").resolve("localstate")
}

/**
 * The application service. The folder is resolved, and signing out watched, on first use, never while the service is
 * being created.
 */
internal class LocalStateStoreImpl(private val scope: CoroutineScope) : LocalStateStore {
    private val started = AtomicBoolean()

    private val lazyCore = lazy { LocalStateCore(scope, LocalStateLocation.rootOrNull()?.let { LocalStateFiles(it) }) }

    private val core: LocalStateCore
        get() {
            val core = lazyCore.value
            if (started.compareAndSet(false, true)) {
                // Every stored account, also one not listed for now: its state is deleted only when it is removed.
                val accounts = service<AccountRegistry>().stored
                core.followAccounts(accounts.value, accounts)
            }
            return core
        }

    /** Starts watching for accounts that sign out, so their state is deleted even before anything else uses the store. */
    fun start() {
        core
    }

    override fun seenMarks(account: AccountId): StateFlow<LocalLoad<SeenMarks>> = core.seenMarks(account)

    override suspend fun markSeen(account: AccountId, pr: PullRequest) = core.markSeen(account, pr)

    override fun reloadSeen(account: AccountId) = core.reloadSeen(account)

    override val viewing: StateFlow<Set<ReviewKey>> get() = core.viewing

    override fun view(key: ReviewKey, holder: CoroutineScope) = core.view(key, holder)

    override fun state(key: ReviewKey): StateFlow<LocalLoad<PullRequestLocalState>> = core.state(key)

    override fun knownState(key: ReviewKey): PullRequestLocalState? = core.knownState(key)

    override val storageProblem: StateFlow<StorageProblem?> get() = core.storageProblem

    override suspend fun setViewed(key: ReviewKey, paths: Collection<String>, commit: String, viewed: Boolean) = core.setViewed(key, paths, commit, viewed)

    override fun startSetViewed(key: ReviewKey, paths: Collection<String>, commit: String, viewed: Boolean) = core.startSetViewed(key, paths, commit, viewed)

    override suspend fun moveViewed(key: ReviewKey, from: String, to: String, changed: Set<String>) = core.moveViewed(key, from, to, changed)

    override suspend fun recordReview(key: ReviewKey, mark: ReviewMark) = core.recordReview(key, mark)

    override suspend fun forget(account: AccountId) = core.forget(account)
}

/** Starts the store's watch for signed-out accounts when a project opens. */
internal class LocalStateStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        (service<LocalStateStore>() as? LocalStateStoreImpl)?.start()
    }
}
