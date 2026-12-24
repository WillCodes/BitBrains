package org.willcodes.bitbrains.core.data.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.api.BitbucketApi
import org.willcodes.bitbrains.core.api.CachePolicy
import org.willcodes.bitbrains.core.api.DiffMode
import org.willcodes.bitbrains.core.api.MergeRequest
import org.willcodes.bitbrains.core.api.MergeStatus
import org.willcodes.bitbrains.core.api.MergeTask
import org.willcodes.bitbrains.core.api.NewComment
import org.willcodes.bitbrains.core.api.NewTask
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.PullRequestUpdate
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.unsupportedOperation
import org.willcodes.bitbrains.core.data.ANCHOR_FIELD
import org.willcodes.bitbrains.core.data.CLOSED_PULL_REQUEST_FIELD
import org.willcodes.bitbrains.core.data.CONTENT_FIELD
import org.willcodes.bitbrains.core.data.FileChanges
import org.willcodes.bitbrains.core.data.MERGE_ACCEPTED_STATUS
import org.willcodes.bitbrains.core.data.MERGE_OUTCOME_UNKNOWN_STATUS
import org.willcodes.bitbrains.core.data.UnfinishedMerge
import org.willcodes.bitbrains.core.data.MAX_FILE_CONTENT_BYTES
import org.willcodes.bitbrains.core.data.MAX_FILE_DIFF_BYTES
import org.willcodes.bitbrains.core.data.CoreDataBundle
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.MergeReadiness
import org.willcodes.bitbrains.core.data.PullRequestChanges
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.Participant
import org.willcodes.bitbrains.core.model.ParticipantRole
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.RichText
import org.willcodes.bitbrains.core.model.TaskState
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.map
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How an asynchronous merge is followed: polls start [initialInterval] apart and back off by doubling up to
 * [maxInterval]; after [deadline] of waiting the outcome is reported as unknown.
 */
internal data class MergePolling(
    val initialInterval: Duration = 1.seconds,
    val maxInterval: Duration = 8.seconds,
    val deadline: Duration = 5.minutes,
)

/**
 * One pull request seen through one account. See [PullRequestSession] for the contract.
 *
 * - Loading: [start] loads the details; every other part loads once demanded ([load], [refresh], [readAgain]) and
 *   the details' first load has ended, each on its own (see [PartState] for coalescing and ordering). When the
 *   details are not found or not visible, the other parts are not read and show the same failure, until the
 *   details load; then the parts demanded so far load.
 * - Drafts: unpublished drafts of [key] are read from the draft store, when one is installed, and appended to
 *   [comments] and [tasks] as they change, also while the published items have not loaded.
 * - Mutations call Bitbucket on the IO dispatcher; on success they update the affected parts from the response
 *   before returning and re-read the parts the change also affects (merge checks after a verdict or a state
 *   change), never reusing a read that started before the change. Mutations that add to the activity feed
 *   re-read it in the background, revalidating the cached copy. On failure nothing changes.
 * - Where tasks are comments, comments and tasks are two lists of the same items: a change of one is made in the
 *   other as well, and a refresh of one refreshes the other once that has been asked for.
 * - After [dispose] every Bitbucket call and every refresh fails with `Unauthorized` and no work of the session
 *   keeps running.
 */
