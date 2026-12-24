package org.willcodes.bitbrains.core.data.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.api.CachePolicy
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.failedWith
import org.willcodes.bitbrains.core.data.reloading
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import kotlin.coroutines.coroutineContext

/** How often a load is repeated because local changes kept landing while it ran. */
internal const val MAX_LOAD_ATTEMPTS = 4

/**
 * One independently loaded piece of state, with these rules:
 *
 * - **Coalescing.** A load request joins the load already running when that one reads at least as freshly
 *   (a cache-bypassing load satisfies any request; a normal load satisfies only normal requests).
 * - **Newest wins.** Every load and every local change takes a version when it starts; a result is shown only
 *   when nothing newer has been shown, so a slow older response never replaces a newer one.
 * - **Server state wins over a race.** When a local change (from a mutation's response) lands while a load is
 *   running, that load's result is dropped and the load runs again, so the part ends in Bitbucket's state.
 *   [invalidate] does the same without a local change, after a mutation whose effects only a read shows.
 * - **Always settles.** When the last load ends without its result shown, the part still leaves Loading.
 *
 * Loads run in [scope]; cancelling it stops them. [onChange] is called, under this part's lock, after every change
 * of [state].
 */
internal class PartState<T>(
    private val scope: CoroutineScope,
    private val onChange: () -> Unit = {},
    private val load: suspend (ReadOptions) -> BitbucketResult<T>,
) {
    private val lock = Any()
    private val mutableState = MutableStateFlow<LoadingState<T>>(LoadingState.INITIAL)

    val state: StateFlow<LoadingState<T>> get() = mutableState

    // Guarded by lock.
    private var versions = 0L
    private var shownVersion = 0L
    private var localChangeVersion = 0L
    private var invalidatedVersion = 0L
    private var running: Job? = null
    private var runningFresh = false
    private var closed = false

    /** Loads with [options] (or joins a load that satisfies them) and returns when it has finished. */
    suspend fun reload(options: ReadOptions) {
        request(options).join()
    }

    /** Starts a load with [options], or returns the running load that satisfies them. Does nothing once closed. */
    fun request(options: ReadOptions): Job = synchronized(lock) {
        if (closed) return Job().apply { complete() }
        val fresh = options.cache == CachePolicy.BYPASS
        running?.takeIf { it.isActive && (runningFresh || !fresh) }?.let { return it }
        val job = scope.launch(start = CoroutineStart.LAZY) { runLoad(options) }
        running = job
        runningFresh = fresh
        set(mutableState.value.reloading())
        job.start()
        job
    }

    /**
     * Marks what a running load may have read as out of date, because Bitbucket's state changed: a load already
     * running reads again before it finishes, so joining it gives the state after the change. Each invalidation
     * costs a running load at most one more read, however many reads it already made.
     */
    fun invalidate(): Unit = synchronized(lock) {
        invalidatedVersion = ++versions
    }

    /**
     * Applies a local change computed by [transform] from the current value (null when none was loaded yet); a
     * null result leaves the value as it is. Either way, loads already running are re-run when they finish so
     * that the server's state wins. Returns true when the value changed.
     */
    fun change(transform: (T?) -> T?): Boolean = synchronized(lock) {
        val version = ++versions
        localChangeVersion = version
        val updated = transform(mutableState.value.lastValue) ?: return false
        shownVersion = version
        set(
            when (val current = mutableState.value) {
                is LoadingState.Loading -> LoadingState.Loading(updated)
                is LoadingState.Loaded -> LoadingState.Loaded(updated)
                is LoadingState.Failed -> LoadingState.Failed(current.error, updated)
            },
        )
        true
    }

    /** Shows [error], keeping the value unless [dropValue]; newer than anything running. */
    fun fail(error: BitbucketError, dropValue: Boolean = false): Unit = synchronized(lock) {
        shownVersion = ++versions
        set(LoadingState.Failed(error, if (dropValue) null else mutableState.value.lastValue))
    }

    /**
     * Stops accepting loads; a load already running shows nothing more. A part still loading fails with
     * `Unauthorized`, keeping its value, since nothing will finish the load; otherwise the state stays as it is.
     */
    fun close(): Unit = synchronized(lock) {
        closed = true
        running = null
        val current = mutableState.value
        if (current is LoadingState.Loading) {
            shownVersion = ++versions
            set(LoadingState.Failed(BitbucketError.Unauthorized(), current.lastValue))
        }
    }

    private suspend fun runLoad(options: ReadOptions) {
        val self = coroutineContext.job
        var latest: BitbucketResult<T>? = null
        try {
            var attempt = 0
            while (true) {
                val version = synchronized(lock) { ++versions }
                val result = load(options)
                latest = result
                val again = synchronized(lock) {
                    // A read made after an invalidation is newer than it, so only a further invalidation repeats it.
                    val invalidated = invalidatedVersion > version
                    val changedMeanwhile = localChangeVersion > version && attempt < MAX_LOAD_ATTEMPTS - 1
                    when {
                        closed -> false
                        // Bitbucket's state changed after this load started, so the response may predate the
                        // change. Read again, unless a load started after the change has already been shown.
                        invalidated && shownVersion <= invalidatedVersion -> true
                        changedMeanwhile -> shownVersion <= localChangeVersion
                        invalidated -> false
                        version > shownVersion -> {
                            shownVersion = version
                            show(result)
                            false
                        }
                        else -> false
                    }
                }
                if (!again) return
                attempt++
            }
        } finally {
            synchronized(lock) {
                if (running === self) {
                    running = null
                    settle(latest)
                }
            }
        }
    }

    /**
     * Ends a Loading state left behind when the last load's result was not shown (local changes kept landing):
     * the locally changed value stands, or the result is shown when there is no value. Call under the lock.
     */
    private fun settle(latest: BitbucketResult<T>?) {
        val current = mutableState.value
        if (closed || current !is LoadingState.Loading) return
        val value = current.lastValue
        when {
            value != null -> set(LoadingState.Loaded(value))
            latest != null -> show(latest)
        }
    }

    private fun show(result: BitbucketResult<T>) {
        set(
            when (result) {
                is BitbucketResult.Success -> LoadingState.Loaded(result.value)
                is BitbucketResult.Failure -> mutableState.value.failedWith(result.error)
            },
        )
    }

    private fun set(value: LoadingState<T>) {
        mutableState.value = value
        onChange()
    }
}