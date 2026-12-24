package org.willcodes.bitbrains.ui.timeline.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.isTooLargeRead
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.getOrNull
import org.willcodes.bitbrains.ui.timeline.SnippetState
import org.willcodes.bitbrains.ui.timeline.TimelineError
import kotlin.time.Duration.Companion.seconds

/** Where a code thread's snippet comes from. */
internal sealed interface SnippetSource {
    /** The pull request's diff as it is now, at source head [head] (null while unknown). */
    data class Current(val head: String?) : SnippetSource

    /**
     * The code the thread was written on: the diff the pull request showed when its source was at commit [source] and
     * its destination at commit [destination], from their merge base.
     */
    data class WrittenOn(val source: String, val destination: String) : SnippetSource

    /** Nothing to read: the thread is outdated and Bitbucket did not say which commits it was written on. */
    data object None : SnippetSource
}

/** A snippet to show: [anchor]'s lines, from [source]. */
internal data class SnippetKey(val anchor: CommentAnchor, val source: SnippetSource)

/**
 * Loads code thread snippets from the session's diffs, off the UI thread and only when asked ([load]): threads not
 * yet shown cost nothing. One file's diff is read once for every thread on it, at most [parallelReads] reads run at a
 * time, and at most [maxDiffs] diffs are kept. A diff too large to read gives [SnippetState.TooLarge]; one Bitbucket
 * did not find, or that does not hold a thread's lines, gives [SnippetState.NotFound]; any other failed read gives
 * [SnippetState.Failed], and is read again when asked for again.
 */
internal class SnippetLoader(
    private val scope: CoroutineScope,
    private val session: PullRequestSession,
    parallelReads: Int = 3,
    private val maxDiffs: Int = 64,
) {
    private val permits = Semaphore(parallelReads)
    private val lock = Any()
    private val diffs = lru<DiffKey, Deferred<BitbucketResult<String>>>(maxDiffs)

    private data class DiffKey(val paths: List<String>, val source: SnippetSource)

    /**
     * Reads [key]'s snippet and gives its state to [deliver] once, from a background thread; returns at once. The
     * paths to read are worked out first, so a read slot is taken only for the read itself.
     */
    fun load(key: SnippetKey, deliver: (SnippetState) -> Unit) {
        if (key.source == SnippetSource.None) {
            deliver(SnippetState.NotFound)
            return
        }
        scope.launch(Dispatchers.Default) {
            val paths = pathsOf(key.anchor)
            val state = when (val diff = diffOf(DiffKey(paths, key.source)).await()) {
                is BitbucketResult.Failure -> when {
                    diff.error.isTooLargeRead -> SnippetState.TooLarge
                    diff.error is BitbucketError.NotFound -> SnippetState.NotFound
                    else -> SnippetState.Failed(TimelineError.of(diff.error))
                }
                else -> diff.getOrNull()?.let { DiffSnippets.snippet(it, key.anchor) }?.let { SnippetState.Loaded(it) } ?: SnippetState.NotFound
            }
            deliver(state)
        }
    }

    /** The read of [key]'s diff, shared by every thread on those paths; a failed read is forgotten, so a later thread tries again. */
    private fun diffOf(key: DiffKey): Deferred<BitbucketResult<String>> = synchronized(lock) {
        diffs[key]?.let { return it }
        val read = CompletableDeferred<BitbucketResult<String>>()
        diffs[key] = read
        scope.launch(Dispatchers.Default) {
            val result = permits.withPermit {
                when (val source = key.source) {
                    is SnippetSource.Current -> session.diff(key.paths)
                    is SnippetSource.WrittenOn -> session.diffAsOf(source.source, source.destination, key.paths)
                    SnippetSource.None -> BitbucketResult.failure(BitbucketError.NotFound())
                }
            }
            if (result is BitbucketResult.Failure) synchronized(lock) { if (diffs[key] === read) diffs.remove(key) }
            read.complete(result)
        }.invokeOnCompletion { cause -> if (cause != null) read.completeExceptionally(cause) }
        read
    }

    /**
     * The paths to read [anchor]'s diff with: both paths of the pull request's file that holds the anchor (its path on
     * the anchor's side), or else of the file that has the anchor's path as either, as a diff of one path of a renamed
     * file loses the rename; the anchor's path alone when no such file is known. Waits a little for the pull request's
     * files while they have not loaded yet.
     */
    private suspend fun pathsOf(anchor: CommentAnchor): List<String> {
        val changes = session.changes.value.lastValue
            ?: withTimeoutOrNull(CHANGES_WAIT) { session.changes.first { it !is LoadingState.Loading || it.lastValue != null } }?.lastValue
        val files = changes?.files.orEmpty()
        val file = files.firstOrNull { it.holds(anchor) } ?: files.firstOrNull { it.names(anchor.path) } ?: return listOf(anchor.path)
        return listOfNotNull(file.oldPath, file.newPath).distinct()
    }

    private fun <K, V> lru(capacity: Int): LinkedHashMap<K, V> = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > capacity
    }
}

/** How long a snippet's read waits for the pull request's files, before reading with the thread's path alone. */
private val CHANGES_WAIT = 10.seconds
