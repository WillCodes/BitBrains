package org.willcodes.bitbrains.core.drafts.impl

import com.intellij.openapi.Disposable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.drafts.CoreDraftsBundle
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftAddResult
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.drafts.DraftEditResult
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.DraftLimit
import org.willcodes.bitbrains.core.drafts.DraftRefusal
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.drafts.NewDraft
import org.willcodes.bitbrains.core.drafts.SetAsideDraftFile
import org.willcodes.bitbrains.core.drafts.SetAsideReason
import org.willcodes.bitbrains.core.drafts.SetAsideRestoreResult
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How much the draft store keeps.
 *
 * - [maxTextLength]: characters of one draft's text.
 * - [maxDraftsPerPullRequest]: unpublished drafts of one account and pull request.
 * - [maxDrafts]: unpublished drafts of all accounts and pull requests together.
 * - [maxBytes]: size of all draft files together. Published drafts keep only their id mapping, so they take little.
 * - [maxPublishedKept] and [maxPublishedAge]: id mappings of published drafts kept per pull request, so their ids
 *   keep resolving; beyond either, the oldest are forgotten (never one an unpublished reply points at).
 */
internal data class DraftLimits(
    val maxTextLength: Int = 32_768,
    val maxDraftsPerPullRequest: Int = 500,
    val maxDrafts: Int = 5_000,
    val maxBytes: Long = 32L * 1024 * 1024,
    val maxPublishedKept: Int = 2_000,
    val maxPublishedAge: Duration = Duration.ofDays(365),
)

/** Whether a publish may go ahead. */
internal enum class PublishStart {
    /** Recorded on disk: the record's content may be sent. */
    STARTED,

    /** The draft is unknown, already published, or being posted right now. */
    UNAVAILABLE,

    /** An earlier publish of the draft has an unknown outcome; it must be settled first. */
    UNSETTLED,

    /** The draft no longer matches the record (it was changed meanwhile); nothing was recorded. */
    CHANGED,

    /** The user rejected the draft ([Draft.isWithheld]); nothing was recorded. */
    WITHHELD,

    /** An agent wrote the draft and the user has not accepted it ([Draft.needsAcceptance]); nothing was recorded. */
    NOT_ACCEPTED,

    /** The record could not be written, so sending could not be made safe to retry. */
    NOT_RECORDED,

    /** Another IDE process has the drafts of this pull request open; only it may publish them. */
    OPEN_ELSEWHERE,
}

/** The draft store as the other parts of this component use it: publishing records and conditional updates. */
internal interface DraftStoreInternal : DraftStore {
    /**
     * Records on disk that [record] (exactly what is about to be sent for draft [PublishMarker.draft]) is being
     * posted, before anything is sent. The draft cannot change until [endPublish]. With [expected], only while the draft
     * meets it.
     */
    suspend fun beginPublish(key: ReviewKey, record: PublishMarker, expected: ExpectedDraft? = null): PublishStart

    /**
     * Ends the posting of [id] in this IDE; [keepRecord] leaves the on-disk record so the draft stays frozen until
     * a later look for the created item settles it.
     */
    suspend fun endPublish(account: AccountId, id: EntityId.Draft, keepRecord: Boolean)

    /**
     * Publish records of [key] not being posted in this IDE now: interrupted, their outcome unknown. Empty when
     * this IDE does not own the drafts of [key], since only the owner settles them.
     */
    suspend fun interruptedPublishes(key: ReviewKey): List<PublishMarker>

    /** Drops exactly [record] when it is still there and its draft is not being posted; true when dropped. */
    suspend fun settleInterrupted(key: ReviewKey, record: PublishMarker): Boolean

    /** Marks the draft of [record] published as [remote] when [record] is still there and not being posted. */
    suspend fun settlePublished(key: ReviewKey, record: PublishMarker, remote: EntityId): Draft?

    /**
     * Records that the marked draft [id], being posted here, became the comment [commentId], which is still to be made a
     * task ([Draft.postedComment]), and drops its publish record; null when it could not be recorded.
     */
    suspend fun recordPosted(account: AccountId, id: EntityId.Draft, commentId: Long): Draft?

    /** Like [recordPosted] for the marked draft of [record], when [record] is still there and not being posted. */
    suspend fun settlePosted(key: ReviewKey, record: PublishMarker, commentId: Long): Draft?

    /** Drafts of [key] that cannot change because they are being published or have an unsettled publish. */
    suspend fun frozen(key: ReviewKey): Set<DraftId>

    /** Held while publishes of [key] are being settled, so two never overlap. */
    fun settling(key: ReviewKey): Mutex

    /** The comments and tasks the published drafts of [key] became, and the comments posted of drafts still to become tasks. */
    suspend fun publishedItems(key: ReviewKey): Set<EntityId>

    /** Runs [block], a publish of [key]'s drafts, never letting go of them meanwhile. */
    suspend fun <T> whilePublishing(key: ReviewKey, block: suspend () -> T): T = block()

    /**
     * Like [updateAnchor], but only while the draft still has the anchor, status and base commit of [expected], so
     * a re-mapping computed from an older state never overwrites a newer one.
     */
    suspend fun updateAnchorIfUnchanged(expected: Draft, anchor: CommentAnchor?, status: AnchorStatus, baseCommit: String?): Draft?
}

/**
 * The draft store over [files]. See [DraftStore] for the contract.
 *
 * - Each account and pull request is loaded once, on [io], the first time it is used; every call waits for that.
 *   A file that cannot be read is tried again a few times, after [readRetryDelay], before the key is given up on.
 * - Loading also tries to own the pull request's drafts (see [DraftFiles.own]). When another process owns them,
 *   they are read for display only, changes and publishing are refused, and each later change attempt tries to
 *   take over, reading the file afresh when it does. Meanwhile, every [refreshInterval] while something here wants
 *   them, the file is read again and taking over is tried, so what is shown follows the owner's changes.
 * - Letting go: once a pull request has been [hold]-ed, its drafts are let go of [releaseGrace] after the last
 *   hold ends, with pending writes written first; never while a publish of it runs here or a publish record is
 *   unsettled here (then it is tried again after another [releaseGrace]). The next use takes them again, reading
 *   the file afresh. A pull request never held is kept until [writePending], as is one whose writes keep failing.
 * - Changes are made under a per-key lock and written by one background writer per key, retried after
 *   [retryDelay] whatever goes wrong; a write never blocks the caller. After [WRITE_FAILURES_BEFORE_REFUSING]
 *   failures in a row the key is reported and refuses changes until a retry succeeds.
 * - A file that is unreadable, or written by a newer version, is moved aside untouched and listed in [setAside],
 *   and the key starts empty. When it cannot be moved, or cannot be read at all, the key refuses every change
 *   rather than accept drafts it could never save.
 * - [storageProblem] set means the drafts folder itself could not be found or made: every key refuses changes.
 * - After [writePending] (the IDE shutting down) every change is refused.
 * - Signing out or removing an account does not delete its drafts: they stay on disk under that account's id,
 *   which is never reused, so they are only ever shown to that account.
 * - Drafts in the folder earlier versions used ([earlierFolder]) are moved into [files]: a pull request's before it
 *   is first loaded, and every other one in the background after the first use (see [DraftFolderMove]). Totals
 *   wait for that background move, so they count the moved drafts.
 */