internal class PullRequestSessionImpl(
    override val key: ReviewKey,
    parentScope: CoroutineScope,
    private val env: DataEnvironment,
    initialUser: User?,
    private val mergePolling: MergePolling = MergePolling(),
    override val capabilities: ServerCapabilities = ServerCapabilities.CLOUD,
) : PullRequestSession {
    private val scope = parentScope.supervisedChildScope()
    private val access = ApiAccess(env)

    @Volatile
    private var disposed = false

    private val mutableUser = MutableStateFlow(initialUser)
    override val currentUser: StateFlow<User?> get() = mutableUser

    // Published items merged with drafts; recomputed synchronously whenever either side changes.
    private val mergeLock = Any()
    private var drafts: List<Draft> = emptyList()
    private val mergedComments = MutableStateFlow<LoadingState<List<ReviewComment>>>(LoadingState.INITIAL)
    private val mergedTasks = MutableStateFlow<LoadingState<List<ReviewTask>>>(LoadingState.INITIAL)

    /**
     * Requests to read the merge checks again in the background, each with its number, served one read at a time; see
     * [mergeChecksLater].
     */
    private val mergeChecksAgain = Channel<Long>(Channel.CONFLATED)

    /** The number of the latest such request, guarded by [mergeChecksAgain], and of the latest one whose read has run. */
    private var mergeChecksAsked = 0L
    private val mergeChecksServed = MutableStateFlow(0L)

    /**
     * Set once the drafts have been read (or turned out unreadable); until then lists are not shown as loaded. Written
     * and read under [mergeLock].
     */
    @Volatile
    private var draftsRead = false

    /** Set while the other parts are held back because the details could not be found or seen. */
    private val othersWithheld = AtomicBoolean(false)

    // What has been asked for, and what has loaded, guarded by demandLock.
    private val demandLock = Any()

    /** The parts asked for so far; the details always are. */
    private val demanded = hashSetOf(SessionPart.DETAILS)

    /** The parts whose first load has started. */
    private val started = hashSetOf(SessionPart.DETAILS)

    /** True once the details' first load has ended and they could be seen: demanded parts then load at once. */
    private var othersMayLoad = false

    /** Parts that a change made out of date before their first load: that load bypasses the response cache. */
    private val readFresh = HashSet<SessionPart>()

    private val extraRequests = AtomicLong()

    override fun extraRequests(): Long = extraRequests.get()

    /** Reads every page through [read], counting the requests a page made beyond its own; fails when the list is not complete. */
    private suspend fun <T> readAll(read: suspend (PageRequest) -> BitbucketResult<Page<T>>): BitbucketResult<List<T>> = readAllPages { counted(read(it)) }

    /** As [readAll], but a list the server cut short is returned saying so; only for lists shown with that said. */
    private suspend fun <T> readWhole(read: suspend (PageRequest) -> BitbucketResult<Page<T>>): BitbucketResult<WholeList<T>> = readWholeList { counted(read(it)) }

    private fun <T> counted(page: BitbucketResult<Page<T>>): BitbucketResult<Page<T>> {
        if (page is BitbucketResult.Success) extraRequests.addAndGet((page.value.requests - 1).coerceAtLeast(0).toLong())
        return page
    }

    private val detailsPart: PartState<PullRequest> = PartState(scope, onChange = ::onDetailsChanged) { options -> call { it.pullRequests.get(id, options) } }

    private val commentsPart: PartState<List<Comment>> = PartState(scope, onChange = ::publishComments) { options ->
        call { api ->
            var cutShort = false
            readAll { page -> api.comments.list(id, page, options).takingWhatThereIs { cutShort = true } }
                // Told before the comments are shown, so nobody takes one that is missing for deleted.
                .also { if (it is BitbucketResult.Success) commentsCutShort = cutShort }
        }
    }

    @Volatile
    override var commentsCutShort: Boolean = false
        private set

    private val tasksPart: PartState<List<PrTask>> = PartState(scope, onChange = ::publishTasks) { options ->
        call { api -> readAll { api.tasks.list(id, it, options) } }
    }

    private val statusesPart: PartState<List<BuildStatus>> = PartState(scope) { options ->
        call { api -> readAll { api.pullRequests.statuses(id, it, options) } }
    }

    private val mergeReadinessPart: PartState<MergeReadiness> = PartState(scope) { options ->
        call { api ->
            coroutineScope {
                val checks = async { api.pullRequests.mergeabilityChecks(id, options) }
                val conflicts = async { api.pullRequests.conflicts(id, options) }
                both(checks.await(), conflicts.await(), ::MergeReadiness)
            }
        }
    }

    private val changesPart: PartState<PullRequestChanges> = PartState(scope) { options ->
        call { api ->
            coroutineScope {
                val commits = async { readAll { api.pullRequests.commits(id, it, options) } }
                val files = async { readWhole { api.pullRequests.diffstat(id, it, options) } }
                both(commits.await(), files.await()) { listed, changed -> PullRequestChanges(listed, changed.items, changed.cutShort) }
            }
        }
    }

    /** Bitbucket lists activity newest first; the session shows it oldest first, as a timeline reads, entries of the same time included. */
    private val activityPart: PartState<List<ActivityEvent>> = PartState(scope) { options ->
        call { api -> readAll { api.pullRequests.activity(id, it, options) } }.map { events -> events.asReversed().sortedBy { it.date } }
    }

    private val parts: Map<SessionPart, PartState<*>> = mapOf(
        SessionPart.DETAILS to detailsPart,
        SessionPart.COMMENTS to commentsPart,
        SessionPart.TASKS to tasksPart,
        SessionPart.STATUSES to statusesPart,
        SessionPart.MERGE_READINESS to mergeReadinessPart,
        SessionPart.CHANGES to changesPart,
        SessionPart.ACTIVITY to activityPart,
    )

    override val details: StateFlow<LoadingState<PullRequest>> get() = detailsPart.state
    override val comments: StateFlow<LoadingState<List<ReviewComment>>> get() = mergedComments
    override val tasks: StateFlow<LoadingState<List<ReviewTask>>> get() = mergedTasks
    override val statuses: StateFlow<LoadingState<List<BuildStatus>>> get() = statusesPart.state
    override val mergeReadiness: StateFlow<LoadingState<MergeReadiness>> get() = mergeReadinessPart.state
    override val changes: StateFlow<LoadingState<PullRequestChanges>> get() = changesPart.state
    override val activity: StateFlow<LoadingState<List<ActivityEvent>>> get() = activityPart.state

    /** Starts watching drafts and loading: the details first, then the other parts demanded meanwhile. */
    fun start() {
        scope.launch(env.ioDispatcher) { watchDrafts() }
        scope.launch {
            for (request in mergeChecksAgain) {
                followUp(MERGE_CHECKS)
                mergeChecksServed.value = request
            }
        }
        scope.launch {
            detailsPart.reload(ReadOptions.DEFAULT)
            val others = parts.filterKeys { it != SessionPart.DETAILS }.values
            val failure = (detailsPart.state.value as? LoadingState.Failed)?.error
            if (failure is BitbucketError.NotFound || failure is BitbucketError.Forbidden) {
                // The pull request cannot be seen, so neither can anything on it: nothing more is asked.
                others.forEach { it.fail(failure, dropValue = true) }
                synchronized(demandLock) { started.retainAll(setOf(SessionPart.DETAILS)) }
                // Marked as held back only once every part has failed, so a details refresh that lands meanwhile
                // cannot start loads that the failures above would then overwrite.
                othersWithheld.set(true)
                // The details may have loaded meanwhile (a refresh); then the others load after all.
                if (detailsPart.state.value is LoadingState.Loaded) onDetailsChanged()
            } else {
                startDemanded()
            }
        }
    }

    /** Once the details load after being unreachable, the parts demanded so far load too. */
    private fun onDetailsChanged() {
        if (detailsPart.state.value !is LoadingState.Loaded || !othersWithheld.compareAndSet(true, false)) return
        scope.launch { startDemanded() }
    }

    /** Lets demanded parts load from now on, and starts those demanded so far. */
    private fun startDemanded() {
        val due = synchronized(demandLock) {
            othersMayLoad = true
            firstLoads(demanded)
        }
        due.forEach { (part, options) -> part.request(options) }
    }

    /** The first loads of those of [wanted] that have none yet, marked started; under [demandLock]. */
    private fun firstLoads(wanted: Set<SessionPart>): List<Pair<PartState<*>, ReadOptions>> {
        val due = wanted - started
        started += due
        return due.mapNotNull { part ->
            val options = if (readFresh.remove(part)) ReadOptions.FRESH else ReadOptions.DEFAULT
            parts[part]?.let { it to options }
        }
    }

    override fun load(parts: Set<SessionPart>) {
        if (disposed) return
        val due = synchronized(demandLock) {
            demanded += parts
            if (othersMayLoad && !othersWithheld.get()) firstLoads(parts) else emptyList()
        }
        due.forEach { (part, options) -> part.request(options) }
    }

    override fun startedParts(): Set<SessionPart> = synchronized(demandLock) { started.toSet() }

    /** Marks [parts] demanded and loaded from now on, for loads asked for explicitly. */
    private fun demandedNow(parts: Set<SessionPart>) = synchronized(demandLock) {
        demanded += parts
        started += parts
        readFresh -= parts
    }

    /** The parts of [wanted] that have loaded, or are loading; the others are marked to read afresh when they first load. */
    private fun startedOf(wanted: Set<SessionPart>): Set<SessionPart> = synchronized(demandLock) {
        readFresh += wanted - started
        wanted.intersect(started)
    }

    /**
     * Loads again every part that failed as `Unauthorized`, for when the session's account has become usable
     * again (signed in again, or its token is back), except the parts in [skip]. Other failures stay until a refresh.
     */
    fun reloadUnauthorized(skip: Set<SessionPart> = emptySet()) {
        if (disposed) return
        parts.filterKeys { it !in skip }.values
            .filter { (it.state.value as? LoadingState.Failed)?.error is BitbucketError.Unauthorized }
            .forEach { it.request(ReadOptions.DEFAULT) }
    }

    /** The parts that failed as `Unauthorized` and show that failure now. */
    fun unauthorizedParts(): Set<SessionPart> =
        if (disposed) emptySet() else parts.filterValues { (it.state.value as? LoadingState.Failed)?.error is BitbucketError.Unauthorized }.keys

    /** Records who is signed in to the session's account. */
    fun updateUser(user: User?) {
        mutableUser.value = user
    }

    /**
     * Stops all work of the session. When the account signed out ([signedOut]), every part is replaced by an
     * `Unauthorized` failure so no data of that account stays on show.
     */
    fun dispose(signedOut: Boolean) {
        disposed = true
        parts.values.forEach { it.close() }
        scope.cancel()
        if (signedOut) {
            parts.values.forEach { it.fail(BitbucketError.Unauthorized(), dropValue = true) }
            mutableUser.value = null
        }
    }

    /** True once [dispose] ran. */
    val isDisposed: Boolean get() = disposed

    /** The session's own work, for checking that disposal leaves nothing running. */
    internal val job: Job get() = scope.coroutineContext[Job] ?: error("A session scope always has a job")

    /**
     * [parts], and where tasks are comments the other of the two lists as well once it has been asked for: a task
     * changed on the server changed in both.
     */
    private fun inStep(parts: Set<SessionPart>): Set<SessionPart> =
        if (!capabilities.tasksAreComments || parts.none { it in TASKS_AND_COMMENTS }) parts else parts + startedParts().intersect(TASKS_AND_COMMENTS)

    override suspend fun refresh(parts: Set<SessionPart>, bypassCache: Boolean) = refreshParts(inStep(parts), bypassCache)

    private suspend fun refreshParts(parts: Set<SessionPart>, bypassCache: Boolean) {
        val requested = parts.mapNotNull { this.parts[it] }
        if (disposed) {
            requested.forEach { it.fail(BitbucketError.Unauthorized()) }
            return
        }
        demandedNow(parts)
        val options = if (bypassCache) ReadOptions.FRESH else ReadOptions.DEFAULT
        requested.map { it.request(options) }.joinAll()
    }

    override suspend fun readAgain(parts: Set<SessionPart>) = readPartsAgain(inStep(parts))

    private suspend fun readPartsAgain(parts: Set<SessionPart>) {
        val requested = parts.mapNotNull { this.parts[it] }
        if (disposed) {
            requested.forEach { it.fail(BitbucketError.Unauthorized()) }
            return
        }
        demandedNow(parts)
        // Invalidating first makes a load already running read once more, so what is awaited was read after this call.
        requested.map {
            it.invalidate()
            it.request(ReadOptions.FRESH)
        }.joinAll()
    }

    // ---- revision reads ----

    /** A diff of named files is read up to [MAX_FILE_DIFF_BYTES]; a whole diff up to the client's limit. */
    private fun diffOptions(paths: List<String>): ReadOptions = if (paths.isEmpty()) ReadOptions.DEFAULT else ReadOptions(maxBytes = MAX_FILE_DIFF_BYTES)

    override suspend fun diff(paths: List<String>): BitbucketResult<String> = call { it.pullRequests.diff(id, paths, diffOptions(paths)) }

    override suspend fun diffBetween(from: String, to: String, paths: List<String>): BitbucketResult<String> =
        withSourceRepo { api, repo -> api.repositories.diffBetween(repo, source = to, destination = from, mode = DiffMode.DIRECT, paths = paths, options = diffOptions(paths)) }

    override suspend fun changesBetween(from: String, to: String): BitbucketResult<FileChanges> =
        withSourceRepo { api, repo ->
            readFileChanges { api.repositories.diffstatBetween(repo, source = to, destination = from, mode = DiffMode.DIRECT, page = it) }
        }

    override suspend fun commitDiff(commit: String, paths: List<String>): BitbucketResult<String> =
        withSourceRepo { api, repo -> api.repositories.commitDiff(repo, commit, paths, diffOptions(paths)) }

    override suspend fun commitChanges(commit: String): BitbucketResult<FileChanges> =
        withSourceRepo { api, repo -> readFileChanges { api.repositories.commitDiffstat(repo, commit, it) } }

    override suspend fun diffAsOf(source: String, destination: String, paths: List<String>): BitbucketResult<String> =
        withSourceRepo { api, repo -> api.repositories.diffBetween(repo, source = source, destination = destination, mode = DiffMode.MERGE_BASE, paths = paths, options = diffOptions(paths)) }

    override suspend fun fileContent(revision: String, path: String): BitbucketResult<FileContent> =
        withSourceRepo { api, repo -> api.repositories.fileContent(repo, revision, path, MAX_FILE_CONTENT_BYTES) }

    override suspend fun sourceTip(): BitbucketResult<String?> = withSourceRepo { api, repo ->
        val branch = detailsPart.state.value.lastValue?.source?.branch ?: return@withSourceRepo BitbucketResult.Success(null)
        api.repositories.branch(repo, branch, ReadOptions.FRESH).map { it?.commitHash }
    }

    /** Runs [block] against the pull request's source repository, read from the details (loaded if need be). */
    private suspend fun <T> withSourceRepo(block: suspend (BitbucketApi, RepoRef) -> BitbucketResult<T>): BitbucketResult<T> = call { api ->
        val known = detailsPart.state.value.lastValue?.source?.repository
        val repo = known ?: when (val read = api.pullRequests.get(id)) {
            is BitbucketResult.Success -> read.value.source.repository
            is BitbucketResult.Failure -> return@call read
        }
        block(api, repo)
    }

    // ---- comments ----

    override suspend fun postComment(text: String, anchor: CommentAnchor?, parentId: Long?): BitbucketResult<Comment> {
        if (text.isBlank()) return refused(CONTENT_FIELD, "refusal.comment.blank")
        if (anchor != null && parentId != null) return refused(ANCHOR_FIELD, "refusal.reply.anchored")
        val comment = NewComment(text, anchor, parentId)
        return mutate({ it.comments.create(id, comment) }, addsActivity = true) { created ->
            val isNew = commentsPart.state.value.lastValue?.none { it.id == created.id } ?: false
            commentsPart.change { list -> list?.upsert(created) { it.id } }
            if (isNew) adjustCounts(comments = +1)
        }
    }

    override suspend fun editComment(commentId: Long, text: String): BitbucketResult<Comment> =
        mutate({ it.comments.edit(id, commentId, text) }) { edited -> storeComment(edited) }

    override suspend fun editComment(commentId: Long, text: String, begunFrom: String): BitbucketResult<Comment> =
        changedSince(commentId, begunFrom) ?: editComment(commentId, text)

    /**
     * Where the server numbers versions, why a text the user changed from [begunFrom] may not replace the one the
     * comment [commentId] has now: `Conflict` when that is another one. Each write is sent with the version read just
     * before it, so without this look a change made while the user was typing would be overwritten unseen.
     */
    private suspend fun changedSince(commentId: Long, begunFrom: String): BitbucketResult.Failure? {
        // Said by what the server offers, never by whether the details are loaded: only one with tasks as comments numbers them.
        if (!capabilities.tasksAreComments) return null
        return when (val now = commentText(commentId)) {
            is BitbucketResult.Failure -> now
            is BitbucketResult.Success -> BitbucketResult.Failure(BitbucketError.Conflict()).takeIf { !sameText(now.value, begunFrom) }
        }
    }

    override suspend fun commentText(commentId: Long): BitbucketResult<String> =
        call { it.comments.get(id, commentId, ReadOptions.FRESH) }.map { it.content.raw }

    private fun sameText(a: String, b: String): Boolean = a.replace("\r\n", "\n").trimEnd() == b.replace("\r\n", "\n").trimEnd()

    override suspend fun setTask(commentId: Long, task: Boolean): BitbucketResult<Comment> {
        if (!capabilities.tasksAreComments) return BitbucketResult.Failure(unsupportedOperation())
        return mutate({ it.tasks.setTask(id, commentId, task) }) { changed ->
            storeComment(changed)
            mergeChecksLater()
        }
    }

    /** Shows [answer], a change's answer about one comment, in the comments and, where a task is a comment, in the tasks. */
    private fun storeComment(answer: Comment) {
        val before = shownComment(answer.id)
        val updated = answer.inPlaceOf(before)
        commentsPart.change { list -> list?.upsert(updated) { it.id } }
        if (!capabilities.tasksAreComments) return
        val counted = shownTask(answer.id)?.counts() ?: before?.let { it.task == TaskState.UNRESOLVED && !it.pending }
        val task = updated.asTask()
        tasksPart.change { list -> if (task == null) list?.filterNot { it.id == updated.id } else list?.upsert(task) { it.id } }
        countTask(counted, task?.counts() == true)
    }

    /**
     * This answer where [before], the same comment as shown, has its place: an answer about a single comment may leave
     * out what it replies to, and does not say whether its lines are outdated.
     */
    private fun Comment.inPlaceOf(before: Comment?): Comment {
        if (before == null) return this
        val placed = if (parentId != null || before.parentId == null) this else copy(parentId = before.parentId)
        if (!capabilities.tasksAreComments) return placed
        return when {
            placed.anchor == null && placed.filePath == null -> placed.copy(
                anchor = before.anchor,
                filePath = before.filePath,
                outdated = before.outdated,
                sourceRevision = before.sourceRevision,
                destinationRevision = before.destinationRevision,
            )
            placed.anchor == before.anchor -> placed.copy(outdated = placed.outdated || before.outdated)
            else -> placed
        }
    }

    private fun shownComment(commentId: Long): Comment? = commentsPart.state.value.lastValue?.firstOrNull { it.id == commentId }

    private fun shownTask(taskId: Long): PrTask? = tasksPart.state.value.lastValue?.firstOrNull { it.id == taskId }

    override suspend fun deleteComment(commentId: Long): BitbucketResult<Unit> {
        val before = shownComment(commentId)
        val wasTask = capabilities.tasksAreComments && (before?.task != null || shownTask(commentId) != null)
        return mutate({ it.comments.delete(id, commentId) }) {
            if (capabilities.deletedCommentsStay) {
                commentsPart.change { list ->
                    list?.map { if (it.id == commentId) it.copy(content = RichText("", ""), deleted = true) else it }
                }
            } else {
                commentsPart.change { list -> list?.filterNot { it.id == commentId } }
            }
            if (before != null && !before.deleted && !before.pending) adjustCounts(comments = -1)
            if (wasTask) dropTask(commentId)
        }
    }

    /** Leaves out the task [taskId], which was deleted. */
    private fun dropTask(taskId: Long) {
        val before = shownTask(taskId)
        tasksPart.change { list -> list?.filterNot { it.id == taskId } }
        countTask(before?.counts(), false)
        mergeChecksLater()
    }

    /** Moves the open-task count for one task counted [before] (null when not known: the count is then left) and [now]. */
    private fun countTask(before: Boolean?, now: Boolean) {
        if (before != null && before != now) adjustCounts(tasks = if (now) +1 else -1)
    }

    override suspend fun resolveThread(commentId: Long): BitbucketResult<Unit> =
        mutate({ api -> api.comments.resolve(id, commentId) }) { resolution ->
            commentsPart.change { list -> list?.map { if (it.id == commentId) it.copy(resolution = resolution) else it } }
        }.map { }

    override suspend fun reopenThread(commentId: Long): BitbucketResult<Unit> =
        mutate({ it.comments.reopen(id, commentId) }) {
            commentsPart.change { list -> list?.map { if (it.id == commentId) it.copy(resolution = null) else it } }
        }

    // ---- tasks ----

    override suspend fun createTask(text: String, commentId: Long?): BitbucketResult<PrTask> {
        if (text.isBlank()) return refused(CONTENT_FIELD, "refusal.task.blank")
        val task = NewTask(text, commentId)
        return mutate({ it.tasks.create(id, task) }) { created ->
            mergeChecksLater()
            val isNew = tasksPart.state.value.lastValue?.none { it.id == created.id } ?: false
            tasksPart.change { list -> list?.upsert(created) { it.id } }
            if (isNew && created.counts()) adjustCounts(tasks = +1)
            if (capabilities.tasksAreComments) storeTaskComment(created)
        }
    }

    /** Shows the task [created] among the comments, where it is one. */
    private fun storeTaskComment(created: PrTask) {
        val isNew = commentsPart.state.value.lastValue?.none { it.id == created.id } ?: false
        commentsPart.change { list ->
            val parent = created.commentId?.let { parentId -> list?.firstOrNull { it.id == parentId } }
            list?.upsert(created.asComment(parent)) { it.id }
        }
        if (isNew) adjustCounts(comments = +1)
        refreshActivityLater()
    }

    override suspend fun editTask(taskId: Long, text: String): BitbucketResult<PrTask> =
        mutate({ it.tasks.edit(id, taskId, text) }) { edited -> replaceTask(edited) }

    override suspend fun editTask(taskId: Long, text: String, begunFrom: String): BitbucketResult<PrTask> =
        changedSince(taskId, begunFrom) ?: editTask(taskId, text)

    override suspend fun resolveTask(taskId: Long): BitbucketResult<PrTask> =
        mutate({ it.tasks.resolve(id, taskId) }) {
            replaceTask(it)
            mergeChecksLater()
        }

    override suspend fun reopenTask(taskId: Long): BitbucketResult<PrTask> =
        mutate({ it.tasks.reopen(id, taskId) }) {
            replaceTask(it)
            mergeChecksLater()
        }

    override suspend fun deleteTask(taskId: Long): BitbucketResult<Unit> {
        val before = tasksPart.state.value.lastValue?.firstOrNull { it.id == taskId }
        return mutate({ it.tasks.delete(id, taskId) }) {
            mergeChecksLater()
            tasksPart.change { list -> list?.filterNot { it.id == taskId } }
            if (before != null && before.counts()) adjustCounts(tasks = -1)
            if (capabilities.tasksAreComments && shownComment(taskId) != null) {
                commentsPart.change { list -> list?.filterNot { it.id == taskId } }
                adjustCounts(comments = -1)
            }
        }
    }

    private fun replaceTask(answer: PrTask) {
        val before = shownTask(answer.id)
        val comment = if (capabilities.tasksAreComments) shownComment(answer.id) else null
        // An answer about a single task may leave out the comment it replies to.
        val updated = if (answer.commentId != null) answer else answer.copy(commentId = before?.commentId ?: comment?.parentId)
        tasksPart.change { list -> list?.upsert(updated) { it.id } }
        countTask(before?.counts() ?: comment?.let { it.task == TaskState.UNRESOLVED && !it.pending }, updated.counts())
        if (capabilities.tasksAreComments) {
            commentsPart.change { list ->
                list?.map { shown ->
                    when {
                        shown.id != updated.id -> shown
                        // The time of a change of the state alone would make the comment look edited.
                        shown.content.raw == updated.content.raw -> shown.copy(task = updated.state)
                        else -> shown.copy(content = updated.content, updatedOn = updated.updatedOn ?: shown.updatedOn, task = updated.state)
                    }
                }
            }
        }
    }

    /** This comment as the task list has it, or null when it is a plain comment. */
    private fun Comment.asTask(): PrTask? = task?.let { state ->
        PrTask(id, pullRequest, content, state, creator = author, createdOn = createdOn, updatedOn = updatedOn, commentId = parentId, pending = pending)
    }

    /** This task as the comment list has it, at the place of the comment it replies to, if any. */
    private fun PrTask.asComment(parent: Comment?): Comment = Comment(
        id = id,
        pullRequest = pullRequest,
        author = creator,
        content = content,
        createdOn = createdOn,
        updatedOn = updatedOn,
        parentId = commentId,
        anchor = parent?.anchor,
        outdated = parent?.outdated == true,
        pending = pending,
        sourceRevision = parent?.sourceRevision,
        destinationRevision = parent?.destinationRevision,
        filePath = parent?.filePath,
        task = state,
    )

    /** Whether a task is in the pull request's open-task count. */
    private fun PrTask.counts(): Boolean = state == TaskState.UNRESOLVED && !pending

    // ---- verdicts ----

    override suspend fun approve(): BitbucketResult<Unit> {
        closedRefusal()?.let { return it }
        return mutate({ it.pullRequests.approve(id) }, followUp = MERGE_CHECKS, addsActivity = true) { storeParticipant(it) }.map { }
    }

    override suspend fun requestChanges(): BitbucketResult<Unit> {
        closedRefusal()?.let { return it }
        return mutate({ it.pullRequests.requestChanges(id) }, followUp = MERGE_CHECKS, addsActivity = true) { storeParticipant(it) }.map { }
    }

    override suspend fun removeApproval(): BitbucketResult<Unit> = withdrawVerdict(ReviewVerdict.APPROVED) { it.pullRequests.removeApproval(id) }

    override suspend fun removeChangeRequest(): BitbucketResult<Unit> =
        withdrawVerdict(ReviewVerdict.CHANGES_REQUESTED) { it.pullRequests.removeChangeRequest(id) }

    private suspend fun withdrawVerdict(verdict: ReviewVerdict, block: suspend (BitbucketApi) -> BitbucketResult<Unit>): BitbucketResult<Unit> {
        val me = mutableUser.value
        // Without knowing who is signed in, the participant entry cannot be patched; re-read the details instead.
        val followUp = if (me == null) MERGE_CHECKS + SessionPart.DETAILS else MERGE_CHECKS
        return mutate(block, followUp = followUp, addsActivity = true) {
            if (me != null) {
                detailsPart.change { pr ->
                    pr?.copy(participants = pr.participants.map { if (it.user.uuid == me.uuid && it.verdict == verdict) it.copy(verdict = ReviewVerdict.NONE) else it })
                }
            }
        }
    }

    private fun storeParticipant(entry: Participant) {
        if (mutableUser.value == null) mutableUser.value = entry.user
        detailsPart.change { pr ->
            pr?.copy(participants = pr.participants.upsert(entry.copy(role = roleIn(pr, entry))) { it.user.uuid })
        }
    }

    private fun roleIn(pr: PullRequest, entry: Participant): ParticipantRole =
        if (pr.reviewers.any { it.uuid == entry.user.uuid }) ParticipantRole.REVIEWER else entry.role

    // ---- details and state ----

    /** The server's version number of the pull request as shown, which its changes are sent with; null where it has none. */
    private val shownRevision: Int? get() = detailsPart.state.value.lastValue?.revision

    /**
     * [mutate] for a change of the pull request itself, sent with [revision], the version shown: when the server refuses it because
     * the pull request moved on, what it is now is read once, and the refusal is returned for the user to decide.
     */
    private suspend fun <T> change(
        followUp: Set<SessionPart> = emptySet(),
        block: suspend (api: BitbucketApi, revision: Int?) -> BitbucketResult<T>,
        revision: Int? = shownRevision,
        onSuccess: (T) -> Unit,
    ): BitbucketResult<T> {
        val result = mutate({ block(it, revision) }, followUp, addsActivity = true, onSuccess)
        if (revision != null && result is BitbucketResult.Failure && result.error is BitbucketError.Conflict) followUp(MOVED_ON)
        return result
    }

    override suspend fun updateDetails(title: String?, description: String?): BitbucketResult<PullRequest> {
        // Nothing to change: answer with the current details, read afresh, and show them.
        if (title == null && description == null) return mutate({ it.pullRequests.get(id, ReadOptions.FRESH) }) { storeDetails(it) }
        return change(
            block = { api, revision -> updateKeepingReviewers(api) { PullRequestUpdate(title = title, description = description, reviewerUuids = it, revision = revision) } },
        ) { storeDetails(it) }
    }

    override suspend fun updateDetails(title: String?, description: String?, reviewerUuids: List<String>): BitbucketResult<PullRequest> =
        updateDetails(title, description, reviewerUuids, shownRevision)

    override suspend fun updateDetails(title: String?, description: String?, reviewerUuids: List<String>, begunFrom: Int?): BitbucketResult<PullRequest> {
        if (title == null && description == null) return setReviewers(reviewerUuids, begunFrom)
        // The merge checks follow the reviewers; read them again only when the reviewers sent are not those shown.
        val known = detailsPart.state.value.lastValue?.let(::reviewerUuidsOf)
        val followUp = if (known != null && known.toSet() == reviewerUuids.toSet()) emptySet() else MERGE_CHECKS
        return change(
            followUp,
            { api, revision -> api.pullRequests.update(id, PullRequestUpdate(title = title, description = description, reviewerUuids = reviewerUuids, revision = revision)) },
            begunFrom,
        ) { storeDetails(it) }
    }

    /**
     * Sends [update] with the reviewers as Bitbucket has them now (read afresh just before), so a change that does not
     * mean to change them keeps them, also one added since the session last read the details; a failed read refuses
     * the change with the read's error.
     */
    private suspend fun updateKeepingReviewers(api: BitbucketApi, update: (List<String>) -> PullRequestUpdate): BitbucketResult<PullRequest> =
        when (val read = api.pullRequests.get(id, ReadOptions.FRESH)) {
            is BitbucketResult.Success -> api.pullRequests.update(id, update(reviewerUuidsOf(read.value)))
            is BitbucketResult.Failure -> read
        }

    /** A pull request's reviewers as an update sends them: uuids, the author left out. */
    private fun reviewerUuidsOf(pr: PullRequest): List<String> = pr.reviewers.map { it.uuid }.filter { it != pr.author.uuid }

    override suspend fun setReviewers(reviewerUuids: List<String>): BitbucketResult<PullRequest> = setReviewers(reviewerUuids, shownRevision)

    private suspend fun setReviewers(reviewerUuids: List<String>, begunFrom: Int?): BitbucketResult<PullRequest> =
        change(MERGE_CHECKS, { api, revision -> api.pullRequests.update(id, PullRequestUpdate(reviewerUuids = reviewerUuids, revision = revision)) }, begunFrom) { storeDetails(it) }

    override suspend fun setDraft(draft: Boolean): BitbucketResult<PullRequest> {
        closedRefusal()?.let { return it }
        return change(
            MERGE_CHECKS,
            { api, revision -> updateKeepingReviewers(api) { PullRequestUpdate(draft = draft, reviewerUuids = it, revision = revision) } },
        ) { storeDetails(it) }
    }

    override suspend fun decline(reason: String?): BitbucketResult<PullRequest> {
        closedRefusal()?.let { return it }
        return change(MERGE_CHECKS, { api, revision -> api.pullRequests.decline(id, reason, revision) }) { storeDetails(it) }
    }

    override suspend fun reopen(): BitbucketResult<PullRequest> =
        change(MERGE_CHECKS, { api, revision -> api.pullRequests.reopen(id, revision) }) { storeDetails(it) }

    override suspend fun merge(strategy: MergeStrategy, message: String?, closeSourceBranch: Boolean): BitbucketResult<PullRequest> {
        closedRefusal()?.let { return it }
        unfinishedMerge = null
        mutableSourceBranchKept.value = null
        val revision = shownRevision
        val task = when (val started = call { it.pullRequests.merge(id, MergeRequest(strategy, message, closeSourceBranch, revision)) }) {
            is BitbucketResult.Success -> started.value
            is BitbucketResult.Failure -> {
                val error = started.error
                // Something the checks shown do not say may keep it from being merged by now.
                when (error) {
                    is BitbucketError.Conflict -> followUp(MOVED_ON)
                    is BitbucketError.Forbidden -> followUp(MERGE_CHECKS)
                    is BitbucketError.Rejected -> if (!error.isLocalRefusal) followUp(MERGE_CHECKS)
                    else -> Unit
                }
                return started
            }
        }
        return when (val outcome = followMerge(task)) {
            is MergeOutcome.Merged -> {
                if (!disposed) {
                    storeDetails(outcome.pullRequest)
                    mutableSourceBranchKept.value = outcome.sourceBranchKept
                    followUp(MERGE_CHECKS)
                    refreshActivityLater()
                }
                BitbucketResult.Success(outcome.pullRequest)
            }
            is MergeOutcome.Refused -> afterUnfinishedMerge(outcome.error)
            MergeOutcome.Unknown, MergeOutcome.Unanswered -> {
                unfinishedMerge = task
                val unknown = BitbucketError.Unexpected(MERGE_OUTCOME_UNKNOWN_STATUS, CoreDataBundle.message("merge.outcome.unknown"))
                afterUnfinishedMerge(unknown)
                if (outcome == MergeOutcome.Unanswered) return mergedMeanwhile(task) ?: BitbucketResult.Failure(unknown)
                // Bitbucket may have finished the merge while the polls were failing.
                detailsPart.state.value.lastValue?.takeIf { it.state == PullRequestState.MERGED }
                    ?.let { BitbucketResult.Success(it) }
                    ?: BitbucketResult.Failure(unknown)
            }
            MergeOutcome.Accepted -> {
                val accepted = BitbucketError.Unexpected(MERGE_ACCEPTED_STATUS, CoreDataBundle.message("merge.accepted"))
                afterUnfinishedMerge(accepted)
                mergedMeanwhile(task) ?: BitbucketResult.Failure(accepted)
            }
        }
    }

    /**
     * The pull request when the details just read say that it is merged after all, the merge of [task] settled with it
     * (a source branch it left is then told as usual); null while it is not merged.
     */
    private suspend fun mergedMeanwhile(task: MergeTask): BitbucketResult<PullRequest>? {
        val merged = detailsPart.state.value.lastValue?.takeIf { it.state == PullRequestState.MERGED } ?: return null
        unfinishedMerge = task
        return BitbucketResult.Success((checkUnfinishedMerge() as? UnfinishedMerge.Merged)?.pullRequest ?: merged)
    }

    /** The task of the last merge whose outcome was unknown, until Bitbucket says how it ended. */
    @Volatile
    private var unfinishedMerge: MergeTask? = null

    override suspend fun checkUnfinishedMerge(): UnfinishedMerge {
        val task = unfinishedMerge ?: return UnfinishedMerge.None
        val outcome = when (val read = call { it.pullRequests.mergeStatus(task) }) {
            is BitbucketResult.Success -> when (val status = read.value) {
                MergeStatus.Pending, MergeStatus.Accepted -> return UnfinishedMerge.Pending
                MergeStatus.Unanswered -> return UnfinishedMerge.Unanswered
                is MergeStatus.Merged -> {
                    if (!disposed) {
                        storeDetails(status.pullRequest)
                        mutableSourceBranchKept.value = status.sourceBranchKept
                        followUp(MERGE_CHECKS)
                        refreshActivityLater()
                    }
                    UnfinishedMerge.Merged(status.pullRequest)
                }
                is MergeStatus.Failed -> UnfinishedMerge.Failed(status.error)
            }
            is BitbucketResult.Failure -> when (read.error) {
                is BitbucketError.NotFound -> UnfinishedMerge.None
                else -> return UnfinishedMerge.Unreadable(read.error)
            }
        }
        if (unfinishedMerge == task) unfinishedMerge = null
        return outcome
    }

    private val mutableSourceBranchKept = MutableStateFlow<BitbucketError?>(null)
    override val sourceBranchKept: StateFlow<BitbucketError?> get() = mutableSourceBranchKept

    private sealed interface MergeOutcome {
        data class Merged(val pullRequest: PullRequest, val sourceBranchKept: BitbucketError?) : MergeOutcome

        data class Refused(val error: BitbucketError) : MergeOutcome

        data object Unknown : MergeOutcome

        /** The server took the merge, but the pull request is still open. */
        data object Accepted : MergeOutcome

        /** The answer to the merge was lost: it may still complete, and there is no progress to follow. */
        data object Unanswered : MergeOutcome
    }

    /**
     * Polls the merge until it finishes. Answers that say nothing about the merge itself (no network, a server
     * error, rate limiting) are retried with a growing interval, waiting as long as Bitbucket asks when rate
     * limited, until the deadline; then the outcome is unknown.
     */
    private suspend fun followMerge(task: MergeTask): MergeOutcome {
        var waited = Duration.ZERO
        var interval = mergePolling.initialInterval
        while (true) {
            val wait = when (val read = call { it.pullRequests.mergeStatus(task) }) {
                is BitbucketResult.Success -> when (val status = read.value) {
                    is MergeStatus.Merged -> return MergeOutcome.Merged(status.pullRequest, status.sourceBranchKept)
                    is MergeStatus.Failed -> return MergeOutcome.Refused(status.error)
                    MergeStatus.Pending -> interval
                    MergeStatus.Accepted -> return MergeOutcome.Accepted
                    MergeStatus.Unanswered -> return MergeOutcome.Unanswered
                }
                is BitbucketResult.Failure -> when (val error = read.error) {
                    is BitbucketError.Network, is BitbucketError.Server -> interval
                    is BitbucketError.RateLimited -> error.retryAfter?.let { maxOf(it, interval) } ?: interval
                    else -> return MergeOutcome.Refused(error)
                }
            }
            if (waited + wait > mergePolling.deadline) return MergeOutcome.Unknown
            env.delay(wait)
            waited += wait
            interval = minOf(interval * 2, mergePolling.maxInterval)
        }
    }

    /** A merge that started may still finish on Bitbucket's side: re-read the state, then report [error]. */
    private suspend fun afterUnfinishedMerge(error: BitbucketError): BitbucketResult<PullRequest> {
        followUp(setOf(SessionPart.DETAILS, SessionPart.MERGE_READINESS))
        return BitbucketResult.Failure(error)
    }

    private fun storeDetails(updated: PullRequest) {
        detailsPart.change { old ->
            var kept = updated
            // An update answer may come without the rendered description; keep the one shown when the text is the same.
            if (kept.descriptionHtml == null && old != null && old.description == kept.description) {
                kept = kept.copy(descriptionHtml = old.descriptionHtml)
            }
            // Only a read of the pull request asks for the target branch's merge strategies; other answers keep the known ones.
            if (kept.mergeStrategies.isEmpty() && old != null && old.destination.branch == kept.destination.branch) {
                kept = kept.copy(mergeStrategies = old.mergeStrategies, defaultMergeStrategy = kept.defaultMergeStrategy ?: old.defaultMergeStrategy)
            }
            kept
        }
    }

    /** Counts are adjusted locally until the next read of the details brings Bitbucket's own. */
    private fun adjustCounts(comments: Int = 0, tasks: Int = 0) {
        detailsPart.change { pr ->
            pr?.copy(
                commentCount = (pr.commentCount + comments).coerceAtLeast(0),
                taskCount = (pr.taskCount + tasks).coerceAtLeast(0),
            )
        }
    }

    /** Only a closed pull request is refused here; every other refusal is Bitbucket's. */
    private fun closedRefusal(): BitbucketResult.Failure? =
        detailsPart.state.value.lastValue?.takeIf { it.state != PullRequestState.OPEN }?.let {
            BitbucketResult.Failure(
                BitbucketError.Rejected(fieldErrors = mapOf(CLOSED_PULL_REQUEST_FIELD to CoreDataBundle.message("refusal.pull.request.closed"))),
            )
        }

    /** Input that cannot be sent to Bitbucket: `Rejected` naming [field], with a reason worded for display. */
    private fun refused(field: String, reasonKey: String): BitbucketResult.Failure =
        BitbucketResult.Failure(BitbucketError.Rejected(fieldErrors = mapOf(field to CoreDataBundle.message(reasonKey))))

    // ---- plumbing ----

    private suspend fun <T> call(block: suspend (BitbucketApi) -> BitbucketResult<T>): BitbucketResult<T> =
        if (disposed) unauthorized() else access.call(key.account, block = block)

    /**
     * Calls Bitbucket; on success, unless the session was disposed meanwhile, applies [onSuccess], re-reads
     * [followUp] and, when [addsActivity], re-reads the activity feed in the background.
     */
    private suspend fun <T> mutate(
        block: suspend (BitbucketApi) -> BitbucketResult<T>,
        followUp: Set<SessionPart> = emptySet(),
        addsActivity: Boolean = false,
        onSuccess: (T) -> Unit,
    ): BitbucketResult<T> {
        val result = call(block)
        if (result is BitbucketResult.Success && !disposed) {
            onSuccess(result.value)
            followUp(followUp)
            if (addsActivity) refreshActivityLater()
        }
        return result
    }

    /**
     * Re-reads [followUp] after a change on Bitbucket, bypassing the cache, which the change made stale. A read of
     * those parts already running started before the change, so it is marked stale and reads again.
     */
    private suspend fun followUp(followUp: Set<SessionPart>) {
        if (followUp.isEmpty() || disposed) return
        startedOf(followUp).mapNotNull { parts[it] }.map { part ->
            part.invalidate()
            part.request(ReadOptions.FRESH)
        }.joinAll()
    }

    /**
     * Asks for the merge checks to be read again after a task change, without waiting for it: requests made while a
     * read runs share the one read that follows it, so a run of task writes costs at most two reads.
     */
    private fun mergeChecksLater() {
        if (disposed) return
        // Counted and sent as one step, so an older number never replaces a newer one still waiting.
        synchronized(mergeChecksAgain) { mergeChecksAgain.trySend(++mergeChecksAsked) }
    }

    /**
     * Waits until the background merge-check reads asked for so far have run: until then such a read may not have
     * started, so [mergeReadiness] does not yet show that it is due.
     */
    internal suspend fun awaitMergeChecksAsked() {
        val asked = synchronized(mergeChecksAgain) { mergeChecksAsked }
        mergeChecksServed.first { it >= asked }
    }

    /** Re-reads the activity feed in the background, revalidating the cached copy (the feed answers conditionally). */
    private fun refreshActivityLater() {
        if (disposed || SessionPart.ACTIVITY !in startedOf(setOf(SessionPart.ACTIVITY))) return
        activityPart.invalidate()
        activityPart.request(ReadOptions(CachePolicy.REVALIDATE))
    }

    private suspend fun watchDrafts() {
        try {
            val store = env.draftStore()
            if (store == null) {
                draftsSettled()
                return
            }
            // Held for as long as the session lives, so the store keeps this pull request's drafts meanwhile.
            store.hold(key, scope)
            store.drafts(key).collect { current ->
                synchronized(mergeLock) {
                    drafts = current
                    draftsRead = true
                }
                publishComments()
                publishTasks()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Published items still show; drafts are left out rather than failing the session.
            DATA_LOG.warn("Drafts of $key could not be read: ${e.javaClass.simpleName}")
            draftsSettled()
        }
    }

    /** The drafts will not come (no store, or it failed): the published lists show as they are. */
    private fun draftsSettled() {
        synchronized(mergeLock) { draftsRead = true }
        publishComments()
        publishTasks()
    }

    private fun publishComments(): Unit = synchronized(mergeLock) {
        val drafted = drafts.filter { it.kind == DraftKind.COMMENT && !it.isPublished }.map { ReviewComment.Drafted(it) }
        mergedComments.value = commentsPart.state.value.withDrafts(drafted, draftsRead) { published -> published.map { ReviewComment.Published(it) } }
    }

    private fun publishTasks(): Unit = synchronized(mergeLock) {
        val drafted = drafts.filter { it.kind == DraftKind.TASK && !it.isPublished }.map { ReviewTask.Drafted(it) }
        mergedTasks.value = tasksPart.state.value.withDrafts(drafted, draftsRead) { published -> published.map { ReviewTask.Published(it) } }
    }

    private companion object {
        /** Parts a verdict, reviewer or state change also affects. */
        val MERGE_CHECKS: Set<SessionPart> = setOf(SessionPart.MERGE_READINESS)

        /** Parts read again when the pull request turned out to have moved on. */
        val MOVED_ON: Set<SessionPart> = setOf(SessionPart.DETAILS, SessionPart.MERGE_READINESS)

        val TASKS_AND_COMMENTS: Set<SessionPart> = setOf(SessionPart.COMMENTS, SessionPart.TASKS)
    }
}

/** Combines two results; the first failure wins. */
private inline fun <A, B, R> both(a: BitbucketResult<A>, b: BitbucketResult<B>, combine: (A, B) -> R): BitbucketResult<R> = when (a) {
    is BitbucketResult.Failure -> a
    is BitbucketResult.Success -> when (b) {
        is BitbucketResult.Failure -> b
        is BitbucketResult.Success -> BitbucketResult.Success(combine(a.value, b.value))
    }
}

/** Replaces the item with the same key as [item], or appends it. */
private inline fun <T, K> List<T>.upsert(item: T, key: (T) -> K): List<T> {
    val wanted = key(item)
    return if (any { key(it) == wanted }) map { if (key(it) == wanted) item else it } else this + item
}

/**
 * The published items of this state, converted by [convert], followed by [drafts]. Without published items
 * (still loading, or failed) the drafts alone are the value, so local drafts stay visible offline. Until the drafts
 * have been read ([draftsRead] false) a loaded list is still shown as loading, since drafts may be missing from it.
 */
private inline fun <T, R> LoadingState<List<T>>.withDrafts(drafts: List<R>, draftsRead: Boolean, convert: (List<T>) -> List<R>): LoadingState<List<R>> {
    val draftsOnly = drafts.takeIf { it.isNotEmpty() }
    return when (this) {
        is LoadingState.Loading -> LoadingState.Loading(lastValue?.let { convert(it) + drafts } ?: draftsOnly)
        is LoadingState.Loaded -> if (draftsRead) LoadingState.Loaded(convert(value) + drafts) else LoadingState.Loading(convert(value) + drafts)
        is LoadingState.Failed -> LoadingState.Failed(error, lastValue?.let { convert(it) + drafts } ?: draftsOnly)
    }
}
