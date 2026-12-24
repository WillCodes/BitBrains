package org.willcodes.bitbrains.git.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.RepoRef
import java.util.concurrent.ConcurrentHashMap

/** A branch as the cache knows it: its git root, the Bitbucket repository and the branch's name there. */
internal data class BranchKey(val root: String, val repository: RepoRef, val branch: String)

/**
 * The open pull requests of branches, read through [lookup] in [scope]. Readers never wait: [cached] returns what is
 * known (null while unknown) and [request] starts at most one lookup per branch, and only for a branch not known or
 * marked out of date by [invalidateAll]; an out-of-date value is still returned until the new one replaces it.
 * [onChange] is called after each lookup that changed what is known. A failed lookup ([lookup] returning null)
 * keeps nothing; the branch is tried again on a request made [retryAfterFailureMillis] or more later (by [now]), so
 * a view asking on every repaint does not turn a failure into a stream of requests.
 */
internal class BranchPullRequestCache(
    private val scope: CoroutineScope,
    private val lookup: suspend (BranchKey) -> List<PullRequest>?,
    private val onChange: () -> Unit,
    private val retryAfterFailureMillis: Long = 60_000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val failedAt = ConcurrentHashMap<BranchKey, Long>()
    private val known = ConcurrentHashMap<BranchKey, List<PullRequest>>()
    private val stale = ConcurrentHashMap.newKeySet<BranchKey>()
    private val running = ConcurrentHashMap<BranchKey, Job>()
    @Volatile private var generation = 0

    /** The open pull requests of [key] when known. */
    fun cached(key: BranchKey): List<PullRequest>? = known[key]

    /** Looks [key] up unless it is known and up to date, or already being looked up; returns at once. */
    fun request(key: BranchKey) {
        if (known.containsKey(key) && key !in stale) return
        failedAt[key]?.let { if (now() - it < retryAfterFailureMillis) return }
        val started = generation
        var created: Job? = null
        running.computeIfAbsent(key) {
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val found = lookup(key)
                    if (started == generation) {
                        if (found == null) failedAt[key] = now()
                        else {
                            failedAt.remove(key)
                            stale.remove(key)
                            if (known.put(key, found) != found) onChange()
                        }
                    }
                } finally {
                    coroutineContext[Job]?.let { running.remove(key, it) }
                }
            }.also { created = it }
        }
        created?.start()
    }

    /**
     * Marks everything out of date, so the next [request] of each branch reads it again while [cached] keeps returning
     * the old value; lookups already running are discarded.
     */
    fun invalidateAll() {
        discardRunning()
        stale.addAll(known.keys)
    }

    /** Forgets everything, as when the repository or account changes; lookups already running are discarded. */
    fun clear() {
        discardRunning()
        stale.clear()
        if (known.isNotEmpty()) {
            known.clear()
            onChange()
        }
    }

    private fun discardRunning() {
        generation++
        running.values.forEach { it.cancel() }
        running.clear()
        failedAt.clear()
    }
}
