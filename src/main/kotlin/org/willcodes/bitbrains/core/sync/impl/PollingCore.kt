package org.willcodes.bitbrains.core.sync.impl

import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.api.BitbucketApi
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageCursor
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.PullRequestQuery
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.isUsable
import org.willcodes.bitbrains.core.data.usable
import org.willcodes.bitbrains.core.localstate.LocalLoad
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.localstate.SeenMarks
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.settings.NotificationEvent
import org.willcodes.bitbrains.core.settings.NotificationSettingsState
import org.willcodes.bitbrains.core.sync.BUILD_RECHECK_EVERY
import org.willcodes.bitbrains.core.sync.ChangeDetector
import org.willcodes.bitbrains.core.sync.Detection
import org.willcodes.bitbrains.core.sync.POLL_REQUEST_BUDGET
import org.willcodes.bitbrains.core.sync.PollMark
import org.willcodes.bitbrains.core.sync.PollResult
import org.willcodes.bitbrains.core.sync.PollTarget
import org.willcodes.bitbrains.core.sync.PollingScheduler
import org.willcodes.bitbrains.core.sync.PullRequestReads
import org.willcodes.bitbrains.core.sync.ReviewBatch
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinDuration

/** Log category of polling. Never given tokens, titles or comment bodies. */
internal val SYNC_LOG: Logger = Logger.getInstance("bitbrains.sync")

/** How long after a project starts showing a repository its first poll comes. */
internal val FIRST_POLL_DELAY: Duration = 1.minutes

/** The longest wait between polls after repeated failures, unless a rate limit asks for longer. */
internal val MAX_BACK_OFF: Duration = 6.hours

/** An activation of the IDE polls again what found no network only when the last try is at least this long ago. */
internal val ACTIVATION_RETRY_GAP: Duration = 1.minutes

/** How soon a poll that found no network is tried again (never later than the interval). */
internal val NETWORK_RETRY: Duration = 5.minutes

/** At most this many open pull requests of a repository are read per poll and list (the user's own, and those to review). */
internal const val POLL_SCAN_LIMIT: Int = 200


/** Pull requests asked for per page of the poll's list. */
internal const val POLL_PAGE_LENGTH: Int = 50

/** At most this many comments of one pull request are read per poll. */
internal const val POLL_COMMENT_LIMIT: Int = 2000

/** At most this many pull requests are looked at closely at the same time during a poll. */
internal const val POLL_PARALLEL_READS: Int = 3

/** How long a poll waits for the seen marks to be read from disk. */
internal val SEEN_MARKS_WAIT: Duration = 30.seconds

/**
 * What polling needs from the rest of the plugin. Every function looks the service up when called, so nothing is
 * resolved while services are being constructed.
 */
internal interface SyncEnvironment {
    /** The REST client of [account], or null when it is not signed in or must sign in again. */
    fun client(account: AccountId): BitbucketApi?

    fun accountRegistry(): AccountRegistry

    fun settings(): StateFlow<NotificationSettingsState>

    fun localState(): LocalStateStore

    fun marks(): PollMarkStore

    /** The open session of [key] in any open project, or null; never creates one. */
    fun openSession(key: ReviewKey): PullRequestSession?


    /**
     * True while one of the IDE's windows is the active window. Only then does a pull request open in a view count as
     * seen, and only then are open sessions read for the poll (a session read can mark what it shows as seen).
     */
    fun isIdeActive(): Boolean

    /** Where Bitbucket calls run; never the UI thread. */
    val ioDispatcher: CoroutineDispatcher

    /** The current time, for scheduling. */
    fun now(): Instant

    /** Suspends for [duration]; every wait between polls goes through this. */
    suspend fun delay(duration: Duration)
}

