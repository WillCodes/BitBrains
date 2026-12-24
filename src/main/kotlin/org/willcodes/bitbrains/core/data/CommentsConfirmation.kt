package org.willcodes.bitbrains.core.data

import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.EntityId
import java.util.IdentityHashMap

/**
 * What placing a published thread on code relies on: its anchor, whether it is outdated, and the commits it was
 * written on. A confirmation records these as it read them.
 */
internal data class ThreadRecord(val anchor: CommentAnchor?, val outdated: Boolean, val source: String?, val destination: String?) {
    companion object {
        /** The records of the published threads in [items] (their first comments), by thread id. */
        fun of(items: List<ReviewComment>): Map<EntityId, ThreadRecord> =
            items.filterIsInstance<ReviewComment.Published>().map { it.comment }.filter { !it.isReply }.associate { comment ->
                comment.entityId to ThreadRecord(comment.anchor, comment.outdated, comment.sourceRevision, comment.destinationRevision)
            }
    }
}

/**
 * What a confirmation found: the comments it read belong to source head [head], with these [records] of their
 * published threads.
 */
internal data class ConfirmedComments(val head: String, val records: Map<EntityId, ThreadRecord>)

/**
 * Which source head a session's comments were read at. Bitbucket gives a thread's new-side lines at the source head
 * the comments are read at, and the comments say nothing of which head that was; a confirmation notes the head the
 * details show, reads the comments again, then the details again, and records the comments as belonging to that
 * head when the details still show it.
 *
 * A confirmation runs when it is first held, when the head changes, and when a published thread is new or has other
 * values than recorded (drafts, bodies, replies and resolution do not count). A failed one is tried again after a
 * pause that doubles each time, sooner on [retryNow] or when what it compares changes.
 */
internal interface CommentsConfirmation {
    /** What the last successful confirmation found, null before one succeeded. */
    val confirmed: StateFlow<ConfirmedComments?>

    /** True after a confirmation failed, until one succeeds. */
    val failed: StateFlow<Boolean>

    /** Runs a confirmation now: the one waiting after a failure, or one more when none is due. */
    fun retryNow()
}

/**
 * The confirmations of sessions, one per session however many hold it, running in [scope] while held: a session's
 * confirmation starts with its first holder and stops when the last holder's scope ends. A failed confirmation first
 * waits [retryFirstMs] before trying again.
 */
