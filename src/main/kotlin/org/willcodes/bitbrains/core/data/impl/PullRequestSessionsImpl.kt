package org.willcodes.bitbrains.core.data.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.data.CommentsConfirmations
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.usableAccounts
import org.willcodes.bitbrains.core.model.ReviewKey
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How long a session outlives its last holder, so closing and reopening a view reuses it. */
internal val SESSION_GRACE_PERIOD: Duration = 30.seconds

/**
 * The registry of open sessions. See [PullRequestSessions] for the contract.
 *
 * - Holders are counted per key; when the last one completes, the session is disposed after [gracePeriod]
 *   unless it is acquired again meanwhile.
 * - Accounts are watched from the first acquisition on: when a session's account signs out (leaves the
 *   registry), the session is disposed at once and replaced on the next acquisition. An account that needs to
 *   sign in again keeps its sessions: their calls fail with `Unauthorized` until it is usable again, and then
 *   the parts that failed as `Unauthorized` load again on their own.
 * - [confirmations] hold one confirmation per session; when the account is usable again, a held confirmation reads
 *   the details and the comments again and the session reloads only its other parts.
 * - Acquiring for an account that is not signed in returns a session that is already disposed, whose parts all
 *   fail with `Unauthorized`; it is not registered.
 */
internal class PullRequestSessionsCore(
    private val scope: CoroutineScope,
    private val env: DataEnvironment,
    private val gracePeriod: Duration = SESSION_GRACE_PERIOD,
    private val mergePolling: MergePolling = MergePolling(),
) : PullRequestSessions {
    private class Entry(val session: PullRequestSessionImpl) {
        var holders = 0
        var expiry: Job? = null
    }

    private val lock = Any()
    private val entries = HashMap<ReviewKey, Entry>()
    private val openKeys = MutableStateFlow<Set<ReviewKey>>(emptySet())
    private val watching = AtomicBoolean(false)

    override val open: StateFlow<Set<ReviewKey>> get() = openKeys

    override val confirmations: CommentsConfirmations = CommentsConfirmations(scope)

    override fun find(key: ReviewKey): PullRequestSession? = synchronized(lock) { entries[key]?.session }

    override fun acquire(key: ReviewKey, holder: CoroutineScope): PullRequestSession {
        val holderJob = requireNotNull(holder.coroutineContext[Job]) { "A holder scope must have a job" }
        watchAccounts()
        var created = false
        val entry = synchronized(lock) {
            // Checked under the lock, so a sign-out cannot slip between the check and the registration.
            val account = env.accountRegistry().find(key.account) ?: return signedOutSession(key)
            val entry = entries.getOrPut(key) {
                created = true
                Entry(PullRequestSessionImpl(key, scope, env, account.user, mergePolling, account.capabilities))
            }
            entry.holders++
            entry.expiry?.cancel()
            entry.expiry = null
            publishOpen()
            entry
        }
        if (created) entry.session.start()
        holderJob.invokeOnCompletion { release(key, entry) }
        return entry.session
    }

    override suspend fun <T> withSession(key: ReviewKey, block: suspend (PullRequestSession) -> T): T {
        val holder = Job()
        try {
            return block(acquire(key, CoroutineScope(holder)))
        } finally {
            holder.complete()
        }
    }

    private fun signedOutSession(key: ReviewKey): PullRequestSession =
        PullRequestSessionImpl(key, scope, env, initialUser = null, mergePolling).also { it.dispose(signedOut = true) }

    private fun release(key: ReviewKey, entry: Entry) = synchronized(lock) {
        if (entries[key] !== entry) return@synchronized
        entry.holders--
        if (entry.holders == 0) {
            entry.expiry = scope.launch {
                env.delay(gracePeriod)
                expire(key, entry)
            }
        }
    }

    private fun expire(key: ReviewKey, entry: Entry) = synchronized(lock) {
        if (entries[key] === entry && entry.holders == 0) {
            entries.remove(key)
            // Disposed before [open] drops it, so a session that has left [open] is always disposed.
            entry.session.dispose(signedOut = false)
            publishOpen()
        }
    }

    private fun watchAccounts() {
        if (!watching.compareAndSet(false, true)) return
        scope.launch {
            env.accountRegistry().accounts.collect(::onAccounts)
        }
    }

    private fun onAccounts(accounts: List<BitbucketAccount>) {
        val byId = accounts.associateBy { it.id }
        val usableAgain = synchronized(lock) {
            val gone = entries.filterKeys { it.account !in byId }
            gone.forEach { (key, entry) ->
                entries.remove(key)
                entry.expiry?.cancel()
                // Disposed before [open] drops it, so a session that has left [open] is always disposed.
                entry.session.dispose(signedOut = true)
            }
            entries.forEach { (key, entry) -> entry.session.updateUser(byId[key.account]?.user) }
            if (gone.isNotEmpty()) publishOpen()
            // Only parts that failed as unauthorized are reloaded, so this is cheap for every change of the list,
            // and an intermediate status that the flow skipped cannot leave a part failed.
            val active = usableAccounts(accounts)
            entries.filterKeys { it.account in active }.values.toList()
        }
        usableAgain.forEach { entry ->
            // A held confirmation reads the refused details or comments again itself: they are not read twice. A
            // session with nothing refused there sends no request.
            val refused = entry.session.unauthorizedParts() intersect CONFIRMED_PARTS
            val confirming = refused.isNotEmpty() && confirmations.retryNow(entry.session)
            entry.session.reloadUnauthorized(if (confirming) refused else emptySet())
        }
    }

    private fun publishOpen() {
        openKeys.value = entries.keys.toSet()
    }
}

/** The project service. */
internal class PullRequestSessionsImpl(scope: CoroutineScope) :
    PullRequestSessions by PullRequestSessionsCore(scope, PlatformDataEnvironment)

/** The parts a confirmation reads itself. */
private val CONFIRMED_PARTS = setOf(SessionPart.DETAILS, SessionPart.COMMENTS)