/**
 * The polling scheduler. See [PollingScheduler] for the contract.
 *
 * - One loop per followed repository and account, started when the first project follows it and cancelled (with a poll
 *   in flight) when the last stops. The loop runs while the account can be used; while it cannot, "check now" is
 *   answered with `Unauthorized` at once. Polls of one target never overlap.
 * - The wait before the next poll is the interval after a success; after failures it doubles per failure, up to
 *   [MAX_BACK_OFF] (never below the interval), and is never shorter than a rate limit's `Retry-After`. A change of
 *   the settings is taken at once.
 * - A poll lists the repository's open pull requests the user wrote and those the user reviews (at most
 *   [POLL_SCAN_LIMIT] each); for each that changed since the last poll's mark, it reads the comments, and for the
 *   user's own also the tasks. The build statuses of the user's own are read when the head commit changed or its
 *   builds had not all finished, since builds do not change a pull request's update time. At most
 *   [POLL_REQUEST_BUDGET] such requests are made per poll; the rest wait for the next poll, which reads them first.
 *   They are read [POLL_PARALLEL_READS] at a time. Where reads make more requests than they were expected to, that is
 *   counted before the next ones start, and those wait for the next poll as well once the requests are used up.
 *   While the IDE is active, where a session of the pull request is open the session reads them, so its views show
 *   the same, and a pull request open in a view is seen: its session reads what changed, and nothing is told.
 * - A poll that fails part-way tells nothing and keeps the marks of before, so the next one finds the same again.
 *   A pull request that cannot be read on its own (gone, not allowed) keeps its mark and is looked at again next time.
 */
