package org.willcodes.bitbrains.core.api.impl

import org.willcodes.bitbrains.core.model.PullRequest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The merged pull requests of merges Bitbucket finished at once, keyed by the task id handed out for them, until
 * their status is read. Kept per account, so every client of the account can read them. Bounded: an entry is
 * dropped when it is read, when it is older than [maxAge], or when more than [capacity] are kept (oldest first).
 * [nanoTime] is the clock, replaceable in tests.
 */
internal class CompletedMerges(
    private val capacity: Int = 32,
    private val maxAge: Duration = 15.minutes,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private class Entry(val storedAt: Long, val pullRequest: PullRequest)

    private val entries = LinkedHashMap<String, Entry>()

    /** Keeps [merged] as the outcome of [taskId]. */
    fun put(taskId: String, merged: PullRequest): Unit = synchronized(entries) {
        dropExpired()
        entries[taskId] = Entry(nanoTime(), merged)
        while (entries.size > capacity) entries.remove(entries.keys.first())
    }

    /** The outcome of [taskId], removed as it is read; null when unknown, already read or expired. */
    fun take(taskId: String): PullRequest? = synchronized(entries) {
        dropExpired()
        entries.remove(taskId)?.pullRequest
    }

    /** How many outcomes are kept, for tests. */
    val size: Int get() = synchronized(entries) { entries.size }

    private fun dropExpired() {
        val now = nanoTime()
        entries.values.removeIf { now - it.storedAt > maxAge.inWholeNanoseconds }
    }
}
