package org.willcodes.bitbrains.core.sync

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.model.ReviewKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The shortest time between two refreshes of one pull request's views when the IDE regains focus. */
internal val FOCUS_REFRESH_INTERVAL: Duration = 30.seconds

/** The shortest time between two activations that refresh anything, whatever pull requests they show. */
internal val FOCUS_REFRESH_GAP: Duration = 10.seconds

/** At most this many sessions are read again per activation. */
internal const val FOCUS_REFRESH_MAX_SESSIONS: Int = 2

/**
 * Keeps the pull requests the user is looking at current while they work, whatever the polling interval: when the IDE
 * regains focus, the sessions of the pull requests shown in front ([shown]: the selected tab of the activated window)
 * are read again (revalidating, so an unchanged part costs little). Each pull request at most once per [minInterval];
 * at most [maxSessions] per activation, and nothing at all within [minGap] of the last activation that read anything.
 * [nanoTime] is a monotonic clock in nanoseconds.
 */
internal class FocusRefresh(
    private val minInterval: Duration = FOCUS_REFRESH_INTERVAL,
    private val minGap: Duration = FOCUS_REFRESH_GAP,
    private val maxSessions: Int = FOCUS_REFRESH_MAX_SESSIONS,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val lastRefresh = ConcurrentHashMap<ReviewKey, Long>()
    private val lastActivation = AtomicLong(Long.MIN_VALUE)

    /**
     * The open sessions of [sessions] among [shown] that are due; each is counted as refreshed now. Sessions not open
     * are left alone: nothing is opened.
     */
    fun due(shown: Collection<ReviewKey>, sessions: PullRequestSessions): List<PullRequestSession> {
        val now = nanoTime()
        val last = lastActivation.get()
        if (last != Long.MIN_VALUE && now - last < minGap.inWholeNanoseconds) return emptyList()
        lastRefresh.values.removeIf { now - it >= minInterval.inWholeNanoseconds }
        val open = shown.distinct().mapNotNull { key -> sessions.find(key)?.let { key to it } }
        val chosen = open.filter { (key, _) ->
            val previous = lastRefresh[key]
            previous == null || now - previous >= minInterval.inWholeNanoseconds
        }.take(maxSessions)
        if (chosen.isEmpty() || !lastActivation.compareAndSet(last, now)) return emptyList()
        chosen.forEach { (key, _) -> lastRefresh[key] = now }
        return chosen.map { it.second }
    }

    /** Reads again the parts views have asked for of every session [due] names, together; returns when all are read. */
    suspend fun refresh(shown: Collection<ReviewKey>, sessions: PullRequestSessions) = coroutineScope {
        due(shown, sessions).forEach { session ->
            launch { session.refresh(session.startedParts(), bypassCache = false) }
        }
    }
}