internal class PollingCore(
    private val scope: CoroutineScope,
    private val env: SyncEnvironment,
    private val firstPollDelay: Duration = FIRST_POLL_DELAY,
) : PollingScheduler {
    private val mutableBatches = MutableSharedFlow<ReviewBatch>(extraBufferCapacity = 64)
    override val batches: SharedFlow<ReviewBatch> = mutableBatches.asSharedFlow()

    /** Set once Bitbucket refused to filter pull requests by participant; for the rest of the IDE session. */
    @Volatile
    private var participantFilterRefused = false

    private val mutableListChanges = MutableSharedFlow<PollTarget>(extraBufferCapacity = 16)
    override val listChanges: SharedFlow<PollTarget> = mutableListChanges.asSharedFlow()

    private val mutableWaiting = MutableStateFlow<Map<PollTarget, Set<PrId>>>(emptyMap())
    override val waiting: StateFlow<Map<PollTarget, Set<PrId>>> = mutableWaiting.asStateFlow()

    private val lock = Any()
    private val started = AtomicBoolean(false)
    private var nextFollower = 0L
    private val followers = MutableStateFlow<Map<Long, PollTarget>>(emptyMap())

    // Guarded by lock.
    private val loops = HashMap<PollTarget, TargetLoop>()

    /** The state of one target's loop. Its fields are read and written by the loop only, except [requests] and [wake]. */
    private inner class TargetLoop(val target: PollTarget) {
        lateinit var job: Job
        val followedAt: Instant = env.now()

        /** "Check now" requests not yet served; guarded by this loop's monitor. */
        val requests = mutableListOf<CompletableDeferred<PollResult>>()

        /** Moves on each new request, so a waiting loop wakes. */
        val wake = MutableStateFlow(0L)

        @Volatile
        var lastAttempt: Instant? = null
        var failures = 0
        var retryAfter: Duration? = null

        /** True when the latest poll failed for want of a network. */
        @Volatile
        var offline = false

        /** Set when the IDE was activated while [offline]: the next turn polls at once. */
        @Volatile
        var retryNow = false

        /** Update times of the pull requests the latest successful poll listed; null before it. */
        var listed: Map<PrId, Instant>? = null

        /** The pull requests the latest poll had no requests left for; the next poll reads them first. */
        var deferred: Set<PrId> = emptySet()

        /** Polls of this target begun so far. */
        var polls = 0L

        fun takeRequests(): List<CompletableDeferred<PollResult>> = synchronized(this) { requests.toList().also { requests.clear() } }

        fun answerAll(result: PollResult) = takeRequests().forEach { it.complete(result) }
    }

    override fun follow(target: Flow<PollTarget?>, scope: CoroutineScope) {
        start()
        val id = synchronized(lock) { nextFollower++ }
        val job = scope.launch {
            target.distinctUntilChanged().collect { current ->
                followers.update { if (current == null) it - id else it + (id to current) }
            }
            // A target flow that ends leaves its last value followed until the scope ends.
            awaitCancellation()
        }
        job.invokeOnCompletion { followers.update { it - id } }
    }

    override fun ideActivated() {
        // Not again within a minute of the last try: alt-tabbing must not poll each time.
        val offline = synchronized(lock) { loops.values.filter { loop -> loop.offline && loop.lastAttempt?.let { elapsedSince(it) >= ACTIVATION_RETRY_GAP } != false } }
        offline.forEach { loop ->
            loop.retryNow = true
            loop.wake.update { it + 1 }
        }
    }

    override suspend fun checkNow(target: PollTarget): PollResult {
        val loop = synchronized(lock) { loops[target] } ?: return PollResult.NotPolled
        val request = CompletableDeferred<PollResult>()
        synchronized(loop) { loop.requests += request }
        loop.wake.update { it + 1 }
        // The loop may have ended meanwhile: then nothing will answer.
        if (!loop.job.isActive) synchronized(loop) { if (loop.requests.remove(request)) request.complete(PollResult.NotPolled) }
        return request.await()
    }

    private fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            followers.map { it.values.toSet() }.distinctUntilChanged().collect(::reconcile)
        }
        scope.launch {
            var known: Set<AccountId>? = null
            // The marks are kept on disk: they go only when the account is removed, not while it is just not listed.
            env.accountRegistry().stored.collect { now ->
                known?.minus(now)?.forEach { gone -> env.marks().forget(gone) }
                known = now
            }
        }
        scope.launch {
            env.accountRegistry().accounts.collect { accounts ->
                val listed = accounts.map { it.id }.toSet()
                mutableWaiting.update { waiting -> waiting.filterKeys { it.account in listed } }
            }
        }
    }

    /** Starts a loop for each new target and stops those no project follows any more. */
    private fun reconcile(targets: Set<PollTarget>) {
        val stopped = synchronized(lock) {
            val gone = loops.keys - targets
            (targets - loops.keys).forEach { target ->
                val loop = TargetLoop(target)
                loops[target] = loop
                loop.job = scope.launch { run(loop) }
            }
            gone.mapNotNull { loops.remove(it) }
        }
        stopped.forEach { loop ->
            loop.job.cancel()
            loop.answerAll(PollResult.NotPolled)
            mutableWaiting.update { it - loop.target }
        }
    }

    private suspend fun run(loop: TargetLoop) {
        env.accountRegistry().usable(loop.target.account).collectLatest { usable ->
            if (!usable) {
                loop.wake.collect { loop.answerAll(PollResult.Failed(BitbucketError.Unauthorized())) }
                awaitCancellation()
            }
            while (true) {
                val settings = env.settings().value
                val due = if (settings.pollingEnabled) dueIn(loop, settings) else null
                // Read before looking for requests, so a request that arrives in between still wakes the wait.
                val woken = loop.wake.value
                val pending = synchronized(loop) { loop.requests.isNotEmpty() }
                if (!pending && (due == null || due > Duration.ZERO)) waitForTurn(loop, woken, due, settings)
                val asked = loop.takeRequests()
                val nowSettings = env.settings().value
                val isDue = nowSettings.pollingEnabled && dueIn(loop, nowSettings) <= Duration.ZERO
                if (asked.isEmpty() && !isDue) continue
                var result: PollResult? = null
                try {
                    result = poll(loop)
                } finally {
                    val ended = result
                    if (ended != null) {
                        asked.forEach { it.complete(ended) }
                    } else if (loop.job.isActive) {
                        // Cancelled part-way because the account's state changed: the requests are answered by what
                        // the loop does next (a poll, or `Unauthorized` while the account cannot be used).
                        synchronized(loop) { loop.requests.addAll(0, asked) }
                        loop.wake.update { it + 1 }
                    } else {
                        // The target is no longer followed.
                        asked.forEach { it.complete(PollResult.NotPolled) }
                    }
                }
            }
        }
    }

    /** How long until the next poll of [loop] is due; zero or less when it is due now. */
    private fun dueIn(loop: TargetLoop, settings: NotificationSettingsState): Duration {
        val last = loop.lastAttempt ?: return firstPollDelay - elapsedSince(loop.followedAt)
        if (loop.retryNow) return Duration.ZERO
        // Without a network, the next try comes soon and the wait does not grow, so polling resumes shortly after.
        if (loop.offline) return minOf(settings.pollingIntervalMinutes.minutes, NETWORK_RETRY) - elapsedSince(last)
        val interval = settings.pollingIntervalMinutes.minutes
        var wait = interval
        repeat(loop.failures.coerceAtMost(16)) { wait = (wait * 2).coerceAtMost(maxOf(MAX_BACK_OFF, interval)) }
        loop.retryAfter?.let { wait = maxOf(wait, it) }
        return wait - elapsedSince(last)
    }

    private fun elapsedSince(time: Instant): Duration = java.time.Duration.between(time, env.now()).toKotlinDuration()

    /** Waits until [due] has passed (never when null), a request arrives after [woken], or the settings change from [settings]. */
    private suspend fun waitForTurn(loop: TargetLoop, woken: Long, due: Duration?, settings: NotificationSettingsState) {
        merge(
            if (due != null) flow { env.delay(due); emit(Unit) } else emptyFlow(),
            loop.wake.filter { it != woken }.map { },
            env.settings().filter { it != settings }.map { },
        ).first()
    }

    private suspend fun poll(loop: TargetLoop): PollResult = withContext(env.ioDispatcher) {
        loop.lastAttempt = env.now()
        loop.retryNow = false
        loop.polls++
        val result = try {
            pollOnce(loop)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // A fault in reading or comparing must not stop the repository's polling: it counts as a failed poll.
            SYNC_LOG.warn("Poll of ${loop.target} failed unexpectedly (${failure::class.java.name})")
            PollResult.Failed(BitbucketError.Unexpected())
        }
        when (result) {
            is PollResult.Failed -> if (result.error is BitbucketError.Network) {
                loop.offline = true
                loop.retryAfter = null
                SYNC_LOG.info("Poll of ${loop.target} found no network; trying again in at most $NETWORK_RETRY")
            } else {
                loop.offline = false
                loop.failures++
                loop.retryAfter = (result.error as? BitbucketError.RateLimited)?.retryAfter
                SYNC_LOG.info("Poll of ${loop.target} failed (${result.error::class.simpleName}); failure ${loop.failures} in a row")
            }
            else -> {
                loop.offline = false
                loop.failures = 0
                loop.retryAfter = null
            }
        }
        result
    }

    private suspend fun pollOnce(loop: TargetLoop): PollResult {
        val target = loop.target
        val account = env.accountRegistry().find(target.account)?.takeIf { it.isUsable() } ?: return PollResult.Failed(BitbucketError.Unauthorized())
        val api = env.client(target.account) ?: return PollResult.Failed(BitbucketError.Unauthorized())
        val me = account.user
        val listed = when (val read = readOpenPullRequests(api, target, me)) {
            is BitbucketResult.Failure -> return PollResult.Failed(read.error)
            is BitbucketResult.Success -> read.value
        }
        val store = env.localState()
        val seen = withTimeoutOrNull(SEEN_MARKS_WAIT) { store.seenMarks(target.account).first { it is LocalLoad.Ready } } as? LocalLoad.Ready
            ?: return PollResult.Failed(BitbucketError.Unexpected())
        // In the background, an open view is not looked at: what arrives is told, and sessions are left alone so
        // nothing they read moves the seen marks before the user is back.
        val active = env.isIdeActive()
        val viewing = if (active) store.viewing.value else emptySet()
        val settings = env.settings().value
        val previousMarks = env.marks().marks(target)
        val carried = loop.deferred
        val involved = listed.filter { ChangeDetector.involves(it, me) }
            // Left over from the last poll first, then those whose listing changed, then those only due a builds read.
            .sortedWith(
                compareByDescending<PullRequest> { it.id in carried }
                    .thenByDescending { previousMarks[it.id]?.differsFrom(it) != false }
                    .thenByDescending { it.updatedOn },
            )
        // Every few polls the builds of the user's own are read even when they looked settled, to catch a build run again.
        val recheckBuilds = loop.polls % BUILD_RECHECK_EVERY == 0L
        val budget = RequestBudget(POLL_REQUEST_BUDGET)
        // Each takes its requests from the budget here, in the order above, before any read runs.
        val looks = involved.map { pr ->
            val key = ReviewKey(target.account, pr.id)
            examine(api, key, me, pr, previousMarks[pr.id], seen.value, key in viewing, active, settings, budget, recheckBuilds)
        }
        // A few at a time, in that order, and the next few only once these are done: only then is it known how many
        // requests they really made, and whether any are left for the ones after them.
        val outcomes = looks.chunked(POLL_PARALLEL_READS).flatMap { few ->
            val due = few.map { look -> if (look.cost > 0 && budget.giveBackIfOverdrawn(look.cost)) null else look }
            coroutineScope { few.zip(due) { look, read -> async { read?.read?.invoke() ?: look.putOff } }.awaitAll() }
        }
        outcomes.filterIsInstance<Examined.Stopped>().firstOrNull()?.let { return PollResult.Failed(it.error) }
        val marks = involved.zip(outcomes).mapNotNull { (pr, outcome) ->
            when (outcome) {
                is Examined.Found -> pr.id to outcome.detection.mark
                is Examined.Skipped, is Examined.Deferred -> previousMarks[pr.id]?.let { pr.id to it }
                is Examined.Stopped -> null
            }
        }.toMap()
        loop.deferred = involved.zip(outcomes).filter { it.second is Examined.Deferred }.map { it.first.id }.toSet()
        if (loop.deferred.isNotEmpty()) SYNC_LOG.info("Poll of $target left ${loop.deferred.size} pull requests for the next poll")
        env.marks().update(target, marks, env.now())
        mutableWaiting.update { it + (target to involved.filter { pr -> ChangeDetector.waitsFor(pr, me) }.map { pr -> pr.id }.toSet()) }
        val snapshot = listed.associate { it.id to it.updatedOn }
        val before = loop.listed
        loop.listed = snapshot
        if (before != null && before != snapshot) mutableListChanges.tryEmit(target)
        val events = outcomes.filterIsInstance<Examined.Found>().flatMap { it.detection.events }
        if (events.isNotEmpty()) mutableBatches.emit(ReviewBatch(target, events))
        return PollResult.Done(events)
    }

    /** What looking at one pull request came to. */
    private sealed interface Examined {
        data class Found(val detection: Detection) : Examined

        /** It could not be read on its own; its mark of before is kept. */
        data object Skipped : Examined

        /** The poll had no requests left for it; its mark of before is kept and the next poll reads it first. */
        data object Deferred : Examined

        /** A failure that stops the whole poll. */
        data class Stopped(val error: BitbucketError) : Examined
    }

    /** Looking at one pull request: [cost] requests taken for it, what running [read] comes to, or [putOff] when it is not run. */
    private class Look(val cost: Int, val putOff: Examined, val read: suspend () -> Examined)

    /**
     * Takes from [budget] the requests looking at [pr] needs, at once, and returns the look that follows; when there are
     * none left for it, one that is put off already.
     */
    private fun examine(
        api: BitbucketApi,
        key: ReviewKey,
        me: User,
        pr: PullRequest,
        previous: PollMark?,
        seen: SeenMarks,
        viewed: Boolean,
        active: Boolean,
        settings: NotificationSettingsState,
        budget: RequestBudget,
        recheckBuilds: Boolean,
    ): Look {
        val since = seen.marks[pr.id]?.updatedOn ?: seen.trackedSince
        val changed = previous == null || previous.differsFrom(pr)
        val session = if (active) env.openSession(key) else null
        if (viewed) {
            // On screen, so seen: its views are kept current, nothing is told.
            val refreshed = if (changed && session != null) session else null
            val parts = refreshed?.startedParts().orEmpty()
            if (refreshed != null && !budget.take(parts.size)) return Look(0, Examined.Deferred) { Examined.Deferred }
            return Look(parts.size, Examined.Deferred) {
                refreshed?.refreshCharged(parts, budget)
                Examined.Found(ChangeDetector.detect(key, me, pr, previous, since, PullRequestReads(), emptySet()))
            }
        }
        val mine = pr.author.uuid == me.uuid
        val wanted = buildSet {
            if (changed && pr.commentCount > 0) add(SessionPart.COMMENTS)
            if (changed && mine) add(SessionPart.TASKS)
            if (mine && (recheckBuilds || ChangeDetector.buildsMayHaveChanged(pr, previous))) add(SessionPart.STATUSES)
        }
        val asked = ChangeDetector.isAskedToReview(pr, me) && previous?.reviewer != true && (previous != null || pr.updatedOn.isAfter(since))
        val readsRequester = asked && NotificationEvent.REVIEW_REQUESTED in settings.enabledEvents
        val cost = (if (session != null) readParts(session, wanted, changed).size else directCost(pr, wanted)) + (if (readsRequester) 1 else 0)
        // Out of requests: a changed one is read first next poll; one due only a builds read waits for its next turn.
        val putOff = if (changed) Examined.Deferred else Examined.Skipped
        if (cost > 0 && !budget.take(cost)) return Look(0, putOff) { putOff }
        return Look(cost, putOff) {
            readAndDetect(api, key, me, pr, previous, since, session, wanted, changed, readsRequester, seen, settings, budget)
        }
    }

    /** Reads [wanted] of [pr] (and who asked for the review when [readsRequester]) and compares them with [previous]. */
    private suspend fun readAndDetect(
        api: BitbucketApi,
        key: ReviewKey,
        me: User,
        pr: PullRequest,
        previous: PollMark?,
        since: Instant,
        session: PullRequestSession?,
        wanted: Set<SessionPart>,
        changed: Boolean,
        readsRequester: Boolean,
        seen: SeenMarks,
        settings: NotificationSettingsState,
        budget: RequestBudget,
    ): Examined {
        val reads = when (val read = if (session != null) readThroughSessionOrDirectly(api, key, session, wanted, changed, budget) else readDirectly(api, pr.id, wanted, budget)) {
            is BitbucketResult.Failure -> return outcomeOf(read.error)
            is BitbucketResult.Success -> read.value
        }
        val requester = if (readsRequester) {
            when (val read = latestUpdater(api, pr.id, budget)) {
                is BitbucketResult.Failure -> return outcomeOf(read.error)
                is BitbucketResult.Success -> read.value
            }
        } else {
            null
        }
        return Examined.Found(ChangeDetector.detect(key, me, pr, previous, since, reads.copy(reviewRequester = requester), settings.enabledEvents, seen.marks[pr.id]?.commentCount))
    }

    private fun outcomeOf(error: BitbucketError): Examined = when (error) {
        is BitbucketError.NotFound, is BitbucketError.Forbidden, is BitbucketError.Rejected, is BitbucketError.Conflict, is BitbucketError.Unexpected -> Examined.Skipped
        is BitbucketError.Unauthorized, is BitbucketError.RateLimited, is BitbucketError.Network, is BitbucketError.Server -> Examined.Stopped(error)
    }

    /** Reads [parts] through [session], so its views show what the poll read; a session read that fails fails the whole. */
    private suspend fun readThroughSession(session: PullRequestSession, parts: Set<SessionPart>, changed: Boolean, budget: RequestBudget): BitbucketResult<PullRequestReads> {
        val refreshed = readParts(session, parts, changed)
        if (refreshed.isEmpty()) return BitbucketResult.Success(PullRequestReads())
        session.refreshCharged(refreshed, budget)
        fun <T> valueOf(state: LoadingState<T>): BitbucketResult<T> = when (state) {
            is LoadingState.Loaded -> BitbucketResult.Success(state.value)
            is LoadingState.Failed -> BitbucketResult.Failure(state.error)
            is LoadingState.Loading -> BitbucketResult.Failure(BitbucketError.Unexpected())
        }
        val comments = if (SessionPart.COMMENTS in parts) {
            when (val read = valueOf(session.comments.value)) {
                is BitbucketResult.Failure -> return read
                is BitbucketResult.Success -> read.value.filterIsInstance<ReviewComment.Published>().map { it.comment }
            }
        } else {
            null
        }
        val tasks = if (SessionPart.TASKS in parts) {
            when (val read = valueOf(session.tasks.value)) {
                is BitbucketResult.Failure -> return read
                is BitbucketResult.Success -> read.value.filterIsInstance<ReviewTask.Published>().map { it.task }
            }
        } else {
            null
        }
        val statuses = if (SessionPart.STATUSES in parts) {
            when (val read = valueOf(session.statuses.value)) {
                is BitbucketResult.Failure -> return read
                is BitbucketResult.Success -> read.value
            }
        } else {
            null
        }
        return BitbucketResult.Success(PullRequestReads(comments, tasks, statuses))
    }

    /**
     * Reads [parts] through [session]; when the session closed meanwhile (its tab was closed), or it failed as signed
     * out while the account can still be used, reads them directly instead, so a closing tab never fails the poll.
     */
    private suspend fun readThroughSessionOrDirectly(
        api: BitbucketApi,
        key: ReviewKey,
        session: PullRequestSession,
        parts: Set<SessionPart>,
        changed: Boolean,
        budget: RequestBudget,
    ): BitbucketResult<PullRequestReads> {
        val read = readThroughSession(session, parts, changed, budget)
        if (read !is BitbucketResult.Failure) return read
        val closed = env.openSession(key) !== session
        val accountUsable = env.accountRegistry().find(key.account)?.isUsable() == true
        return if (closed || (read.error is BitbucketError.Unauthorized && accountUsable)) readDirectly(api, key.pr, parts, budget) else read
    }

    /**
     * Refreshes [parts] of this session, charging [budget] the requests its reads made beyond those taken for them: a
     * server whose comments take many requests to read makes them through a session as well as directly.
     */
    private suspend fun PullRequestSession.refreshCharged(parts: Set<SessionPart>, budget: RequestBudget) {
        val before = extraRequests()
        try {
            refresh(parts, bypassCache = false)
        } finally {
            budget.charge((extraRequests() - before).coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
        }
    }

    /** The parts a session read of [parts] refreshes: when the pull request changed, also those its views show, so they stay current. */
    private fun readParts(session: PullRequestSession, parts: Set<SessionPart>, changed: Boolean): Set<SessionPart> =
        if (changed) parts + session.startedParts() else parts

    /** About how many requests reading [parts] of [pr] directly makes. */
    private fun directCost(pr: PullRequest, parts: Set<SessionPart>): Int = parts.sumOf { part ->
        when (part) {
            SessionPart.COMMENTS -> ((pr.commentCount + COMMENTS_PER_PAGE - 1) / COMMENTS_PER_PAGE).coerceIn(1, POLL_COMMENT_LIMIT / COMMENTS_PER_PAGE)
            else -> 1
        }
    }

    private suspend fun readDirectly(api: BitbucketApi, pr: PrId, parts: Set<SessionPart>, budget: RequestBudget): BitbucketResult<PullRequestReads> {
        val comments: List<Comment>? = if (SessionPart.COMMENTS in parts) {
            when (val read = readPages(POLL_COMMENT_LIMIT, budget = budget) { api.comments.list(pr, it, ReadOptions.DEFAULT) }) {
                is BitbucketResult.Failure -> return read
                is BitbucketResult.Success -> read.value
            }
        } else {
            null
        }
        val tasks: List<PrTask>? = if (SessionPart.TASKS in parts) {
            when (val read = readPages(POLL_COMMENT_LIMIT, budget = budget) { api.tasks.list(pr, it, ReadOptions.DEFAULT) }) {
                is BitbucketResult.Failure -> return read
                is BitbucketResult.Success -> read.value
            }
        } else {
            null
        }
        val statuses: List<BuildStatus>? = if (SessionPart.STATUSES in parts) {
            when (val read = readPages(POLL_COMMENT_LIMIT, budget = budget) { api.pullRequests.statuses(pr, it, ReadOptions.DEFAULT) }) {
                is BitbucketResult.Failure -> return read
                is BitbucketResult.Success -> read.value
            }
        } else {
            null
        }
        return BitbucketResult.Success(PullRequestReads(comments, tasks, statuses))
    }

    /** Who made the latest change to [pr], from the first page of its activity (newest first); null when it names none. */
    private suspend fun latestUpdater(api: BitbucketApi, pr: PrId, budget: RequestBudget): BitbucketResult<User?> =
        when (val read = api.pullRequests.activity(pr, PageRequest.FIRST, ReadOptions.DEFAULT)) {
            is BitbucketResult.Failure -> read
            is BitbucketResult.Success -> {
                budget.charge(read.value.requests - 1)
                BitbucketResult.Success(read.value.values.filterIsInstance<ActivityEvent.Updated>().maxByOrNull { it.date }?.author)
            }
        }

    /**
     * The open pull requests [me] wrote, reviews or took part in, newest updated first. Asked for with one filter on
     * all three; when Bitbucket refuses to filter on participants (once per IDE session), with one list of the user's
     * own, one of those to review, and the newest updated page of all, kept where the user is a participant.
     */
    private suspend fun readOpenPullRequests(api: BitbucketApi, target: PollTarget, me: User): BitbucketResult<List<PullRequest>> {
        val base = PullRequestQuery(states = setOf(PullRequestState.OPEN), newestUpdatedFirst = true)
        if (!participantFilterRefused) {
            val read = readPages(POLL_SCAN_LIMIT, POLL_PAGE_LENGTH) { api.pullRequests.list(target.repository, base.copy(involvesUuid = me.uuid), it, ReadOptions.DEFAULT) }
            when {
                read is BitbucketResult.Success -> {
                    if (read.value.size >= POLL_SCAN_LIMIT) SYNC_LOG.info("Poll of $target read the newest $POLL_SCAN_LIMIT open pull requests only")
                    return read
                }
                read is BitbucketResult.Failure && read.error is BitbucketError.Rejected -> {
                    participantFilterRefused = true
                    SYNC_LOG.info("Bitbucket does not filter pull requests by participant; polls list them in three parts")
                }
                else -> return read
            }
        }
        val found = LinkedHashMap<PrId, PullRequest>()
        for (query in listOf(base.copy(authorUuid = me.uuid), base.copy(reviewerUuid = me.uuid))) {
            when (val read = readPages(POLL_SCAN_LIMIT, POLL_PAGE_LENGTH) { api.pullRequests.list(target.repository, query, it, ReadOptions.DEFAULT) }) {
                is BitbucketResult.Failure -> return read
                is BitbucketResult.Success -> {
                    if (read.value.size >= POLL_SCAN_LIMIT) SYNC_LOG.info("Poll of $target read $POLL_SCAN_LIMIT open pull requests of one list only")
                    read.value.forEach { found[it.id] = it }
                }
            }
        }
        // Threads the user took part in on others' pull requests: a reply updates the pull request, so it is among the newest.
        when (val read = api.pullRequests.list(target.repository, base, PageRequest(POLL_PAGE_LENGTH, null), ReadOptions.DEFAULT)) {
            is BitbucketResult.Failure -> return read
            is BitbucketResult.Success -> read.value.values.filter { pr -> pr.participants.any { it.user.uuid == me.uuid } }.forEach { found.putIfAbsent(it.id, it) }
        }
        return BitbucketResult.Success(found.values.sortedByDescending { it.updatedOn })
    }
    /** Reads pages from the first, following each next page, until there are none or [limit] items were read. */
    private suspend fun <T> readPages(limit: Int, pageLength: Int? = null, budget: RequestBudget? = null, read: suspend (PageRequest) -> BitbucketResult<Page<T>>): BitbucketResult<List<T>> {
        val items = mutableListOf<T>()
        var cursor: PageCursor? = null
        do {
            val page = when (val result = read(PageRequest(pageLength, cursor))) {
                is BitbucketResult.Failure -> return result
                is BitbucketResult.Success -> result.value
            }
            budget?.charge(page.requests - 1)
            items += page.values
            cursor = page.next
        } while (cursor != null && items.size < limit)
        return BitbucketResult.Success(items.take(limit))
    }
}

