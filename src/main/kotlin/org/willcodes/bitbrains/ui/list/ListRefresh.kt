package org.willcodes.bitbrains.ui.list

import kotlinx.coroutines.delay

/** The time source of the list: what time it is, and waiting. Replaced in tests by a clock they advance by hand. */
internal interface ListClock {
    /** A monotonic time in milliseconds, comparable only with other readings of the same clock. */
    fun nowMillis(): Long

    /** Suspends for [millis] milliseconds of this clock's time. */
    suspend fun sleep(millis: Long)

    /** The real clock. */
    object System : ListClock {
        override fun nowMillis(): Long = java.lang.System.nanoTime() / 1_000_000

        override suspend fun sleep(millis: Long) = delay(millis)
    }
}

/** Why the list is refreshed. */
internal enum class RefreshTrigger {
    /** The user asked: always runs and bypasses the response cache. */
    MANUAL,

    /** The tool window was shown, the list tab selected or the IDE regained focus: rate-limited, revalidates the cache. */
    AUTOMATIC,
}

/**
 * Decides whether a refresh of the list runs and how. Nothing runs while [canLoad] is false (no target, or no
 * signed-in account), and such a refresh does not count. A manual refresh otherwise always runs and bypasses the
 * response cache; an automatic one runs only when no refresh (of either kind) started in the last
 * [minAutomaticIntervalMillis], and revalidates cached responses instead of bypassing them. Safe for concurrent use.
 */
internal class ListRefresher(
    private val clock: ListClock,
    private val canLoad: () -> Boolean,
    private val minAutomaticIntervalMillis: Long = MIN_AUTOMATIC_INTERVAL_MILLIS,
    private val refresh: suspend (bypassCache: Boolean) -> Unit,
) {
    private val lock = Any()
    private var lastStart: Long? = null

    /** Runs a refresh for [trigger] unless nothing can load or the rate limit refuses it; returns whether it ran. */
    suspend fun refresh(trigger: RefreshTrigger): Boolean {
        val run = synchronized(lock) {
            val now = clock.nowMillis()
            val last = lastStart
            val allowed = canLoad() && (trigger == RefreshTrigger.MANUAL || last == null || now - last >= minAutomaticIntervalMillis)
            if (allowed) lastStart = now
            allowed
        }
        if (run) refresh(trigger == RefreshTrigger.MANUAL)
        return run
    }

    companion object {
        /** At most one automatic refresh per minute. */
        const val MIN_AUTOMATIC_INTERVAL_MILLIS: Long = 60_000
    }
}
