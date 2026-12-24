package org.willcodes.bitbrains.core.data.impl

import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import org.willcodes.bitbrains.core.data.ActionHolder
import org.willcodes.bitbrains.core.data.AgentActionEnd
import org.willcodes.bitbrains.core.data.AgentOutcome
import org.willcodes.bitbrains.core.data.ClosingOutcome
import org.willcodes.bitbrains.core.data.PullRequestActionRunner
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.settleClosing
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey

private val LOG = Logger.getInstance("bitbrains.core.data.actions")

/** [PullRequestActionRunner] in [scope]; [sessions] is looked up when used. */
internal class PullRequestActionRunnerCore(
    private val scope: CoroutineScope,
    private val sessions: () -> PullRequestSessions,
    private val settleEveryMillis: Long = SETTLE_EVERY_MILLIS,
    private val settleForMillis: Long = SETTLE_FOR_MILLIS,
) : PullRequestActionRunner {
    private val holders = MutableStateFlow<Map<ReviewKey, ActionHolder>>(emptyMap())
    override val running: StateFlow<Map<ReviewKey, ActionHolder>> = holders.asStateFlow()

    private val ends = MutableStateFlow<Map<ReviewKey, AgentActionEnd>>(emptyMap())
    override val ended: StateFlow<Map<ReviewKey, AgentActionEnd>> = ends.asStateFlow()

    /** Wakes the settling of each pull request held so, for [settleNow]. */
    private val wakes = ConcurrentHashMap<ReviewKey, Channel<Unit>>()

    override fun tryStart(key: ReviewKey, holder: ActionHolder): Boolean {
        while (true) {
            val all = holders.value
            val now = all[key]
            if (now != null && !(now.byUser && holder.byUser)) return false
            if (holders.compareAndSet(all, all + (key to holder))) {
                forget(key)
                return true
            }
        }
    }

    override fun finish(key: ReviewKey, holder: ActionHolder, end: AgentActionEnd?) {
        while (true) {
            val all = holders.value
            val now = all[key] ?: return
            if (now.agent != holder.agent) return
            // Before the holder goes, so there is no moment at which nothing is known of it; while it is there it counts
            // for more, and no other can take its place.
            if (end != null && !holder.byUser) ends.update { it + (key to end) }
            if (holders.compareAndSet(all, all - key)) return
        }
    }

    override fun forget(key: ReviewKey) {
        ends.update { it - key }
    }

    override fun settleNow(key: ReviewKey): Boolean {
        val holder = holders.value[key] ?: return false
        if (holder.byUser || !holder.settling) return false
        return wakes[key]?.trySend(Unit)?.isSuccess == true
    }

    /** Marks [key]'s settling holder as reading or not. */
    private fun reading(key: ReviewKey, settling: ActionHolder, reading: Boolean) {
        holders.update { all -> if (all[key]?.agent == settling.agent && all[key]?.settling == true) all + (key to settling.copy(reading = reading)) else all }
    }

    override fun holdUntilSettled(key: ReviewKey, holder: ActionHolder, expected: PullRequestState, askMergeTask: Boolean) {
        val settling = holder.copy(settling = true, reading = false)
        val wake = Channel<Unit>(Channel.CONFLATED)
        wakes[key] = wake
        holders.update { it + (key to settling) }
        scope.launch {
            var end = AgentActionEnd(holder, AgentOutcome.UNKNOWN)
            try {
                val started = TimeSource.Monotonic.markNow()
                while (started.elapsedNow() < settleForMillis.milliseconds) {
                    withTimeoutOrNull(settleEveryMillis) { wake.receive() }
                    reading(key, settling, true)
                    val outcome = try {
                        sessions().withSession(key) { settleClosing(it, expected, askMergeTask) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RuntimeException) {
                        LOG.warn("Reading a pull request again failed unexpectedly: ${e.javaClass.simpleName}")
                        ClosingOutcome.Unreadable
                    } finally {
                        reading(key, settling, false)
                    }
                    val known = when (outcome) {
                        ClosingOutcome.WentThrough -> AgentActionEnd(holder, AgentOutcome.DONE)
                        is ClosingOutcome.StillOpen -> AgentActionEnd(holder, AgentOutcome.FAILED, outcome.taskError)
                        ClosingOutcome.ClosedOtherwise -> AgentActionEnd(holder, AgentOutcome.CLOSED_OTHERWISE)
                        ClosingOutcome.StillMerging, ClosingOutcome.Unanswered, ClosingOutcome.Unreadable -> null
                    }
                    if (known != null) {
                        end = known
                        break
                    }
                }
            } finally {
                wakes.remove(key, wake)
                finish(key, settling, end)
            }
        }
    }

    companion object {
        const val SETTLE_EVERY_MILLIS: Long = 15_000

        /** How long at most an agent's merge or decline whose outcome is unknown keeps the pull request's slot. */
        const val SETTLE_FOR_MILLIS: Long = 3 * 60_000
    }
}

/** The project's [PullRequestActionRunner]. */
internal class PullRequestActionRunnerImpl(project: Project, scope: CoroutineScope) :
    PullRequestActionRunner by PullRequestActionRunnerCore(scope, { project.service<PullRequestSessions>() })