internal class DraftStoreCore(
    private val scope: CoroutineScope,
    private val files: DraftFiles,
    private val limits: DraftLimits = DraftLimits(),
    private val clock: () -> Instant = Instant::now,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val retryDelay: suspend (attempt: Int) -> Unit = { attempt -> delay(writeRetryPause(attempt)) },
    private val readRetryDelay: suspend (attempt: Int) -> Unit = { attempt -> delay((attempt * 200L).milliseconds) },
    private val storageProblem: Boolean = false,
    private val waitFor: suspend (kotlin.time.Duration) -> Unit = { delay(it) },
    private val releaseGrace: kotlin.time.Duration = 30.seconds,
    private val refreshInterval: kotlin.time.Duration = 30.seconds,
    private val earlierFolder: DraftFolderMove? = null,
) : DraftStoreInternal {
    private enum class Problem { STORAGE, ELSEWHERE }

    private inner class Entry(val key: ReviewKey) {
        val lock = Mutex()
        val ioLock = Any()

        @Volatile var drafts: List<Draft> = emptyList()

        @Volatile var published: List<PublishedDraft> = emptyList()

        @Volatile var markers: List<PublishMarker> = emptyList()
        val active = HashSet<DraftId>()
        val unpublished = MutableStateFlow<List<Draft>>(emptyList())
        val unknown = MutableStateFlow<Set<EntityId.Draft>>(emptySet())

        @Volatile var ownership: DraftOwnership.Owned? = null

        /** Let go of after its last hold ended; taken again, and read afresh, on next use. */
        @Volatile var released = false

        /** A background look at another process's drafts is scheduled. Changed under [lock]. */
        var refreshing = false

        /** Why this key takes no change, for as long as nothing else changes it; null when it does. */
        @Volatile var problem: Problem? = null

        @Volatile var problemReason: String = ""

        /** Writes have failed several times in a row; changes are refused until one succeeds. */
        @Volatile var failing = false

        @Volatile var version = 0L
        var writtenVersion = 0L
        var writer: Job? = null

        fun content() = DraftFileContent(DRAFT_FILE_FORMAT, key, drafts.map { it.copy(formatVersion = Draft.formatOf(it.asTask)) }, published, markers)

        /** Shows the given state without writing it. */
        fun show(drafts: List<Draft>, published: List<PublishedDraft>, markers: List<PublishMarker>) {
            this.drafts = drafts
            this.published = published
            this.markers = markers
            unpublished.value = drafts
            showUnknown()
        }

        fun showUnknown() {
            unknown.value = markers.filter { it.draft !in active }.mapTo(HashSet()) { EntityId.Draft(key.pr, it.draft) }
        }

        /** Makes the given state the key's state and has it written. Call under [lock], as the owner. */
        fun commit(drafts: List<Draft> = this.drafts, published: List<PublishedDraft> = this.published, publishing: List<PublishMarker> = markers) {
            show(drafts, published, publishing)
            version++
            if (writer == null) writer = scope.launch(io) { writeLoop(this@Entry) }
        }

        fun findDraft(id: DraftId): Draft? = drafts.firstOrNull { it.id == id }

        fun isFrozen(id: DraftId): Boolean = id in active || markers.any { it.draft == id }

        /** Why this key takes no change now, with the reason for display, or null when it does. */
        fun refusal(): Pair<Problem, String>? = when {
            disposed -> Problem.STORAGE to CoreDraftsBundle.message("storage.unavailable")
            problem != null -> (problem ?: Problem.STORAGE) to problemReason
            failing -> Problem.STORAGE to CoreDraftsBundle.message("storage.unavailable")
            // Not owned (let go of, and not taken back): a change here could never be written.
            ownership == null -> Problem.STORAGE to CoreDraftsBundle.message("storage.unavailable")
            else -> null
        }

        fun fail(problem: Problem, reason: String) {
            this.problem = problem
            problemReason = reason
        }
    }

    @Volatile private var disposed = false

    // Every lock this store holds, so shutting down lets go of them all, including one taken while loading.
    private val owned: MutableSet<DraftOwnership.Owned> = ConcurrentHashMap.newKeySet()
    private val entries = ConcurrentHashMap<ReviewKey, Deferred<Entry>>()
    private val settlingLocks = ConcurrentHashMap<ReviewKey, Mutex>()
    private val setAsideFiles = MutableStateFlow<List<SetAsideDraftFile>>(emptyList())

    // Who in this process holds each pull request's drafts; see [hold].
    private class Holds {
        var holders = 0
        var publishing = 0

        /** Held at some point: from then on the drafts are let go of when nothing holds them. */
        var managed = false
        var release: Job? = null
    }

    private val holdLock = Any()
    private val holds = HashMap<ReviewKey, Holds>()

    // Totals across every file, read once on first need and then kept up to date as files are written.
    private val usageLock = Mutex()
    private val usageGuard = Any()
    private var usage: MutableMap<Path, Usage>? = null

    private data class Usage(val drafts: Int, val bytes: Long)

    override val setAside: StateFlow<List<SetAsideDraftFile>> get() = setAsideFiles.asStateFlow()

    // Moving drafts from the earlier folder: one file at a time, under [moveLock]; the background move is [moveAll].
    private val moveLock = Mutex()

    /**
     * Once, in the background, from the first use: moves every pull request's drafts from the earlier folder, except
     * those already loaded here (each was moved, or left, when it was loaded), then tidies that folder. Made before
     * anything can use the store, so every caller that waits for it waits for the same move.
     */
    private val moveAll: Job? = earlierFolder?.takeIf { !storageProblem }?.let { move ->
        scope.launch(io, start = CoroutineStart.LAZY) { moveAllNow(move) }
    }

    /** The key's entry, loaded on first use, and taken again (read afresh) when it had been let go of. */
    private suspend fun entry(key: ReviewKey): Entry {
        moveAll?.start()
        val entry = entries.computeIfAbsent(key) { scope.async(io) { load(key) } }.await()
        if (entry.released && !disposed) entry.lock.withLock { if (entry.released && !disposed) takeBack(entry) }
        return entry
    }

    /** Takes back drafts let go of, or tries again to take over another process's. Call under the key's lock. */
    private suspend fun takeBack(entry: Entry) {
        entry.released = false
        acquire(entry)
    }

    /**
     * Runs [block] under the key's lock, after taking back drafts let go of (which may have happened while waiting
     * for the lock) or trying to take over drafts another process had open.
     */
    private suspend fun <T> withEntry(key: ReviewKey, block: suspend (Entry) -> T): T {
        val entry = entry(key)
        return entry.lock.withLock {
            takeBackIfReleased(entry)
            if (entry.problem == Problem.ELSEWHERE && !disposed) acquire(entry)
            block(entry)
        }
    }

    /** Takes back [entry]'s drafts when they were let go of. Call under the key's lock. */
    private suspend fun takeBackIfReleased(entry: Entry) {
        if (entry.released && !disposed) takeBack(entry)
    }

    // ---- loading and ownership ----

    private suspend fun load(key: ReviewKey): Entry {
        val entry = Entry(key)
        if (storageProblem) {
            entry.fail(Problem.STORAGE, CoreDraftsBundle.message("storage.folder.unavailable"))
            report(key, SetAsideReason.INACCESSIBLE, files.pathOf(key))
            return entry
        }
        try {
            moveFromEarlierFolder(files.pathOf(key))
            files.setAsideFiles(key).forEach { (path, reason) -> report(key, reason, path) }
            acquire(entry)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            DRAFTS_LOG.warn("Drafts of $key could not be loaded: ${e.javaClass.simpleName}")
            entry.fail(Problem.STORAGE, CoreDraftsBundle.message("storage.unavailable"))
            report(key, SetAsideReason.INACCESSIBLE, files.pathOf(key))
        }
        return entry
    }

    /** Moves the earlier folder's file for the draft file at [target], if any; before that file is first used here. */
    private suspend fun moveFromEarlierFolder(target: Path) {
        val move = earlierFolder ?: return
        // On a failure the drafts here are used as they are; the earlier ones stay where they were.
        moveLock.withLock { withContext(io) { guarded { move.move(target) } } }
    }

    /**
     * Once, in the background: moves every pull request's drafts from the earlier folder, except those already
     * loaded here (each was moved, or left, when it was loaded), then tidies that folder.
     */
    private suspend fun moveAllNow(move: DraftFolderMove) {
        for (target in moveLock.withLock { guarded { move.pending() } }.orEmpty()) {
            moveLock.withLock {
                // Checked under the lock: a pull request loaded after this waits for the lock to move its own.
                if (entries.keys.none { files.pathOf(it) == target }) guarded { move.move(target) }
            }
        }
        moveLock.withLock { guarded { move.finish() } }
    }

    /** Runs a step of moving earlier drafts to its end; a failure is logged and the step skipped. */
    private suspend fun <T> guarded(step: () -> T): T? = withContext(NonCancellable) {
        try {
            step()
        } catch (e: RuntimeException) {
            DRAFTS_LOG.warn("Earlier drafts could not all be moved: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Tries to own [entry]'s drafts and reads them, as owner or for display only. */
    private suspend fun acquire(entry: Entry) {
        val key = entry.key
        // Not cancellable, so a lock taken is always recorded and so always let go of.
        val taken = withContext(io + NonCancellable) { files.own(key).also { if (it is DraftOwnership.Owned) owned += it } }
        when (val ownership = taken) {
            is DraftOwnership.Owned -> {
                if (disposed) {
                    // Shut down while loading: never keep a pull request locked past that.
                    if (owned.remove(ownership)) ownership.release()
                    entry.fail(Problem.STORAGE, CoreDraftsBundle.message("storage.unavailable"))
                    readInto(entry, owner = false)
                    return
                }
                entry.ownership = ownership
                entry.problem = null
                unreport(key, SetAsideReason.OPEN_ELSEWHERE)
                readInto(entry, owner = true)
                // Taken by a call while nothing holds them: let go of them again after the grace period.
                synchronized(holdLock) {
                    val held = holds[key]
                    if (held != null && held.managed && held.holders == 0 && held.publishing == 0 && held.release == null) scheduleRelease(key, held)
                }
            }
            is DraftOwnership.Elsewhere -> {
                entry.fail(Problem.ELSEWHERE, CoreDraftsBundle.message("storage.open.elsewhere"))
                report(key, SetAsideReason.OPEN_ELSEWHERE, files.pathOf(key))
                readInto(entry, owner = false)
                startRefreshing(entry)
            }
            is DraftOwnership.Unsupported -> {
                DRAFTS_LOG.warn("Drafts of $key cannot be locked; changes to them are refused: ${ownership.error.javaClass.simpleName}")
                entry.fail(Problem.STORAGE, CoreDraftsBundle.message("storage.lock.unavailable"))
                report(key, SetAsideReason.INACCESSIBLE, files.pathOf(key))
                readInto(entry, owner = false)
            }
        }
    }

    private suspend fun readInto(entry: Entry, owner: Boolean) {
        val key = entry.key
        var read = withContext(io) { files.read(key, owner) }
        var attempt = 0
        while (read is DraftFileRead.Inaccessible && attempt < READ_ATTEMPTS) {
            attempt++
            readRetryDelay(attempt)
            read = withContext(io) { files.read(key, owner) }
        }
        when (read) {
            is DraftFileRead.Missing -> entry.show(emptyList(), emptyList(), emptyList())
            is DraftFileRead.Read -> {
                val drafts = read.content.drafts
                entry.show(drafts, read.content.published, read.content.publishing.filter { marker -> drafts.any { it.id == marker.draft } })
                recordUsage(key, drafts.size, read.bytes)
            }
            is DraftFileRead.Newer -> {
                entry.show(emptyList(), emptyList(), emptyList())
                if (owner) setAside(entry, SetAsideReason.NEWER_FORMAT)
            }
            is DraftFileRead.Unreadable -> {
                entry.show(emptyList(), emptyList(), emptyList())
                if (owner) setAside(entry, SetAsideReason.UNREADABLE)
            }
            is DraftFileRead.Inaccessible -> if (owner) {
                DRAFTS_LOG.warn("Drafts of $key could not be read; changes to them are refused: ${read.error.javaClass.simpleName}")
                entry.fail(Problem.STORAGE, CoreDraftsBundle.message("storage.unavailable"))
                report(key, SetAsideReason.INACCESSIBLE, files.pathOf(key))
            }
        }
    }

    private suspend fun setAside(entry: Entry, reason: SetAsideReason) {
        val key = entry.key
        val moved = withContext(io) { files.setAside(key, reason, clock()) }
        DRAFTS_LOG.warn("Drafts of $key could not be used (${reason.name}); the file was ${if (moved != null) "moved aside" else "left in place"}")
        if (moved != null) {
            report(key, reason, moved)
        } else {
            entry.fail(Problem.STORAGE, CoreDraftsBundle.message("storage.unavailable"))
            report(key, SetAsideReason.INACCESSIBLE, files.pathOf(key))
        }
    }

    private fun report(key: ReviewKey, reason: SetAsideReason, path: Path) {
        val file = SetAsideDraftFile(key, reason, path.toString())
        setAsideFiles.update { if (file in it) it else it + file }
    }

    private fun unreport(key: ReviewKey, reason: SetAsideReason) {
        setAsideFiles.update { list -> list.filterNot { it.key == key && it.reason == reason } }
    }

    /**
     * Every [refreshInterval], while another process owns [entry]'s drafts and something here wants them (it holds
     * them, or nothing ever held them), tries to take them over, reading the file afresh either way. Call under the
     * key's lock or while loading.
     */
    private fun startRefreshing(entry: Entry) {
        if (entry.refreshing || disposed) return
        entry.refreshing = true
        scope.launch(io) {
            while (true) {
                waitFor(refreshInterval)
                val done = entry.lock.withLock {
                    if (disposed || entry.problem != Problem.ELSEWHERE || !wanted(entry.key)) {
                        entry.refreshing = false
                        return@withLock true
                    }
                    acquire(entry)
                    if (entry.problem != Problem.ELSEWHERE) entry.refreshing = false
                    !entry.refreshing
                }
                if (done) return@launch
            }
        }
    }

    private fun wanted(key: ReviewKey): Boolean = synchronized(holdLock) { holds[key]?.let { !it.managed || it.holders > 0 } ?: true }

    // ---- holding and letting go ----

    override fun hold(key: ReviewKey, holder: CoroutineScope) {
        val job = requireNotNull(holder.coroutineContext[Job]) { "A holder scope must have a job" }
        synchronized(holdLock) {
            val held = holds.getOrPut(key) { Holds() }
            held.managed = true
            held.holders++
            held.release?.cancel()
            held.release = null
        }
        job.invokeOnCompletion { letGo(key) }
        // Taken again now rather than at the next call, when they had been let go of or are owned elsewhere.
        val entry = loadedEntry(key)
        if (entry != null && !disposed && (entry.released || entry.problem == Problem.ELSEWHERE)) {
            scope.launch(io) {
                entry.lock.withLock {
                    when {
                        disposed -> Unit
                        entry.released -> takeBack(entry)
                        entry.problem == Problem.ELSEWHERE -> acquire(entry)
                    }
                }
            }
        }
    }

    private fun letGo(key: ReviewKey) = synchronized(holdLock) {
        val held = holds[key] ?: return@synchronized
        held.holders--
        if (held.holders == 0 && held.publishing == 0) scheduleRelease(key, held)
    }

    override suspend fun <T> whilePublishing(key: ReviewKey, block: suspend () -> T): T {
        synchronized(holdLock) { holds.getOrPut(key) { Holds() }.publishing++ }
        try {
            return block()
        } finally {
            synchronized(holdLock) {
                val held = holds.getValue(key)
                held.publishing--
                if (held.managed && held.holders == 0 && held.publishing == 0 && held.release == null) scheduleRelease(key, held)
            }
        }
    }

    /** Lets go of [key]'s drafts after [releaseGrace], trying again as long as they cannot be let go of yet. Call under [holdLock]. */
    private fun scheduleRelease(key: ReviewKey, held: Holds) {
        held.release?.cancel()
        held.release = scope.launch(io) {
            try {
                do {
                    waitFor(releaseGrace)
                } while (!tryRelease(key))
            } finally {
                val self = coroutineContext[Job]
                synchronized(holdLock) { if (held.release === self) held.release = null }
            }
        }
    }

    /**
     * Writes what is pending and lets go of [key]'s drafts when nothing here holds them; true when that is done or
     * no longer wanted, false to try again later (a publish or an unsettled record, or a write that failed).
     */
    private suspend fun tryRelease(key: ReviewKey): Boolean {
        val entry = loadedEntry(key) ?: return entries[key] == null
        return entry.lock.withLock {
            val unheld = synchronized(holdLock) { holds[key]?.let { it.holders == 0 } ?: false }
            val publishing = synchronized(holdLock) { (holds[key]?.publishing ?: 0) > 0 }
            val ownership = entry.ownership
            when {
                disposed || !unheld || ownership == null -> true
                publishing || entry.active.isNotEmpty() || entry.markers.isNotEmpty() || settling(key).isLocked -> false
                entry.problem == null && !withContext(io) { writeFile(entry, Snapshot(entry.content(), entry.version)) } -> false
                else -> {
                    entry.ownership = null
                    entry.released = true
                    if (owned.remove(ownership)) ownership.release()
                    true
                }
            }
        }
    }

    // ---- reads ----

    override suspend fun drafts(key: ReviewKey): StateFlow<List<Draft>> = entry(key).unpublished.asStateFlow()

    override suspend fun publishOutcomeUnknown(key: ReviewKey): StateFlow<Set<EntityId.Draft>> = entry(key).unknown.asStateFlow()

    override suspend fun find(account: AccountId, id: EntityId.Draft): Draft? = entry(ReviewKey(account, id.pr)).findDraft(id.draftId)

    override suspend fun resolve(account: AccountId, id: EntityId.Draft): EntityId? {
        val entry = entry(ReviewKey(account, id.pr))
        return entry.findDraft(id.draftId)?.entityId ?: entry.published.firstOrNull { it.draft == id.draftId }?.remote
    }

    override suspend fun publishedItems(key: ReviewKey): Set<EntityId> = entry(key).let { entry ->
        val posted = entry.drafts.mapNotNull { draft -> draft.postedComment?.let { EntityId.Comment(key.pr, it) } }
        (entry.published.map { it.remote } + posted).toSet()
    }

    override suspend fun isBeingPublished(account: AccountId, id: EntityId.Draft): Boolean =
        id.draftId in frozen(ReviewKey(account, id.pr))

    override suspend fun frozen(key: ReviewKey): Set<DraftId> {
        val entry = entry(key)
        return entry.lock.withLock {
            takeBackIfReleased(entry)
            entry.active + entry.markers.map { it.draft }
        }
    }

    override fun settling(key: ReviewKey): Mutex = settlingLocks.computeIfAbsent(key) { Mutex() }

    // ---- changes ----

    override suspend fun add(draft: NewDraft): DraftAddResult {
        if (draft.text.length > limits.maxTextLength) return limitReached(DraftLimit.TEXT_LENGTH)
        return withEntry(draft.key) { entry ->
            entry.refusal()?.let { (problem, reason) ->
                return@withEntry if (problem == Problem.ELSEWHERE) DraftAddResult.OpenElsewhere(reason) else DraftAddResult.StorageUnavailable(reason)
            }
            val overall = overallUsage(draft.key)
            val parent = draft.parent
            if (parent is EntityId.Draft) {
                val unpublished = entry.findDraft(parent.draftId)
                val published = entry.published.firstOrNull { it.draft == parent.draftId }
                when {
                    unpublished == null && published == null -> return@withEntry DraftAddResult.ParentNotFound
                    unpublished != null && unpublished.kind != DraftKind.COMMENT -> return@withEntry DraftAddResult.ParentNotAComment
                    published != null && published.remote !is EntityId.Comment -> return@withEntry DraftAddResult.ParentNotAComment
                }
            }
            val count = entry.drafts.size
            when {
                count >= limits.maxDraftsPerPullRequest -> return@withEntry limitReached(DraftLimit.PULL_REQUEST_COUNT)
                overall.drafts + count >= limits.maxDrafts -> return@withEntry limitReached(DraftLimit.TOTAL_COUNT)
                overall.bytes + entrySize(entry) + draft.text.length * 2L > limits.maxBytes -> return@withEntry limitReached(DraftLimit.TOTAL_SIZE)
            }
            val now = clock()
            val created = Draft(
                id = DraftId.random(),
                account = draft.key.account,
                pullRequest = draft.key.pr,
                kind = draft.kind,
                text = draft.text,
                author = draft.author,
                createdAt = now,
                updatedAt = now,
                anchor = draft.anchor,
                parent = draft.parent,
                baseCommit = draft.baseCommit,
                asTask = draft.asTask,
                formatVersion = Draft.formatOf(draft.asTask),
            )
            entry.commit(drafts = entry.drafts + created)
            DraftAddResult.Added(created)
        }
    }

    private fun limitReached(limit: DraftLimit): DraftAddResult.LimitReached = DraftAddResult.LimitReached(
        limit,
        when (limit) {
            DraftLimit.TEXT_LENGTH -> CoreDraftsBundle.message("limit.text", limits.maxTextLength)
            DraftLimit.PULL_REQUEST_COUNT -> CoreDraftsBundle.message("limit.pull.request", limits.maxDraftsPerPullRequest)
            DraftLimit.TOTAL_COUNT -> CoreDraftsBundle.message("limit.total", limits.maxDrafts)
            DraftLimit.TOTAL_SIZE -> CoreDraftsBundle.message("limit.size")
        },
    )

    override suspend fun editDraft(account: AccountId, id: EntityId.Draft, text: String, anchor: CommentAnchor?, baseCommit: String?): DraftEditResult =
        edit(account, id, text, anchor, baseCommit, keepTriage = false)

    override suspend fun editInTriage(account: AccountId, id: EntityId.Draft, text: String): DraftEditResult =
        edit(account, id, text, null, null, keepTriage = true)

    private suspend fun edit(account: AccountId, id: EntityId.Draft, text: String, anchor: CommentAnchor?, baseCommit: String?, keepTriage: Boolean): DraftEditResult {
        when {
            text.isBlank() -> return refused(DraftRefusal.BLANK_TEXT)
            text.length > limits.maxTextLength -> return refused(DraftRefusal.TEXT_TOO_LONG)
            anchor != null && (baseCommit == null || !CommitHashes.isValid(baseCommit)) -> return refused(DraftRefusal.BASE_COMMIT_MISSING)
        }
        var refusal = DraftRefusal.NOT_FOUND
        var reason: String? = null
        val changed = change(account, id, onRefused = { kind, why -> refusal = kind; reason = why }, keepTriage = keepTriage) { draft ->
            if (draft.postedComment != null) {
                refusal = DraftRefusal.BEING_PUBLISHED
                reason = CoreDraftsBundle.message("refusal.edit.posted")
                null
            } else if (anchor == null) {
                draft.copy(text = text)
            } else if (draft.kind != DraftKind.COMMENT || draft.parent != null) {
                refusal = DraftRefusal.POSITION_NOT_ALLOWED
                null
            } else {
                draft.copy(text = text, anchor = anchor, anchorStatus = AnchorStatus.PLACED, baseCommit = baseCommit)
            }
        }
        return changed?.let { DraftEditResult.Edited(it) } ?: refused(refusal, reason)
    }

    private fun refused(refusal: DraftRefusal, reason: String? = null): DraftEditResult.Refused = DraftEditResult.Refused(
        refusal,
        reason ?: when (refusal) {
            DraftRefusal.NOT_FOUND -> CoreDraftsBundle.message("refusal.edit.not.found")
            DraftRefusal.BEING_PUBLISHED -> CoreDraftsBundle.message("refusal.edit.being.published")
            DraftRefusal.BLANK_TEXT -> CoreDraftsBundle.message("refusal.edit.blank")
            DraftRefusal.TEXT_TOO_LONG -> CoreDraftsBundle.message("limit.text", limits.maxTextLength)
            DraftRefusal.BASE_COMMIT_MISSING -> CoreDraftsBundle.message("refusal.edit.base.commit")
            DraftRefusal.POSITION_NOT_ALLOWED -> CoreDraftsBundle.message("refusal.edit.position")
            DraftRefusal.STORAGE_UNAVAILABLE -> CoreDraftsBundle.message("storage.unavailable")
            DraftRefusal.OPEN_ELSEWHERE -> CoreDraftsBundle.message("storage.open.elsewhere")
        },
    )

    override suspend fun updateAnchor(account: AccountId, id: EntityId.Draft, anchor: CommentAnchor?, status: AnchorStatus, baseCommit: String?): Draft? {
        if (!hasCommitFor(status, baseCommit)) return null
        return change(account, id) { if (it.postedComment != null) null else it.copy(anchor = anchor ?: it.anchor, anchorStatus = status, baseCommit = baseCommit) }
    }

    override suspend fun updateAnchorIfUnchanged(expected: Draft, anchor: CommentAnchor?, status: AnchorStatus, baseCommit: String?): Draft? {
        if (!hasCommitFor(status, baseCommit)) return null
        return change(expected.account, expected.entityId) { current ->
            if (current.postedComment != null || current.anchor != expected.anchor || current.anchorStatus != expected.anchorStatus || current.baseCommit != expected.baseCommit) {
                null
            } else {
                current.copy(anchor = anchor ?: current.anchor, anchorStatus = status, baseCommit = baseCommit)
            }
        }
    }

    /** A position is only placed or moved on a known commit, never guessed. */
    private fun hasCommitFor(status: AnchorStatus, baseCommit: String?): Boolean =
        status == AnchorStatus.NEEDS_ATTENTION || baseCommit != null

    override suspend fun setTriage(shown: Draft, state: TriageState): Draft? =
        change(shown.account, shown.entityId) { current -> if (current.saysSameAs(shown)) current.copy(triage = state) else null }

    override suspend fun setAsTask(account: AccountId, id: EntityId.Draft, asTask: Boolean): DraftEditResult {
        if (!asTask) {
            val done = withEntry(ReviewKey(account, id.pr)) { entry ->
                val posted = entry.findDraft(id.draftId)?.takeUnless { entry.isFrozen(it.id) }?.postedComment ?: return@withEntry null
                publishLocked(entry, id.draftId, EntityId.Comment(id.pr, posted))
            }
            if (done != null) return DraftEditResult.Edited(done)
        }
        var refusal = DraftRefusal.NOT_FOUND
        var reason: String? = null
        val changed = change(account, id, onRefused = { kind, why -> refusal = kind; reason = why }, keepTriage = true) { draft ->
            draft.copy(asTask = asTask, formatVersion = Draft.formatOf(asTask))
        }
        return changed?.let { DraftEditResult.Edited(it) } ?: refused(refusal, reason)
    }

    override suspend fun moveToPullRequest(account: AccountId, id: EntityId.Draft, shown: Draft?): Draft? =
        change(account, id, keepTriage = true) { draft ->
            val inline = draft.kind == DraftKind.COMMENT && draft.anchor != null
            // It goes there to be posted, which an agent's draft is not before the user accepts it: it keeps its place until then.
            if (draft.needsAcceptance) null
            else if (shown != null && !ExpectedDraft.AsShown(shown).isMetBy(draft)) null
            else if (draft.postedComment != null || (!inline && draft.parent !is EntityId.Comment)) null
            else draft.copy(anchor = null, parent = null, baseCommit = null, anchorStatus = AnchorStatus.PLACED)
        }

    override suspend fun discard(account: AccountId, id: EntityId.Draft): Boolean = withEntry(ReviewKey(account, id.pr)) { entry ->
        val draft = entry.findDraft(id.draftId)
        val posted = draft?.postedComment
        if (posted != null && id.draftId !in entry.active) return@withEntry publishLocked(entry, id.draftId, EntityId.Comment(id.pr, posted)) != null
        val hasChildren = entry.drafts.any { it.parent == id }
        // A draft whose publish outcome is unknown may go (and its record with it); one being posted may not.
        if (entry.refusal() != null || draft == null || hasChildren || id.draftId in entry.active) return@withEntry false
        entry.commit(drafts = entry.drafts - draft, publishing = entry.markers.filterNot { it.draft == draft.id })
        true
    }

    // ---- set-aside files ----

    override suspend fun restoreSetAside(file: SetAsideDraftFile): SetAsideRestoreResult {
        if (!file.canRestore) return SetAsideRestoreResult.Refused(CoreDraftsBundle.message("set.aside.restore.unsupported"))
        val path = Path.of(file.keptAt)
        return withEntry(file.key) { entry ->
            entry.refusal()?.let { (_, reason) -> return@withEntry SetAsideRestoreResult.Refused(reason) }
            val content = when (val read = withContext(io) { files.readSetAside(file.key, path) }) {
                is DraftFileRead.Read -> read.content
                DraftFileRead.Missing -> {
                    forget(file)
                    return@withEntry SetAsideRestoreResult.Refused(CoreDraftsBundle.message("set.aside.gone"))
                }
                else -> return@withEntry SetAsideRestoreResult.Refused(CoreDraftsBundle.message("set.aside.unreadable"))
            }
            val plan = restorePlan(entry, content)
            val overall = overallUsage(file.key)
            val count = entry.drafts.size + plan.drafts.size
            val bytes = plan.drafts.sumOf { it.text.length * 2L }
            when {
                plan.drafts.any { it.text.length > limits.maxTextLength } ->
                    return@withEntry SetAsideRestoreResult.Refused(limitReached(DraftLimit.TEXT_LENGTH).reason)
                count > limits.maxDraftsPerPullRequest -> return@withEntry SetAsideRestoreResult.Refused(limitReached(DraftLimit.PULL_REQUEST_COUNT).reason)
                overall.drafts + count > limits.maxDrafts -> return@withEntry SetAsideRestoreResult.Refused(limitReached(DraftLimit.TOTAL_COUNT).reason)
                overall.bytes + entrySize(entry) + bytes > limits.maxBytes -> return@withEntry SetAsideRestoreResult.Refused(limitReached(DraftLimit.TOTAL_SIZE).reason)
            }
            if (plan.drafts.isNotEmpty() || plan.published.isNotEmpty() || plan.markers.isNotEmpty()) {
                entry.commit(
                    drafts = entry.drafts + plan.drafts,
                    published = entry.published + plan.published,
                    publishing = entry.markers + plan.markers,
                )
            }
            // A draft the file knows was published is published here too, so it is never posted a second time.
            plan.publishedHere.forEach { publishLocked(entry, it.draft, it.remote) }
            // The same for one the file knows was posted and only had to become a task yet.
            for (known in content.drafts) {
                val comment = known.postedComment ?: continue
                val here = entry.findDraft(known.id)?.takeIf { it.postedComment == null && !entry.isFrozen(it.id) } ?: continue
                if (here.asTask) postLocked(entry, here.id, comment) else publishLocked(entry, here.id, EntityId.Comment(entry.key.pr, comment))
            }
            // The file goes only once the key's latest version is on disk (an earlier restore may not have been saved),
            // so the drafts are always on disk in one place or the other.
            val saved = entry.writtenVersionSafe() >= entry.version || writeSnapshot(entry, Snapshot(entry.content(), entry.version))
            val deleted = saved && plan.left == 0 && withContext(io) { files.deleteSetAside(file.key, path) }
            if (deleted) forget(file)
            SetAsideRestoreResult.Restored(plan.drafts.size, plan.left, fileKept = !deleted)
        }
    }

    /**
     * What restoring [content] into [entry] adds, the drafts here the file records as published ([publishedHere]), and
     * how many of its drafts stay in the file.
     */
    private class RestorePlan(
        val drafts: List<Draft>,
        val published: List<PublishedDraft>,
        val markers: List<PublishMarker>,
        val publishedHere: List<PublishedDraft>,
        val left: Int,
    )

    /**
     * What restoring [content] into [entry] adds:
     * - the file's mappings of drafts published from it that are not known here, so replies to them find their parent;
     *   a draft still unpublished here that the file records as published is to be published here too (unless a publish
     *   of it runs or is unsettled here);
     * - each draft not here and not published, with its publish record when its publish was not settled (so it is checked
     *   before it can be posted again);
     * - a draft whose id is here with other content, under a new id (both versions are kept), its replies in the file
     *   following it to the new id; unless its publish was not settled: that one stays in the file with its replies;
     * - a reply whose parent draft is neither here nor restored stays in the file;
     * - an agent's draft never comes back accepted: the user decides on it again.
     */
    private fun restorePlan(entry: Entry, content: DraftFileContent): RestorePlan {
        val publishedHere = entry.published.map { it.draft }.toSet()
        val newMappings = content.published.filter { it.draft !in publishedHere && entry.findDraft(it.draft) == null }
        val toPublishHere = content.published.filter { mapping ->
            entry.findDraft(mapping.draft) != null && !entry.isFrozen(mapping.draft)
        }
        val known = entry.drafts.map { it.id }.toSet() + publishedHere + newMappings.map { it.draft }
        val markers = content.publishing.associateBy { it.draft }
        val renamed = HashMap<DraftId, DraftId>()
        val stays = HashSet<DraftId>()
        val candidates = ArrayList<Draft>()
        for (draft in content.drafts) {
            if (draft.id in publishedHere || newMappings.any { it.draft == draft.id }) continue
            val here = entry.findDraft(draft.id)
            when {
                here == null -> candidates += draft
                here.kind == draft.kind && here.text == draft.text && here.anchor == draft.anchor && here.parent == draft.parent -> Unit
                draft.id in markers -> stays += draft.id
                else -> DraftId.random().also { renamed[draft.id] = it }.let { candidates += draft.copy(id = it) }
            }
        }
        // Replies in the file follow their parent: to its new id, or into staying in the file.
        val followed = candidates.mapNotNull { draft ->
            val parent = (draft.parent as? EntityId.Draft) ?: return@mapNotNull draft
            when (parent.draftId) {
                in stays -> null
                in renamed -> draft.copy(parent = EntityId.Draft(parent.pr, renamed.getValue(parent.draftId)))
                else -> draft
            }
        }
        // A reply to a draft comes back only with what it replies to (here already, or restored with it).
        val restorable = ArrayList<Draft>()
        var grew = true
        while (grew) {
            grew = false
            for (draft in followed) {
                if (draft in restorable) continue
                val parent = draft.parent as? EntityId.Draft
                if (parent == null || parent.draftId in known || restorable.any { it.id == parent.draftId }) {
                    restorable += draft
                    grew = true
                }
            }
        }
        val left = stays.size + candidates.size - restorable.size
        val restoredMarkers = restorable.mapNotNull { markers[it.id] }.filter { marker -> entry.markers.none { it.draft == marker.draft } }
        return RestorePlan(restorable.map(::asRestored), newMappings, restoredMarkers, toPublishHere, left)
    }

    /** [draft] as it comes back from a file: an agent's that was accepted is to be looked at again, however long ago that was. */
    private fun asRestored(draft: Draft): Draft = draft.copy(
        formatVersion = Draft.formatOf(draft.asTask),
        triage = if (draft.isByAgent && draft.triage == TriageState.ACCEPTED) TriageState.UNREVIEWED else draft.triage,
    )

    override suspend fun discardSetAside(file: SetAsideDraftFile): Boolean {
        if (!file.canDiscard) return false
        val deleted = withContext(io) { files.deleteSetAside(file.key, Path.of(file.keptAt)) }
        if (deleted) forget(file)
        return deleted
    }

    private fun forget(file: SetAsideDraftFile) {
        setAsideFiles.update { list -> list - file }
    }

    override suspend fun markPublished(account: AccountId, id: EntityId.Draft, remote: EntityId): Draft? =
        withEntry(ReviewKey(account, id.pr)) { entry -> publishLocked(entry, id.draftId, remote) }

    /** Replaces the draft by its id mapping to [remote] and drops its publish record. Call under the key's lock. */
    private fun publishLocked(entry: Entry, id: DraftId, remote: EntityId): Draft? {
        if (entry.refusal() != null) return null
        val draft = entry.findDraft(id) ?: return null
        val now = clock()
        val published = try {
            draft.copy(publishedAs = remote, updatedAt = later(draft, now))
        } catch (e: IllegalArgumentException) {
            return null
        }
        val drafts = entry.drafts - draft
        entry.commit(
            drafts = drafts,
            published = pruned(entry.published + PublishedDraft(id, remote, now), drafts, now),
            publishing = entry.markers.filterNot { it.draft == id },
        )
        return published
    }

    /** Keeps the comment [commentId] the marked draft became with it, and drops its publish record. Call under the key's lock. */
    private fun postLocked(entry: Entry, id: DraftId, commentId: Long): Draft? {
        if (entry.refusal() != null) return null
        val draft = entry.findDraft(id)?.takeIf { it.asTask } ?: return null
        val posted = draft.copy(postedComment = commentId, updatedAt = later(draft, clock()))
        entry.commit(drafts = entry.drafts.map { if (it.id == id) posted else it }, publishing = entry.markers.filterNot { it.draft == id })
        return posted
    }

    override suspend fun recordPosted(account: AccountId, id: EntityId.Draft, commentId: Long): Draft? =
        withEntry(ReviewKey(account, id.pr)) { entry -> postLocked(entry, id.draftId, commentId) }

    /** Forgets the oldest mappings beyond the count or age limit, keeping any that an unpublished draft replies to. */
    private fun pruned(published: List<PublishedDraft>, drafts: List<Draft>, now: Instant): List<PublishedDraft> {
        val parents = drafts.mapNotNull { (it.parent as? EntityId.Draft)?.draftId }.toSet()
        val cutoff = now.minus(limits.maxPublishedAge)
        val kept = published.filter { it.draft in parents || !it.publishedAt.isBefore(cutoff) }
        val excess = kept.size - limits.maxPublishedKept
        if (excess <= 0) return kept
        val forget = kept.filter { it.draft !in parents }.sortedBy { it.publishedAt }.take(excess).map { it.draft }.toSet()
        return kept.filter { it.draft !in forget }
    }

    /** Applies [transform] to an unpublished draft that may change, under the key's lock; null when it cannot. */
    private suspend fun change(
        account: AccountId,
        id: EntityId.Draft,
        onRefused: (DraftRefusal, String?) -> Unit = { _, _ -> },
        keepTriage: Boolean = false,
        transform: (Draft) -> Draft?,
    ): Draft? = withEntry(ReviewKey(account, id.pr)) { entry ->
        entry.refusal()?.let { (problem, reason) ->
            onRefused(if (problem == Problem.ELSEWHERE) DraftRefusal.OPEN_ELSEWHERE else DraftRefusal.STORAGE_UNAVAILABLE, reason)
            return@withEntry null
        }
        val draft = entry.findDraft(id.draftId) ?: return@withEntry null
        if (entry.isFrozen(draft.id)) {
            onRefused(DraftRefusal.BEING_PUBLISHED, null)
            return@withEntry null
        }
        val changed = try {
            transform(draft)?.copy(updatedAt = later(draft, clock()))?.let { if (keepTriage) it else withAcceptanceChecked(draft, it) }
        } catch (e: IllegalArgumentException) {
            onRefused(DraftRefusal.POSITION_NOT_ALLOWED, null)
            null
        } ?: return@withEntry null
        entry.commit(drafts = entry.drafts.map { if (it.id == draft.id) changed else it })
        changed
    }

    /**
     * An accepted draft whose content changes is no longer accepted: the user accepted what it said before. The user's
     * own draft that only moved (its lines remapped to a new commit) keeps its acceptance; an agent's does not.
     */
    private fun withAcceptanceChecked(before: Draft, after: Draft): Draft {
        if (before.triage != TriageState.ACCEPTED || after.triage != TriageState.ACCEPTED || samePlaceAndText(before, after)) return after
        val onlyMoved = before.text == after.text && before.parent == after.parent && before.kind == after.kind
        if (onlyMoved && after.author !is DraftAuthor.Agent) return after
        return after.copy(triage = TriageState.UNREVIEWED)
    }

    private fun later(draft: Draft, now: Instant): Instant = if (now.isBefore(draft.createdAt)) draft.createdAt else now

    // ---- publishing records ----

    override suspend fun beginPublish(key: ReviewKey, record: PublishMarker, expected: ExpectedDraft?): PublishStart {
        val entry = entry(key)
        val began = withEntry(key) {
            val draft = entry.findDraft(record.draft)
            val refusal = entry.refusal()
            when {
                refusal != null -> return@withEntry if (refusal.first == Problem.ELSEWHERE) PublishStart.OPEN_ELSEWHERE else PublishStart.NOT_RECORDED
                draft == null || record.draft in entry.active -> return@withEntry PublishStart.UNAVAILABLE
                entry.markers.any { it.draft == record.draft } -> return@withEntry PublishStart.UNSETTLED
                draft.isWithheld -> return@withEntry PublishStart.WITHHELD
                draft.kind != record.kind || draft.text != record.text || draft.anchor != record.anchor ||
                    draft.asTask != record.asTask || draft.postedComment != record.postedComment -> return@withEntry PublishStart.CHANGED
                expected != null && !expected.isMetBy(draft) -> return@withEntry PublishStart.CHANGED
                // Last, so one that is no longer what was shown is said to have changed.
                draft.needsAcceptance -> return@withEntry PublishStart.NOT_ACCEPTED
            }
            entry.active.add(record.draft)
            entry.commit(publishing = entry.markers + record)
            PublishStart.STARTED
        }
        if (began != PublishStart.STARTED) return began
        if (flush(entry)) return PublishStart.STARTED
        entry.lock.withLock {
            entry.active.remove(record.draft)
            entry.commit(publishing = entry.markers - record)
        }
        return PublishStart.NOT_RECORDED
    }

    override suspend fun endPublish(account: AccountId, id: EntityId.Draft, keepRecord: Boolean) {
        val entry = entry(ReviewKey(account, id.pr))
        entry.lock.withLock {
            takeBackIfReleased(entry)
            entry.active.remove(id.draftId)
            val records = entry.markers.filter { it.draft == id.draftId }
            if (!keepRecord && records.isNotEmpty() && entry.refusal() == null) {
                entry.commit(publishing = entry.markers - records.toSet())
            } else {
                entry.showUnknown()
            }
        }
    }

    override suspend fun interruptedPublishes(key: ReviewKey): List<PublishMarker> = withEntry(key) { entry ->
        // Only the owner settles; another process's records may belong to a publish still running there.
        if (entry.refusal() != null) emptyList() else entry.markers.filter { it.draft !in entry.active }
    }

    override suspend fun settleInterrupted(key: ReviewKey, record: PublishMarker): Boolean = withEntry(key) { entry ->
        if (entry.refusal() != null || record.draft in entry.active || record !in entry.markers) return@withEntry false
        entry.commit(publishing = entry.markers - record)
        true
    }

    override suspend fun settlePublished(key: ReviewKey, record: PublishMarker, remote: EntityId): Draft? = withEntry(key) { entry ->
        if (record.draft in entry.active || record !in entry.markers) return@withEntry null
        publishLocked(entry, record.draft, remote)
    }

    override suspend fun settlePosted(key: ReviewKey, record: PublishMarker, commentId: Long): Draft? = withEntry(key) { entry ->
        if (record.draft in entry.active || record !in entry.markers) return@withEntry null
        postLocked(entry, record.draft, commentId)
    }

    // ---- writing ----

    private suspend fun writeLoop(entry: Entry) {
        var failures = 0
        while (true) {
            val snapshot = entry.lock.withLock {
                if (entry.ownership == null || entry.problem != null || entry.writtenVersionSafe() >= entry.version) {
                    entry.writer = null
                    return
                }
                Snapshot(entry.content(), entry.version)
            }
            if (writeSnapshot(entry, snapshot)) {
                failures = 0
                if (entry.failing) {
                    entry.failing = false
                    unreport(entry.key, SetAsideReason.INACCESSIBLE)
                }
            } else {
                failures++
                if (failures >= WRITE_FAILURES_BEFORE_REFUSING && !entry.failing) {
                    entry.failing = true
                    report(entry.key, SetAsideReason.INACCESSIBLE, files.pathOf(entry.key))
                }
                retryDelay(failures)
            }
        }
    }

    private class Snapshot(val content: DraftFileContent, val version: Long)

    private fun Entry.writtenVersionSafe(): Long = synchronized(ioLock) { writtenVersion }

    /** Writes [snapshot] on [io]; false when the write failed and must be retried. */
    private suspend fun writeSnapshot(entry: Entry, snapshot: Snapshot): Boolean = withContext(io) { writeFile(entry, snapshot) }

    /** Writes [snapshot] unless a newer version was written already; false when it failed. Never throws. */
    private fun writeFile(entry: Entry, snapshot: Snapshot): Boolean {
        val failure = attemptWrite(entry, snapshot) ?: return true
        DRAFTS_LOG.warn("Drafts of ${entry.key} could not be written; retrying: ${failure.javaClass.simpleName}")
        return false
    }

    /** Writes [snapshot] unless a newer version was written already; what went wrong, or null. Never throws. */
    private fun attemptWrite(entry: Entry, snapshot: Snapshot): Exception? = synchronized(entry.ioLock) {
        if (snapshot.version <= entry.writtenVersion) return null
        try {
            val bytes = files.write(entry.key, snapshot.content)
            entry.writtenVersion = snapshot.version
            recordUsage(entry.key, snapshot.content.drafts.size, bytes)
            null
        } catch (e: IOException) {
            e
        } catch (e: RuntimeException) {
            e
        }
    }

    /** Writes the key's current state now; false when it could not be written. */
    private suspend fun flush(entry: Entry): Boolean {
        val snapshot = entry.lock.withLock {
            if (entry.refusal() != null) return false
            Snapshot(entry.content(), entry.version)
        }
        return writeSnapshot(entry, snapshot)
    }

    /**
     * Writes every loaded key whose latest change is not on disk yet, refuses every change from then on, and lets
     * go of the drafts this process owns; for when the IDE shuts down.
     */
    fun writePending() {
        disposed = true
        writeAll()
        releaseOwnership()
    }

    /** Lets go of every pull request this store owns, writing nothing more (as when the process ends). */
    fun releaseOwnership() {
        disposed = true
        for (entry in loadedEntries()) entry.ownership = null
        // The set's own iterator, which never fails while another thread adds or removes; each one is released once,
        // by whoever removes it.
        for (ownership in owned) {
            if (owned.remove(ownership)) ownership.release()
        }
    }

    /**
     * Writes every owned key whose latest change is not on disk yet, now, on the calling thread. A write that fails
     * is tried again up to [FINAL_WRITE_ATTEMPTS] times, [FINAL_WRITE_PAUSE] apart, while [FINAL_WRITE_BUDGET] lasts
     * for all keys together; then it is given up on, so shutting down is never held up for long.
     */
    fun writeAll() {
        val deadline = System.nanoTime() + FINAL_WRITE_BUDGET.inWholeNanoseconds
        for (entry in loadedEntries()) {
            if (entry.ownership != null && entry.problem == null) writeNow(entry, deadline)
        }
    }

    private fun writeNow(entry: Entry, deadline: Long) {
        var attempt = 1
        while (true) {
            val failure = attemptWrite(entry, Snapshot(entry.content(), entry.version)) ?: return
            if (attempt >= FINAL_WRITE_ATTEMPTS || System.nanoTime() + FINAL_WRITE_PAUSE.inWholeNanoseconds > deadline) {
                DRAFTS_LOG.warn("Drafts of ${entry.key} could not be written after $attempt attempts; giving up: ${failure.javaClass.simpleName}")
                return
            }
            try {
                Thread.sleep(FINAL_WRITE_PAUSE.inWholeMilliseconds)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                DRAFTS_LOG.warn("Drafts of ${entry.key} could not be written; interrupted: ${failure.javaClass.simpleName}")
                return
            }
            attempt++
        }
    }

    private fun loadedEntries(): List<Entry> = entries.values.mapNotNull { completed(it) }

    private fun loadedEntry(key: ReviewKey): Entry? = entries[key]?.let { completed(it) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun completed(deferred: Deferred<Entry>): Entry? = if (deferred.isCompleted && !deferred.isCancelled) {
        try {
            deferred.getCompleted()
        } catch (e: CancellationException) {
            null
        }
    } else {
        null
    }

    // ---- totals ----

    private fun recordUsage(key: ReviewKey, drafts: Int, bytes: Long) {
        synchronized(usageGuard) { usage?.put(files.pathOf(key), Usage(drafts, bytes)) }
    }

    /** Unpublished drafts and bytes of every file except [key]'s, read from disk the first time. */
    private suspend fun overallUsage(key: ReviewKey): Usage {
        moveAll?.join()
        usageLock.withLock {
            if (synchronized(usageGuard) { usage } == null) {
                val scanned = withContext(io) { files.listAll().associateWith { path -> Usage(files.unpublishedCount(path), sizeOf(path)) } }
                synchronized(usageGuard) { if (usage == null) usage = HashMap(scanned) }
            }
        }
        val own = files.pathOf(key)
        // Loaded keys count what they hold now, which their files may not show yet.
        val loaded = loadedEntries().filter { it.key != key }.associate { files.pathOf(it.key) to it.drafts.size }
        return synchronized(usageGuard) {
            val known = usage.orEmpty().filterKeys { it != own }
            Usage((known.mapValues { it.value.drafts } + loaded).values.sum(), known.values.sumOf { it.bytes })
        }
    }

    private fun sizeOf(path: Path): Long = try {
        Files.size(path)
    } catch (e: IOException) {
        0L
    }

    private fun entrySize(entry: Entry): Long = synchronized(usageGuard) { usage?.get(files.pathOf(entry.key))?.bytes ?: 0L }

    private companion object {
        /** Further reads of a file that could not be read, before its key is given up on. */
        const val READ_ATTEMPTS = 3

        /** Failed writes in a row after which the key is reported and refuses changes (while still retrying). */
        const val WRITE_FAILURES_BEFORE_REFUSING = 3
    }
}

/** Attempts at a write made on the calling thread, as when the IDE shuts down, before it is given up on. */
internal const val FINAL_WRITE_ATTEMPTS: Int = 5

/** The pause between attempts at a write made on the calling thread. */
internal val FINAL_WRITE_PAUSE: kotlin.time.Duration = 50.milliseconds

/** How long writes made on the calling thread may take in all, retries included, before failing ones are given up on. */
internal val FINAL_WRITE_BUDGET: kotlin.time.Duration = 1.seconds

/** The first wait after a failed background write: short, since most failures pass within a moment. */
internal val FIRST_WRITE_RETRY: kotlin.time.Duration = 250.milliseconds

/**
 * How long the background writer waits after its [attempt]-th failure in a row: [FIRST_WRITE_RETRY] after the first,
 * then five seconds more for each, up to five minutes.
 */
internal fun writeRetryPause(attempt: Int): kotlin.time.Duration = if (attempt <= 1) FIRST_WRITE_RETRY else min(attempt * 5L, 300L).seconds