internal class CommentsConfirmations(
    private val scope: CoroutineScope,
    private val retryFirstMs: Long = RETRY_FIRST_MS,
) {
    private class Running(val confirmation: SessionConfirmation, var job: Job?, var holders: Int)

    private val lock = Any()
    private val running = IdentityHashMap<PullRequestSession, Running>()

    /** The confirmation of [session], held until [holder] ends. */
    fun hold(session: PullRequestSession, holder: CoroutineScope): CommentsConfirmation {
        val (entry, started) = synchronized(lock) {
            val current = running[session]
            if (current != null) {
                current.holders++
                current to false
            } else {
                Running(SessionConfirmation(session, retryFirstMs), null, 1).also { running[session] = it } to true
            }
        }
        if (started) entry.job = scope.launch { entry.confirmation.run() }
        holder.coroutineContext.job.invokeOnCompletion { release(session, entry) }
        return entry.confirmation
    }

    /** Has a held confirmation of [session] run now; false when none is held. */
    fun retryNow(session: PullRequestSession): Boolean {
        val entry = synchronized(lock) { running[session] } ?: return false
        entry.confirmation.retryNow()
        return true
    }

    private fun release(session: PullRequestSession, entry: Running) {
        val stop = synchronized(lock) {
            entry.holders--
            (entry.holders == 0 && running[session] === entry).also { if (it) running.remove(session) }
        }
        if (stop) entry.job?.cancel()
    }

    companion object {
        /** The first pause before a failed confirmation is tried again; it doubles up to [RETRY_MAX_MS]. */
        const val RETRY_FIRST_MS: Long = 1_000L
        private const val RETRY_MAX_MS = 60_000L

        /** How many confirmations may run back to back before the next waits [SETTLE_MS] for changes to settle. */
        private const val MAX_IMMEDIATE_RECHECKS = 3
        private const val SETTLE_MS = 500L

        private val LOG = Logger.getInstance("bitbrains.core.data")
    }

    private class SessionConfirmation(private val session: PullRequestSession, private val retryFirstMs: Long) : CommentsConfirmation {
        private val mutableConfirmed = MutableStateFlow<ConfirmedComments?>(null)
        override val confirmed: StateFlow<ConfirmedComments?> = mutableConfirmed.asStateFlow()

        private val mutableFailed = MutableStateFlow(false)
        override val failed: StateFlow<Boolean> = mutableFailed.asStateFlow()

        private val retry = Channel<Unit>(Channel.CONFLATED)

        override fun retryNow() {
            retry.trySend(Unit)
        }

        private enum class Outcome { CONFIRMED, CHANGED, FAILED }

        /** What a confirmation compares against: the head the details show and the records of the published threads. */
        private data class Snapshot(val head: String?, val records: Map<EntityId, ThreadRecord>)

        private fun snapshot() =
            Snapshot(session.details.value.lastValue?.source?.commitHash, ThreadRecord.of(session.comments.value.lastValue.orEmpty()))

        /** True when the last confirmation no longer covers what the session shows. */
        private fun stale(): Boolean {
            val last = mutableConfirmed.value ?: return true
            val now = snapshot()
            if (now.head != null && !CommitHashes.sameCommit(now.head, last.head)) return true
            return now.records.any { (id, record) -> last.records[id] != record }
        }

        suspend fun run() = coroutineScope {
            val wake = Channel<Unit>(Channel.CONFLATED)
            launch { session.details.collect { wake.trySend(Unit) } }
            launch { session.comments.collect { wake.trySend(Unit) } }
            var force = true
            var failures = 0
            var reruns = 0
            while (true) {
                val asked = select {
                    wake.onReceive { false }
                    retry.onReceive { true }
                }
                if (asked) force = true
                if (!force && !stale()) {
                    reruns = 0
                    continue
                }
                force = false
                // Bounded so changes that keep landing cannot keep the check running back to back.
                if (++reruns > MAX_IMMEDIATE_RECHECKS) {
                    delay(SETTLE_MS)
                    reruns = 0
                }
                // A request to try again made before this check is answered by it.
                retry.tryReceive()
                when (confirm()) {
                    Outcome.CONFIRMED -> {
                        failures = 0
                        mutableFailed.value = false
                    }
                    Outcome.CHANGED -> force = true
                    Outcome.FAILED -> {
                        failures++
                        force = true
                        mutableFailed.value = true
                        val pause = (retryFirstMs shl (failures - 1).coerceAtMost(10)).coerceAtMost(RETRY_MAX_MS)
                        // Ended early only by a change of what the check compares, not by the check's own reads.
                        val before = snapshot()
                        withTimeoutOrNull(pause) {
                            // Or by a request to try again now.
                            while (true) {
                                val done = select {
                                    retry.onReceive { true }
                                    wake.onReceive { snapshot() != before }
                                }
                                if (done) break
                            }
                        }
                        reruns = 0
                    }
                }
                // Whatever arrived during the check is looked at again (and may need no check at all).
                wake.trySend(Unit)
            }
        }

        /**
         * One confirmation: notes the head the details show (reading them first when none are shown or they failed), reads the comments and then the details again with
         * reads sent after that, and records the comments as belonging to that head when they loaded and the details
         * still show it.
         */
        private suspend fun confirm(): Outcome = try {
            val state = session.details.first { it !is LoadingState.Loading || it.lastValue != null }
            // Details that failed count as not shown, even with an earlier value: they are read first, so they never
            // stay failed because the comments' read fails.
            val shown = state.takeIf { it !is LoadingState.Failed }?.lastValue
            if (shown == null) session.readAgain(setOf(SessionPart.DETAILS))
            val head = (shown ?: (session.details.value as? LoadingState.Loaded)?.value)?.source?.commitHash
            if (head == null) {
                Outcome.FAILED
            } else {
                session.readAgain(setOf(SessionPart.COMMENTS))
                val comments = session.comments.value
                if (comments !is LoadingState.Loaded) {
                    Outcome.FAILED
                } else {
                    session.readAgain(setOf(SessionPart.DETAILS))
                    val now = session.details.value
                    when {
                        now !is LoadingState.Loaded -> Outcome.FAILED
                        !CommitHashes.sameCommit(now.value.source.commitHash, head) -> Outcome.CHANGED
                        else -> {
                            mutableConfirmed.value = ConfirmedComments(head, ThreadRecord.of(comments.value))
                            Outcome.CONFIRMED
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("Confirming the comments' source head failed (${e.javaClass.simpleName})")
            Outcome.FAILED
        }
    }
}
