package org.willcodes.bitbrains.ui.details.impl

import com.intellij.openapi.components.service
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.localstate.PullRequestLocalState
import org.willcodes.bitbrains.core.localstate.valueOrNull
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.ui.details.ChangedFileMarkers
import org.willcodes.bitbrains.ui.details.ChangedFileMarkersProvider
import org.willcodes.bitbrains.ui.details.DetailsSlotContext
import org.willcodes.bitbrains.ui.details.ViewedFileMarks
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Viewed marks kept by the local state store, and unresolved discussions counted from the comments the session has
 * read. A file is viewed while it is marked at the pull request's current source head.
 *
 * When the source head moves, the files changed between the commit a mark was made at and the new head are read once
 * per such commit: the marks of files that changed are dropped, the others move to the new head. Until that read
 * succeeds those files show as not viewed; a failed read is tried again after a pause, a few times. When the old commit
 * is gone (a force push), its marks are dropped.
 */
internal class LocalViewedFiles(
    private val scope: CoroutineScope,
    private val session: PullRequestSession,
    private val store: LocalStateStore,
    private val retryPauses: List<Duration> = RETRY_PAUSES,
) : ViewedFileMarks {
    private val key = session.key
    private val state = store.state(key)
    private val heads = session.details.map { it.lastValue?.source?.commitHash }.distinctUntilChanged()
    private val changed = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)

    /** The `from..to` comparisons read or being read, so each is read once. Guarded by itself. */
    private val compared = HashSet<String>()
    private val reads = Semaphore(MAX_PARALLEL_READS)

    override val changes: Flow<Unit> = changed

    init {
        scope.launch {
            combine(state, heads, session.comments, ::Triple).collect {
                changed.tryEmit(Unit)
                val head = it.second ?: return@collect
                it.first.valueOrNull?.let { known -> bringUpToDate(known, head) }
            }
        }
    }

    private fun head(): String? = session.details.value.lastValue?.source?.commitHash

    override val canMark: Boolean get() = head()?.let(CommitHashes::isValid) == true

    override fun isViewed(file: ChangedFile): Boolean = state.value.valueOrNull?.isViewedAt(file.path, head()) == true

    override fun unresolvedDiscussions(file: ChangedFile): Int =
        session.comments.value.lastValue.orEmpty().count { item ->
            val comment = (item as? ReviewComment.Published)?.comment ?: return@count false
            comment.parentId == null && !comment.deleted && comment.resolution == null && file.names(comment.anchor?.path ?: comment.filePath)
        }

    override fun setViewed(files: Collection<ChangedFile>, viewed: Boolean) {
        val head = head()?.takeIf(CommitHashes::isValid) ?: return
        val paths = files.map { it.path }.filter { it.isNotEmpty() }
        scope.launch { store.setViewed(key, paths, head, viewed) }
    }

    private fun bringUpToDate(known: PullRequestLocalState, head: String) {
        val stale = known.viewed.values.filter { !CommitHashes.sameCommit(it, head) }.distinct()
        for (from in stale) {
            val comparison = "$from..$head"
            if (!synchronized(compared) { compared.add(comparison) }) continue
            scope.launch { compare(from, head) }
        }
    }

    /**
     * Reads the files changed from [from] to [head] and moves the marks at [from] on. A read that fails is tried again
     * after each of [retryPauses], while [head] is still the head; after the last it waits for the next head.
     */
    private suspend fun compare(from: String, head: String) {
        var attempt = 0
        while (true) {
            val read = reads.withPermit { session.changesBetween(from, head) }
            when {
                read is BitbucketResult.Success -> {
                    val paths = read.value.files.flatMap { listOfNotNull(it.oldPath, it.newPath) }.toSet()
                    // A list cut short does not say which other files are unchanged, so no mark is moved on.
                    store.moveViewed(key, from, head, if (read.value.cutShort) paths + markedAt(from) else paths)
                    return
                }
                read is BitbucketResult.Failure && read.error is BitbucketError.NotFound -> {
                    // The commit the marks were made at is gone; nothing says which files are unchanged.
                    store.moveViewed(key, from, head, markedAt(from))
                    return
                }
            }
            val pause = retryPauses.getOrNull(attempt++) ?: return
            delay(pause)
            if (!CommitHashes.sameCommit(head(), head)) return
        }
    }

    /** The paths of the files marked as viewed at commit [from]. */
    private fun markedAt(from: String): Set<String> =
        state.value.valueOrNull?.viewed.orEmpty().filterValues { CommitHashes.sameCommit(it, from) }.keys

    companion object {
        /** How many comparisons are read at once. */
        const val MAX_PARALLEL_READS: Int = 2

        /** The pauses before a failed comparison is read again. */
        val RETRY_PAUSES: List<Duration> = listOf(5.seconds, 30.seconds, 2.minutes)
    }
}
/** Gives every details view the viewed marks of the local state store. */
internal class LocalViewedFilesProvider : ChangedFileMarkersProvider {
    override fun create(scope: CoroutineScope, context: DetailsSlotContext): ChangedFileMarkers =
        LocalViewedFiles(scope, context.session, service<LocalStateStore>())
}
