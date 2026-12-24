package org.willcodes.bitbrains.core.data.impl

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.willcodes.bitbrains.core.account.AccountStatus
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.RepositoryResolver
import org.willcodes.bitbrains.core.account.RepositoryTarget
import org.willcodes.bitbrains.core.api.BitbucketApi
import org.willcodes.bitbrains.core.api.CachePolicy
import org.willcodes.bitbrains.core.api.PageCursor
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.PullRequestQuery
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.data.ListTarget
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestFilter
import org.willcodes.bitbrains.core.data.PullRequestList
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.willcodes.bitbrains.core.data.QuickFilter
import org.willcodes.bitbrains.core.data.combinedBuildState
import org.willcodes.bitbrains.core.data.failedWith
import org.willcodes.bitbrains.core.data.reloading
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.BuildState
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.User
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Pull requests asked for per page of the list. */
internal const val LIST_PAGE_LENGTH: Int = 25

/** At most this many of my reviews, and of my own pull requests, are examined for "needs my attention". */
internal const val ATTENTION_SCAN_LIMIT: Int = 500

/** At most this many of my own pull requests are checked for open work at the same time. */
internal const val ATTENTION_PARALLEL_CHECKS: Int = 4

/** At most this many build state reads for list rows run at the same time. */
internal const val BUILD_PARALLEL_READS: Int = 3

/**
 * The project's pull request list. See [PullRequestListService] for the contract.
 *
 * - The target follows the repository resolver and the account registry, watched from the first use of the
 *   service. A change of account or repository resets the list and loads it again; a change of the other
 *   candidate remotes only updates the target. Without a target the list stays in its initial state.
 * - When the target's account signs out the resolver moves the target (or clears it); when it needs to sign in
 *   again the target stays, the list fails with `Unauthorized` and keeps no rows, and loads again once the
 *   account is usable.
 * - Every reload (filter change, refresh, target change) supersedes the loads before it: their results are
 *   dropped, and the next page is known only once the reload's first page has arrived. Concurrent refreshes are
 *   coalesced into one, as are concurrent requests for the next page.
 * - "Needs my attention" asks Bitbucket for two lists (pull requests I review, and my own), merges them newest
 *   first, and pages through the merged list, keeping full pages: open pull requests I review and have not
 *   approved, and my own open ones with open tasks, a failed build or an unresolved inline thread. Only my own pull requests cost
 *   extra reads (build statuses, then comments), a few at a time; when such a read fails the row is kept.
 * - Build states are read only when asked for, per pull request and source commit, and kept per commit; a read
 *   waiting for its turn is dropped when its row is no longer among the latest rows asked for, and a failed read is
 *   not kept, so the next request reads the row again. A refresh
 *   that bypasses the cache forgets which commits were read, so the next request reads them again (revalidating
 *   the cached responses). The statuses read for "needs my attention" fill the same states. A change of target,
 *   or an account that stops being usable, forgets them all and drops the reads in flight.
 */