/** Comments per page of Bitbucket's comment list, for estimating what a read costs. */
private const val COMMENTS_PER_PAGE: Int = 100

/** The requests one poll may still make; taken before each pull request is read. */
internal class RequestBudget(private val total: Int) {
    private val left = java.util.concurrent.atomic.AtomicInteger(total)

    /**
     * Takes [count] requests; false, taking none, when fewer are left. While nothing has been taken, any count is
     * granted (taking all), so a single large pull request is never put off for ever.
     */
    fun take(count: Int): Boolean {
        while (true) {
            val now = left.get()
            val granted = when {
                now == total -> 0.coerceAtLeast(now - count)
                now >= count -> now - count
                else -> return false
            }
            if (left.compareAndSet(now, granted)) return true
        }
    }

    /** Counts [count] requests made beyond what was taken for them; the budget is overdrawn when fewer were left. */
    fun charge(count: Int) {
        if (count > 0) left.addAndGet(-count)
    }

    /** When overdrawn, gives back the [count] requests taken for a read that has not started, and returns true: it must not run. */
    fun giveBackIfOverdrawn(count: Int): Boolean {
        while (true) {
            val now = left.get()
            if (now >= 0) return false
            if (left.compareAndSet(now, (now + count).coerceAtMost(total))) return true
        }
    }
}
