package org.willcodes.bitbrains.core.drafts.impl

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.model.ReviewKey
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps the drafts of every open pull request session in step with its code: whenever a session's details show a
 * new source commit, or its drafts change, publishes left unsettled are settled (see [PublishReconciler]) and then
 * the drafts are re-mapped (see [DraftRemapping]), off the UI thread. A publish record too recent to be given up
 * on is looked at again once it is old enough.
 *
 * It watches sessions without holding them: a session is looked at only while its key is open, so watching never
 * keeps a session alive.
 */
internal class DraftSessionWatching(
    private val scope: CoroutineScope,
    private val env: DraftsEnvironment,
    private val remapping: DraftRemapping = DraftRemapping(),
    private val reconciler: PublishReconciler = PublishReconciler(clock = env::now),
) {
    private val started = AtomicBoolean(false)
    private val watchers = HashMap<ReviewKey, Job>()

    /** Starts watching; later calls do nothing. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch(env.workDispatcher) {
            env.sessions().open.collect { keys -> onOpenKeys(keys) }
        }
    }

    private fun onOpenKeys(keys: Set<ReviewKey>) = synchronized(watchers) {
        (watchers.keys - keys).forEach { watchers.remove(it)?.cancel() }
        (keys - watchers.keys).forEach { key -> watchers[key] = scope.launch(env.workDispatcher) { watch(key) } }
    }

    private suspend fun watch(key: ReviewKey) {
        val store = env.store() ?: return
        val sessions = env.sessions()
        // Only an open session is watched; it is not kept alive for that.
        val session = sessions.find(key) ?: return
        val again = MutableStateFlow(0)
        coroutineScope {
            var lookAgain: Job? = null
            combine(currentPullRequest(session), store.drafts(key), again) { pullRequest, _, _ -> pullRequest }
                .conflate()
                .collect { pullRequest ->
                    try {
                        // Settled before anything moves, on every pass while a publish of this pull request is unsettled.
                        reconciler.reconcile(store, session)
                        remapping.remap(store, session, pullRequest)
                        val at = reconciler.lookAgainAt(store.interruptedPublishes(key))
                        lookAgain?.cancel()
                        lookAgain = at?.let { scheduleAgain(it, again) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RuntimeException) {
                        DRAFTS_LOG.warn("Drafts of $key could not be brought up to date: ${e.javaClass.simpleName}")
                    }
                }
        }
    }

    /** Starts another pass at [at]. */
    private fun CoroutineScope.scheduleAgain(at: Instant, again: MutableStateFlow<Int>): Job = launch {
        val wait = Duration.between(env.now(), at).toMillis().coerceAtLeast(0)
        env.sleep(wait.milliseconds + 1.seconds)
        again.update { it + 1 }
    }

    private fun currentPullRequest(session: PullRequestSession) = session.details
        .map { (it as? LoadingState.Loaded)?.value }
        .filterNotNull()
        .distinctUntilChangedBy { it.source.commitHash }
}

/** The project service. */
internal class DraftSessionWatcher(project: Project, scope: CoroutineScope) {
    private val watching = DraftSessionWatching(scope, PlatformDraftsEnvironment(project))

    /** Starts watching the project's pull request sessions. */
    fun start() = watching.start()
}

/** Starts the watcher when a project opens. */
internal class DraftsStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        project.service<DraftSessionWatcher>().start()
    }
}