internal class PullRequestListCore(
    private val scope: CoroutineScope,
    private val env: DataEnvironment,
    private val resolver: () -> RepositoryResolver,
    private val pageLength: Int = LIST_PAGE_LENGTH,
) : PullRequestListService {
    private val access = ApiAccess(env)
    private val started = AtomicBoolean(false)

    private val mutableTarget = MutableStateFlow<ListTarget?>(null)
    private val mutableUser = MutableStateFlow<User?>(null)
    private val mutableFilter = MutableStateFlow(PullRequestFilter())
    private val mutableList = MutableStateFlow<LoadingState<PullRequestList>>(LoadingState.INITIAL)

    /** Where the next page of the shown list comes from. */
    private sealed interface Continuation {
        /** Bitbucket's next page of the same query. */
        data class Server(val cursor: PageCursor) : Continuation

        /** The rest of the merged "needs my attention" candidates, from [position] on. */
        data class Attention(val candidates: List<PullRequest>, val position: Int) : Continuation
    }

    /**
     * One page of rows and where the next comes from (null on the last page), with the build states read on the
     * way (the "needs my attention" check reads them for my own pull requests).
     */
    private data class Chunk(val rows: List<PullRequest>, val next: Continuation?, val builds: Map<PrId, KnownBuild> = emptyMap())

    /** A pull request's combined build state as read for its source [commit]; null when it has none or could not be read. */
    private data class KnownBuild(val commit: String?, val state: BuildState?)

    /** One read of a pull request's builds for its source [commit]; [number] tells reads of the same commit apart. */
    private data class BuildRead(val commit: String?, val number: Long)

    // Guarded by lock.
    private val lock = Any()
    private var generation = 0L
    private var usable = false
    private var reloadJob: Job? = null

    /** Whether [reloadJob] has yet to show its first page; the job itself stays active a moment longer. */
    private var reloadPending = false
    private var reloadFresh = false
    private var moreJob: Job? = null
    private var continuation: Continuation? = null
    private var buildGeneration = 0L
    private val knownBuilds = HashMap<PrId, KnownBuild>()

    /** Build reads in flight, by pull request: the latest one asked for. */
    private val buildReads = HashMap<PrId, BuildRead>()
    private var buildReadCount = 0L

    /** The pull requests of the latest build state request: the rows on screen. */
    private var latestVisible: Set<PrId> = emptySet()

    private val mutableBuildStates = MutableStateFlow<Map<PrId, BuildState>>(emptyMap())
    private val buildPermits = Semaphore(BUILD_PARALLEL_READS)

    override val target: StateFlow<ListTarget?> get() = started(mutableTarget)
    override val currentUser: StateFlow<User?> get() = started(mutableUser)
    override val filter: StateFlow<PullRequestFilter> get() = started(mutableFilter)
    override val list: StateFlow<LoadingState<PullRequestList>> get() = started(mutableList)
    override val buildStates: StateFlow<Map<PrId, BuildState>> get() = started(mutableBuildStates)

    override fun requestBuildStates(visible: Set<PrId>) {
        if (visible.isEmpty()) return
        syncEnvironment()
        synchronized(lock) {
            val target = mutableTarget.value
            if (!usable || target == null) return
            latestVisible = visible
            val wanted = mutableList.value.lastValue?.items.orEmpty().filter { it.id in visible && it.state == PullRequestState.OPEN }
            val gen = buildGeneration
            wanted.forEach { pr ->
                val commit = pr.source.commitHash
                if (knownBuilds[pr.id]?.commit == commit && pr.id in knownBuilds) return@forEach
                if (buildReads[pr.id]?.commit == commit && pr.id in buildReads) return@forEach
                val read = BuildRead(commit, ++buildReadCount)
                buildReads[pr.id] = read
                scope.launch(env.ioDispatcher) {
                    val statuses = buildPermits.withPermit {
                        // A row scrolled away while waiting is not read; a later request for it starts a new read.
                        val stillWanted = synchronized(lock) {
                            val wantedNow = gen == buildGeneration && buildReads[pr.id] == read && pr.id in latestVisible
                            if (!wantedNow && buildReads[pr.id] == read) buildReads.remove(pr.id)
                            wantedNow
                        }
                        if (!stillWanted) return@launch
                        access.call(target.account) { api -> readAllPages { api.pullRequests.statuses(pr.id, it, ReadOptions.DEFAULT) } }
                    }
                    synchronized(lock) {
                        // Only the latest read of the pull request counts: an older one may finish after it.
                        if (gen != buildGeneration || buildReads[pr.id] != read) return@launch
                        buildReads.remove(pr.id)
                        // A failed read is not remembered, so a later request reads the row again; meanwhile it shows no state.
                        when (statuses) {
                            is BitbucketResult.Success -> rememberBuild(pr.id, KnownBuild(commit, combinedBuildState(statuses.value, commit)))
                            is BitbucketResult.Failure -> mutableBuildStates.value -= pr.id
                        }
                    }
                }
            }
        }
    }

    override fun setFilter(filter: PullRequestFilter) {
        syncEnvironment()
        synchronized(lock) {
            if (mutableFilter.value == filter) return
            mutableFilter.value = filter
            val target = mutableTarget.value
            if (usable && target != null) startReload(target, ReadOptions.DEFAULT, keepRows = true)
        }
    }

    override suspend fun refresh(bypassCache: Boolean) {
        syncEnvironment()
        val job = synchronized(lock) {
            val target = mutableTarget.value
            if (!usable || target == null) return
            // Shown build states stay until their pull requests are asked for again, which then reads them again.
            if (bypassCache) knownBuilds.clear()
            reloadJob?.takeIf { reloadPending && (reloadFresh || !bypassCache) }
                ?: startReload(target, if (bypassCache) ReadOptions.FRESH else ReadOptions.DEFAULT, keepRows = true)
        }
        job.join()
    }

    override suspend fun loadMore() {
        syncEnvironment()
        val job = synchronized(lock) {
            moreJob?.takeIf { it.isActive }?.let { return@synchronized it }
            if (!usable || reloadPending) return
            val next = continuation ?: return
            val target = mutableTarget.value ?: return
            if (mutableList.value.lastValue == null) return
            val gen = generation
            val filter = mutableFilter.value
            val me = mutableUser.value
            mutableList.value = mutableList.value.reloading()
            scope.launch(env.ioDispatcher) {
                val result = access.call(target.account) { api -> nextChunk(api, target, filter, me, next, ReadOptions.DEFAULT) }
                synchronized(lock) {
                    if (gen != generation) return@launch
                    mutableList.value = when (result) {
                        is BitbucketResult.Failure -> mutableList.value.failedWith(result.error)
                        is BitbucketResult.Success -> {
                            continuation = result.value.next
                            rememberBuilds(result.value.builds)
                            val shown = mutableList.value.lastValue?.items.orEmpty()
                            val known = shown.map { it.id }.toSet()
                            val added = result.value.rows.filterNot { it.id in known }
                            LoadingState.Loaded(PullRequestList(target.repository, shown + added, result.value.next != null))
                        }
                    }
                }
            }.also { moreJob = it }
        }
        job.join()
    }

    override fun show(account: AccountId, pullRequest: PullRequest): Unit = synchronized(lock) {
        val target = mutableTarget.value
        if (target?.account != account || target.repository != pullRequest.id.repo) return
        val state = mutableList.value
        val rows = state.lastValue
        if (rows != null && rows.items.any { it.id == pullRequest.id }) {
            val changed = rows.copy(items = rows.items.map { if (it.id == pullRequest.id) pullRequest else it })
            mutableList.value = when (state) {
                is LoadingState.Loading -> LoadingState.Loading(changed)
                is LoadingState.Loaded -> LoadingState.Loaded(changed)
                is LoadingState.Failed -> LoadingState.Failed(state.error, changed)
            }
        }
        // The page being read may have been answered before the change, so it is read again rather than shown.
        if (reloadPending) startReload(target, ReadOptions.FRESH, keepRows = true)
    }

    private fun <T> started(value: T): T {
        if (started.compareAndSet(false, true)) {
            scope.launch {
                combine(resolver().target, env.accountRegistry().accounts) { target, accounts -> target to accounts }
                    .collect { (target, accounts) -> onEnvironment(target, accounts) }
            }
        }
        return value
    }

    /** Brings the target up to date at once, so calls right after a change do not act on the old target. */
    private fun syncEnvironment() {
        started(Unit)
        onEnvironment(resolver().target.value, env.accountRegistry().accounts.value)
    }

    private fun onEnvironment(resolved: RepositoryTarget?, accounts: List<BitbucketAccount>) {
        val account = resolved?.let { r -> accounts.firstOrNull { it.id == r.account } }
        val newTarget = if (resolved != null && account != null) ListTarget(resolved.account, resolved.remote, resolved.candidates) else null
        val active = account?.status == AccountStatus.ACTIVE
        synchronized(lock) {
            val old = mutableTarget.value
            val sameView = old != null && newTarget != null && old.account == newTarget.account && old.repository == newTarget.repository
            val wasUsable = usable
            mutableUser.value = account?.user
            usable = newTarget != null && active
            when {
                newTarget == null -> stop(LoadingState.INITIAL)
                !active -> stop(LoadingState.Failed(BitbucketError.Unauthorized(), null))
                else -> {
                    if (!sameView) resetBuilds()
                    if (!sameView || !wasUsable) startReload(newTarget, ReadOptions.DEFAULT, keepRows = false)
                }
            }
            // The target changes last: whoever sees the new target also sees the user, list and build states that go with it.
            mutableTarget.value = newTarget
        }
    }

    /** Cancels every load and shows [state]. Call under the lock. */
    private fun stop(state: LoadingState<PullRequestList>) {
        generation++
        reloadJob?.cancel()
        moreJob?.cancel()
        reloadJob = null
        reloadPending = false
        moreJob = null
        continuation = null
        mutableList.value = state
        resetBuilds()
    }

    /** Forgets every build state and drops the reads in flight. Call under the lock. */
    private fun resetBuilds() {
        buildGeneration++
        knownBuilds.clear()
        buildReads.clear()
        latestVisible = emptySet()
        mutableBuildStates.value = emptyMap()
    }

    /** Records what was read about a pull request's builds and shows its state. Call under the lock. */
    private fun rememberBuild(id: PrId, known: KnownBuild) {
        knownBuilds[id] = known
        val shown = mutableBuildStates.value
        mutableBuildStates.value = if (known.state == null) shown - id else shown + (id to known.state)
    }

    /** Records the build states a page load read on the way, unless a newer read of the same pull request is pending. Call under the lock. */
    private fun rememberBuilds(builds: Map<PrId, KnownBuild>) {
        builds.forEach { (id, known) -> if (id !in buildReads) rememberBuild(id, known) }
    }

    /** Starts loading the first page for [target], superseding every load before it. Call under the lock. */
    private fun startReload(target: ListTarget, options: ReadOptions, keepRows: Boolean): Job {
        val gen = ++generation
        reloadJob?.cancel()
        moreJob?.cancel()
        moreJob = null
        // The old next page belongs to the old query; the new one is known only from this reload's first page.
        continuation = null
        val filter = mutableFilter.value
        val me = mutableUser.value
        mutableList.value = if (keepRows) mutableList.value.reloading() else LoadingState.Loading(null)
        // Set before the launch: on an immediate dispatcher the job shows its page before launch returns.
        reloadPending = true
        val job = scope.launch(env.ioDispatcher) {
            val result = access.call(target.account) { api -> firstChunk(api, target, filter, me, options) }
            synchronized(lock) {
                if (gen != generation) return@launch
                reloadPending = false
                mutableList.value = when (result) {
                    is BitbucketResult.Failure -> mutableList.value.failedWith(result.error)
                    is BitbucketResult.Success -> {
                        continuation = result.value.next
                        rememberBuilds(result.value.builds)
                        LoadingState.Loaded(PullRequestList(target.repository, result.value.rows, result.value.next != null))
                    }
                }
            }
        }
        reloadJob = job
        reloadFresh = options.cache == CachePolicy.BYPASS
        return job
    }

    private suspend fun firstChunk(api: BitbucketApi, target: ListTarget, filter: PullRequestFilter, me: User?, options: ReadOptions): BitbucketResult<Chunk> {
        if (filter.quickFilter != null && me == null) return unauthorized()
        if (filter.quickFilter != QuickFilter.NEEDS_MY_ATTENTION || me == null) return serverChunk(api, target, filter, me, null, options)
        val candidates = when (val read = attentionCandidates(api, target, filter, me, options)) {
            is BitbucketResult.Failure -> return read
            is BitbucketResult.Success -> read.value
        }
        return BitbucketResult.Success(attentionChunk(api, me, candidates, 0, options))
    }

    private suspend fun nextChunk(
        api: BitbucketApi,
        target: ListTarget,
        filter: PullRequestFilter,
        me: User?,
        next: Continuation,
        options: ReadOptions,
    ): BitbucketResult<Chunk> = when (next) {
        is Continuation.Server -> serverChunk(api, target, filter, me, next.cursor, options)
        is Continuation.Attention ->
            if (me == null) unauthorized() else BitbucketResult.Success(attentionChunk(api, me, next.candidates, next.position, options))
    }

    private suspend fun serverChunk(
        api: BitbucketApi,
        target: ListTarget,
        filter: PullRequestFilter,
        me: User?,
        cursor: PageCursor?,
        options: ReadOptions,
    ): BitbucketResult<Chunk> = when (val read = api.pullRequests.list(target.repository, filter.toQuery(me), PageRequest(pageLength, cursor), options)) {
        is BitbucketResult.Failure -> read
        is BitbucketResult.Success -> BitbucketResult.Success(Chunk(read.value.values, read.value.next?.let { Continuation.Server(it) }))
    }

    /**
     * My open reviews not yet approved and my own open pull requests, newest first and without duplicates:
     * everything that may need my attention. Closed pull requests never do, so they are not asked for, whatever
     * the state filter says; reviews I approved of other people's pull requests are left out at once.
     */
    private suspend fun attentionCandidates(
        api: BitbucketApi,
        target: ListTarget,
        filter: PullRequestFilter,
        me: User,
        options: ReadOptions,
    ): BitbucketResult<List<PullRequest>> = coroutineScope {
        if (PullRequestState.OPEN !in filter.states) return@coroutineScope BitbucketResult.Success(emptyList())
        val base = filter.toQuery(me).copy(states = setOf(PullRequestState.OPEN))
        val reviewing = async { readScan(api, target, base.copy(reviewerUuid = me.uuid), options) }
        val own = async { readScan(api, target, base.copy(authorUuid = me.uuid), options) }
        val reviews = when (val read = reviewing.await()) {
            is BitbucketResult.Failure -> return@coroutineScope read
            is BitbucketResult.Success -> read.value
        }
        val mine = when (val read = own.await()) {
            is BitbucketResult.Failure -> return@coroutineScope read
            is BitbucketResult.Success -> read.value
        }
        val merged = (reviews + mine).distinctBy { it.id }
            .filter { it.state == PullRequestState.OPEN && (it.author.uuid == me.uuid || it.awaitsReviewBy(me)) }
            .sortedWith(compareByDescending<PullRequest> { it.createdOn }.thenByDescending { it.id.number })
        BitbucketResult.Success(merged)
    }

    private suspend fun readScan(api: BitbucketApi, target: ListTarget, query: PullRequestQuery, options: ReadOptions): BitbucketResult<List<PullRequest>> {
        val read = readBounded(ATTENTION_SCAN_LIMIT) { api.pullRequests.list(target.repository, query, it, options) }
        if (read is BitbucketResult.Success && !read.value.complete) {
            DATA_LOG.info("Needs-my-attention scan of ${target.repository} stopped after $ATTENTION_SCAN_LIMIT pull requests")
        }
        return when (read) {
            is BitbucketResult.Failure -> read
            is BitbucketResult.Success -> BitbucketResult.Success(read.value.items)
        }
    }

    /** Takes candidates from [position] on until a page is full or they run out, checking my own a few at a time. */
    private suspend fun attentionChunk(api: BitbucketApi, me: User, candidates: List<PullRequest>, position: Int, options: ReadOptions): Chunk {
        val kept = mutableListOf<PullRequest>()
        var next = position
        val permits = Semaphore(ATTENTION_PARALLEL_CHECKS)
        val builds = ConcurrentHashMap<PrId, KnownBuild>()
        while (kept.size < pageLength && next < candidates.size) {
            val window = candidates.subList(next, minOf(candidates.size, next + pageLength - kept.size))
            val verdicts = coroutineScope {
                window.map { pr ->
                    async { if (pr.author.uuid == me.uuid) permits.withPermit { ownNeedsAttention(api, pr, options) { builds[pr.id] = it } } else true }
                }.awaitAll()
            }
            window.forEachIndexed { index, pr -> if (verdicts[index]) kept += pr }
            next += window.size
        }
        val keptIds = kept.map { it.id }.toSet()
        return Chunk(kept, if (next < candidates.size) Continuation.Attention(candidates, next) else null, builds.filterKeys { it in keptIds })
    }

    /**
     * Whether my own pull request has open work: open tasks, a failed build or an unresolved inline thread. When a
     * read fails the answer is unknown and the pull request is kept, so a busy server does not hide it. The build
     * state read on the way goes to [builds], so the row shows it without reading the statuses again.
     */
    private suspend fun ownNeedsAttention(api: BitbucketApi, pr: PullRequest, options: ReadOptions, builds: (KnownBuild) -> Unit): Boolean {
        if (pr.taskCount > 0) return true
        val statuses = when (val read = readAllPages { api.pullRequests.statuses(pr.id, it, options) }) {
            is BitbucketResult.Failure -> return true
            is BitbucketResult.Success -> read.value
        }
        builds(KnownBuild(pr.source.commitHash, combinedBuildState(statuses, pr.source.commitHash)))
        if (statuses.any { it.state == BuildState.FAILED }) return true
        if (pr.commentCount == 0) return false
        return when (val read = readAllPages { api.comments.list(pr.id, it, options).takingWhatThereIs() }) {
            is BitbucketResult.Failure -> true
            is BitbucketResult.Success -> read.value.any(Comment::isOpenThread)
        }
    }
}

/** True when [me] reviews this pull request of someone else and has not approved it (a change request counts). */
private fun PullRequest.awaitsReviewBy(me: User): Boolean =
    author.uuid != me.uuid && reviewers.any { it.uuid == me.uuid } && verdictOf(me) != ReviewVerdict.APPROVED

/** A thread that still wants an answer: an inline thread root that is neither resolved nor deleted. */
private fun Comment.isOpenThread(): Boolean = isInline && !isReply && !deleted && !pending && !isResolved

/** The query for this filter as seen by [me]; quick filters replace the author or reviewer they imply. */
internal fun PullRequestFilter.toQuery(me: User?): PullRequestQuery = PullRequestQuery(
    states = states,
    authorUuid = when (quickFilter) {
        QuickFilter.CREATED_BY_ME -> me?.uuid
        QuickFilter.NEEDS_MY_ATTENTION -> null
        else -> authorUuid
    },
    reviewerUuid = when (quickFilter) {
        QuickFilter.ASSIGNED_TO_ME -> me?.uuid
        QuickFilter.NEEDS_MY_ATTENTION -> null
        else -> reviewerUuid
    },
    destinationBranch = destinationBranch?.trim()?.takeIf { it.isNotEmpty() },
    titleContains = search?.trim()?.takeIf { it.isNotEmpty() },
    draft = if (draftOnly) true else null,
)

/** The project service. */
internal class PullRequestListServiceImpl(project: Project, scope: CoroutineScope) :
    PullRequestListService by PullRequestListCore(scope, PlatformDataEnvironment, { project.service<RepositoryResolver>() })
