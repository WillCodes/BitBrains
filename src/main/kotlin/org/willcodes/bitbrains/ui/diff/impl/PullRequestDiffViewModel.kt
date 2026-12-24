package org.willcodes.bitbrains.ui.diff.impl

import org.willcodes.bitbrains.core.localstate.LocalStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.CommentsConfirmation
import org.willcodes.bitbrains.core.data.CommentsConfirmations
import org.willcodes.bitbrains.core.data.ConfirmedComments
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.SessionHolder
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.ThreadRecord
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.actions.UnsentDrafts
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import com.intellij.ide.ActivityTracker
import org.willcodes.bitbrains.ui.comment.CommentThreads
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.commentsProblem
import org.willcodes.bitbrains.ui.details.DiffLine
import org.willcodes.bitbrains.ui.diff.ThreadVisibility

/** The files a diff tab moves between, in order, and what they compare. */
internal data class DiffChain(val files: List<ChangedFile>, val basis: DiffBasis) {
    companion object {
        val EMPTY: DiffChain = DiffChain(emptyList(), DiffBasis.WholePullRequest(null))
    }
}

/**
 * The file shown: its [index] in the chain, and the line to scroll to once it is shown ([reveal]). [serial] grows with
 * every request, so asking for the same place again is a new request.
 */
internal data class DiffSelection(val index: Int, val reveal: DiffLine?, val serial: Long)

/** A chain and the file selected in it. */
internal data class DiffView(val chain: DiffChain, val selection: DiffSelection)

/** A line of [file], shown already, to scroll to. */
internal data class DiffReveal(val file: ChangedFile, val line: DiffLine)

/**
 * The state of one pull request's diff tab, without Swing: the chain of files, the file shown, each file's content
 * (read once when first shown and kept for the chain), the threads of every file placed for the chain's basis, the
 * thread visibility (remembered for the project), and thread navigation. Everything runs in the view model's scope.
 *
 * Threads are placed at lines only while the comments are confirmed to belong to the source head the text was read
 * at. The pull request's details and comments are read separately, so the head the comments belong to is never taken
 * from what the details show: the view model confirms it itself (see [commentsHead]). When the source head changes,
 * the files of the pull request's own diff are read again.
 */
internal interface PullRequestDiffViewModel {
    val key: ReviewKey

    /** The session the view model holds now; a new one after the previous one was closed under it. */
    val session: PullRequestSession
    val chain: StateFlow<DiffChain>
    val selection: StateFlow<DiffSelection>

    /** The chain and the selection in it, changing together. */
    val view: StateFlow<DiffView>

    /** Lines to scroll to in the file already shown. */
    val reveals: SharedFlow<DiffReveal>
    val visibility: StateFlow<ThreadVisibility>

    /**
     * Whether showing only the unresolved threads is a choice here: not where threads cannot be resolved, as it would
     * show all of them. The choice remembered from another pull request then counts as showing all.
     */
    val offersUnresolved: Boolean get() = true

    /** The pull request's current source head, null while unknown. */
    val currentHead: StateFlow<String?>

    /**
     * The source head the comments are confirmed for, null before a confirmation succeeded. A confirmation notes the
     * head the details show, reads the comments and then the details again with reads sent after it started, and when
     * the comments loaded and the details still show that head, records the head and, for each published thread, its
     * anchor, outdated flag and commits. A thread is placed while the text shown is at that head and its values are the
     * recorded ones. A confirmation runs when the view model starts, for each new session, when the head changes, and
     * when a published thread is new or its recorded values change; drafts, edits of a body, replies and resolving
     * start none. A failed one is tried again after a pause that grows up to a minute.
     */
    val commentsHead: StateFlow<String?>

    /**
     * True after a confirmation failed, until one succeeds: threads waiting for it ([FileThreads.pending]) are not at
     * their lines yet. Failed confirmations are tried again on their own; [retryConfirmation] tries at once.
     */
    val confirmationFailed: StateFlow<Boolean>

    /** Tries a confirmation that failed again now instead of after its pause. */
    fun retryConfirmation()

    /** Why no comments are shown, worded for display; null once they were read. */
    val commentsProblem: StateFlow<String?>

    /** Reads the comments again after [commentsProblem]. */
    fun retryComments()

    /** Every thread of every file of the chain, placed but not filtered, in chain order. */
    val threads: StateFlow<List<FileThreads>>

    fun setVisibility(visibility: ThreadVisibility)

    /** Whether outdated threads are listed above a file's diff; remembered for the project. */
    val showOutdated: StateFlow<Boolean>

    fun setShowOutdated(show: Boolean)

    /** How the panel of threads above a file's diff is laid out; remembered for the project. */
    val topPanel: StateFlow<TopPanelLayout>

    fun setTopPanel(layout: TopPanelLayout)

    /**
     * The threads of [file] that the visibility shows, without the outdated ones listed above the diff while
     * [showOutdated] is off; empty for a file not in the chain. Where threads are placed does not depend on either.
     */
    fun visibleThreads(file: ChangedFile): Flow<FileThreads>

    /** The content of [file] in the chain's basis, read on first request; null while it is read. */
    fun content(file: ChangedFile): StateFlow<FileDiffContent?>

    /** Reads [file]'s content again. */
    fun reload(file: ChangedFile)

    /** Shows [files] compared as [basis] and selects [file] (the first file when it is not among them), scrolling to [reveal]. */
    fun show(files: List<ChangedFile>, basis: DiffBasis, file: ChangedFile, reveal: DiffLine? = null)

    /** Selects the file at [index] of the chain, scrolling to [reveal]. */
    fun select(index: Int, reveal: DiffLine? = null)

    /**
     * The next thread after [caret] (a line of the file shown) or, without one, after the last place moved to (by a
     * move to a thread or the user's caret, in either side), across the chain, among the visible ones, both sides in
     * the order the diff shows them; null at the end.
     */
    fun nextThread(caret: DiffLine? = null): ThreadTarget?

    /** The previous thread before [caret] or the last place moved to, among the visible ones; null at the start. */
    fun previousThread(caret: DiffLine? = null): ThreadTarget?

    /** Moves to [target]: selects its file and scrolls to its line. */
    fun goTo(target: ThreadTarget)

    /** Tells that the user moved in the file shown themselves, so nothing moves the view for them any more. */
    fun userMoved()

    /**
     * Tells that the user put the caret at [place] in the file shown (a click or a key in either side), so the next and
     * previous threads are found from there, whichever side has the focus later.
     */
    fun movedTo(place: DiffLine)

    /**
     * Whether [previousThread] and [nextThread] find a thread from the last place moved to in the file shown; follows
     * the file shown, its threads as they are placed, the visibility and moves. The thread navigation buttons are
     * updated whenever it changes.
     */
    val navigation: StateFlow<ThreadNavigationState>

    /** The code [thread] was written on, or null when Bitbucket did not say which commits that was. */
    fun writtenOn(thread: CommentThreadViewModel): DiffBasis.AsOf?

    /** Asks for [thread] to be shown on the code it was written on, in a diff of its own. */
    fun showWrittenOn(thread: CommentThreadViewModel, file: ChangedFile)

    /** A new scope for the work of one viewer of this diff: it ends when cancelled, or with this view model at the latest. */
    fun viewerScope(): CoroutineScope

    /** Stops all work. */
    fun close()
}

/**
 * The view model of a diff tab of [key]'s pull request. The session is held by a [SessionHolder] over [acquire],
 * [openKeys] and [accountUsable]: when it is replaced (closed under the tab, as on signing out, and signed in again)
 * every file is read again, and when the account is usable again with the same session, the files that failed are.
 *
 * The comments' confirmation comes from [confirmations], shared with every other holder of the session. A tab of the
 * code a thread was written on ([writtenOn], showing a [DiffBasis.AsOf]) holds none: placement there does not use it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PullRequestDiffViewModelImpl(
    parent: CoroutineScope,
    override val key: ReviewKey,
    acquire: (holder: CoroutineScope) -> PullRequestSession,
    openKeys: StateFlow<Set<ReviewKey>>?,
    accountUsable: Flow<Boolean>?,
    private val visibilityStore: ThreadVisibilityStore,
    private val confirmations: CommentsConfirmations,
    private val writtenOn: Boolean = false,
    private val arrivalLimitMs: Long = ARRIVAL_LIMIT_MS,
    localState: LocalStateStore? = null,
    /** Has toolbars ask their actions for their state again, which they otherwise do only after some activity. */
    private val updateToolbars: () -> Unit = { ActivityTracker.getInstance().inc() },
    private val openWrittenOn: (file: ChangedFile, basis: DiffBasis.AsOf, thread: CommentThreadViewModel) -> Unit = { _, _, _ -> },
) : PullRequestDiffViewModel {
    private val scope: CoroutineScope = parent

    private val holder = SessionHolder(scope, key, acquire, openKeys, accountUsable)
    private val sessionState: StateFlow<PullRequestSession> = holder.session
    override val session: PullRequestSession get() = sessionState.value

    private val mutableChain = MutableStateFlow(DiffChain.EMPTY)
    override val chain: StateFlow<DiffChain> = mutableChain.asStateFlow()

    private val mutableSelection = MutableStateFlow(DiffSelection(0, null, 0))
    override val selection: StateFlow<DiffSelection> = mutableSelection.asStateFlow()

    private val mutableView = MutableStateFlow(DiffView(DiffChain.EMPTY, mutableSelection.value))
    override val view: StateFlow<DiffView> = mutableView.asStateFlow()

    private val mutableReveals = MutableSharedFlow<DiffReveal>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val reveals: SharedFlow<DiffReveal> = mutableReveals.asSharedFlow()

    override val visibility: StateFlow<ThreadVisibility> get() = visibilityStore.visibility

    override val offersUnresolved: Boolean get() = sessionState.value.capabilities.threadResolve

    private val details: StateFlow<PullRequest?> = sessionState.flatMapLatest { s -> s.details.map { it.lastValue } }
        .stateIn(scope, SharingStarted.Eagerly, sessionState.value.details.value.lastValue)

    override val currentHead: StateFlow<String?> =
        details.map { it?.source?.commitHash }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, details.value?.source?.commitHash)

    private val mutableCommentsHead = MutableStateFlow<String?>(null)
    override val commentsHead: StateFlow<String?> = mutableCommentsHead.asStateFlow()

    private val mutableConfirmationFailed = MutableStateFlow(false)
    override val confirmationFailed: StateFlow<Boolean> = mutableConfirmationFailed.asStateFlow()

    override fun retryConfirmation() {
        confirmation?.retryNow()
    }

    override val commentsProblem: StateFlow<String?> =
        sessionState.flatMapLatest { it.commentsProblem() }.stateIn(scope, SharingStarted.Eagerly, null)

    override fun retryComments() {
        scope.launch { sessionState.value.refresh(setOf(SessionPart.COMMENTS)) }
    }

    /** The confirmation held now, null while none is. */
    @Volatile
    private var confirmation: CommentsConfirmation? = null

    /** What the last successful confirmation found, null before one succeeded. */
    private val confirmed = MutableStateFlow<ConfirmedComments?>(null)

    /** The threads, their origins and the current records of the published ones. */
    private class ThreadData(
        val threads: List<CommentThreadViewModel>,
        val origins: Map<EntityId, ThreadOrigin>,
        val records: Map<EntityId, ThreadRecord>,
        val drafts: Map<EntityId, DraftOrigin> = emptyMap(),
    )

    private val threadData: StateFlow<ThreadData> = sessionState.flatMapLatest { s ->
        // The people of the pull request name mentions; they change rarely, so the threads are not rebuilt for other details.
        val people = s.details.map { state -> state.lastValue?.let { pr -> listOf(pr.author) + pr.reviewers + pr.participants.map { it.user } }.orEmpty() }
            .distinctUntilChanged()
        combine(s.comments, s.currentUser, people) { comments, user, users ->
            val items = comments.lastValue.orEmpty()
            ThreadData(CommentThreads.build(items, user, MentionDirectory.of(users)), ThreadOrigin.of(items), ThreadRecord.of(items), DraftOrigin.of(items))
        }
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, ThreadData(emptyList(), emptyMap(), emptyMap()))

    /** The content read so far, by basis and file. */
    private val loaded = MutableStateFlow<Map<Pair<DiffBasis, ChangedFile>, FileDiffContent>>(emptyMap())

    /** How the two sides of each file read line up in its diff, for moving between threads of both sides in order. */
    private val rows = java.util.concurrent.ConcurrentHashMap<Pair<DiffBasis, ChangedFile>, DiffRows>()

    private val destinationHead: Flow<String?> = details.map { it?.destination?.commitHash }.distinctUntilChanged()

    override val threads: StateFlow<List<FileThreads>> =
        combine(threadData, mutableChain, confirmed, loaded, destinationHead) { data, chain, confirmed, loaded, destination ->
        // A thread counts as confirmed while its values are the ones the confirmation recorded.
        val matching = confirmed?.records?.filter { (id, record) -> data.records[id] == record }?.keys.orEmpty()
        chain.files.map { file ->
            val context = PlacementContext(confirmed?.head, loaded[chain.basis to file], matching, confirmed?.records?.keys.orEmpty(), destination)
            ThreadPlacement.place(data.threads, data.origins, file, chain.basis, context, data.drafts)
        }
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, emptyList())
    private class Entry(val state: MutableStateFlow<FileDiffContent?>, var job: Job?)

    private val contents = HashMap<Pair<DiffBasis, ChangedFile>, Entry>()
    private val lock = Any()

    private val positionState = MutableStateFlow(DiffPosition(0, 0))
    private var position: DiffPosition
        get() = positionState.value
        set(value) {
            positionState.value = value
        }
    private var serial = 0L

    /** Selections come from the UI thread and, after a move to a file read later, from the threads' updates. */
    private val selectLock = Any()

    init {
        // While the diff is open its pull request's local state stays in memory, so its viewed marks show here.
        localState?.view(key, scope)
        // After a push the pull request's own diff is a different one: read its files again.
        scope.launch {
            var last: String? = null
            currentHead.collect { head ->
                if (head != null && last != null && !CommitHashes.sameCommit(head, last)) reloadAll { it is DiffBasis.WholePullRequest }
                if (head != null) last = head
            }
        }
        scope.launch { followConfirmation() }
        scope.launch { threads.collect { arrive(it) } }
        scope.launch { mutableConfirmationFailed.collect { failed -> if (failed) synchronized(selectLock) { arrival = null } } }
        // A new session is read anew: every file again. Compared by identity, so a replacement made before this
        // starts watching is not missed.
        val first = sessionState.value
        scope.launch { sessionState.dropWhile { it === first }.collect { reloadAll { true } } }
        // The same session, usable again: what failed while it was not, once its details are read again.
        scope.launch {
            holder.usableAgain.collectLatest {
                session.details.first { it !is LoadingState.Loading && (it as? LoadingState.Failed)?.error !is BitbucketError.Unauthorized }
                reloadAll(failedOnly = true) { true }
            }
        }
    }

    /**
     * Holds the confirmation of the session held while the tab shows the pull request's own diffs, and shows what it
     * found. A new session's confirmation is its own: a failure of the old one says nothing about it.
     */
    private suspend fun followConfirmation() {
        if (writtenOn) {
            // Placement there needs the comments but no confirmation of them.
            sessionState.collect { it.load(setOf(SessionPart.COMMENTS)) }
            return
        }
        val confirming = mutableChain.map { it.basis !is DiffBasis.AsOf }.distinctUntilChanged()
        combine(sessionState, confirming) { s, needed -> s to needed }.collectLatest { (s, needed) ->
            if (!needed) {
                s.load(setOf(SessionPart.COMMENTS))
                confirmation = null
                mutableConfirmationFailed.value = false
                return@collectLatest
            }
            coroutineScope {
                val held = confirmations.hold(s, this)
                confirmation = held
                launch { held.failed.collect { mutableConfirmationFailed.value = it } }
                held.confirmed.collect { found ->
                    if (found != null) {
                        confirmed.value = found
                        mutableCommentsHead.value = found.head
                    }
                }
            }
        }
    }

    private fun reloadAll(failedOnly: Boolean = false, predicate: (DiffBasis) -> Boolean) = synchronized(lock) {
        contents.filter { (key, entry) -> predicate(key.first) && (!failedOnly || entry.state.value is FileDiffContent.Failed) }
            .forEach { (key, entry) -> restart(entry, key.second, key.first) }
    }

    override fun setVisibility(visibility: ThreadVisibility) = visibilityStore.set(visibility)

    override val showOutdated: StateFlow<Boolean> get() = visibilityStore.showOutdated

    override fun setShowOutdated(show: Boolean) = visibilityStore.setShowOutdated(show)

    override val topPanel: StateFlow<TopPanelLayout> get() = visibilityStore.topPanel

    override fun setTopPanel(layout: TopPanelLayout) = visibilityStore.setTopPanel(layout)

    override fun visibleThreads(file: ChangedFile): Flow<FileThreads> =
        combine(threads, mutableChain, visibility, showOutdated) { all, chain, visibility, outdated ->
            val index = chain.files.indexOf(file)
            (all.getOrNull(index) ?: FileThreads.EMPTY).visible(visibility).let { if (outdated) it else it.withoutListedOutdated() }
        }.distinctUntilChanged()

    override fun content(file: ChangedFile): StateFlow<FileDiffContent?> {
        val basis = mutableChain.value.basis
        val entry = synchronized(lock) {
            contents.getOrPut(basis to file) { Entry(MutableStateFlow(null), null).also { start(it, file, basis) } }
        }
        return entry.state.asStateFlow()
    }

    override fun reload(file: ChangedFile) {
        val basis = mutableChain.value.basis
        synchronized(lock) {
            val entry = contents[basis to file] ?: return
            restart(entry, file, basis)
        }
    }

    private fun restart(entry: Entry, file: ChangedFile, basis: DiffBasis) {
        entry.job?.cancel()
        entry.state.value = null
        loaded.value -= basis to file
        rows.remove(basis to file)
        start(entry, file, basis)
    }

    private fun start(entry: Entry, file: ChangedFile, basis: DiffBasis) {
        val reading = session
        // Started once recorded as the entry's read, so a read that ends at once is not taken for a replaced one.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val content = try {
                FileDiffLoader(reading, { latestHead() }, { reading.details.value.lastValue?.destination?.commitHash }).load(file, basis)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileDiffContent.Failed(BitbucketError.Unexpected())
            }
            val lined = if (content is FileDiffContent.Texts) {
                try {
                    withContext(Dispatchers.Default) { DiffRows.of(content.before, content.after) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DiffRows.NONE
                }
            } else {
                null
            }
            val self = coroutineContext[Job]
            synchronized(lock) {
                // A read replaced by a newer one (a reload), or of a file no longer shown, leaves nothing behind.
                if (entry.job !== self || contents[basis to file] !== entry) return@launch
                // The file counts as read for the threads and the navigation before its content is shown.
                if (lined != null) rows[basis to file] = lined
                loaded.value += (basis to file) to content
                entry.state.value = content
            }
        }
        entry.job = job
        job.start()
    }

    /** The current source head for reading the pull request's own diff, waiting for the details when not yet known. */
    private suspend fun latestHead(): String? =
        session.details.first { it !is LoadingState.Loading || it.lastValue != null }.lastValue?.source?.commitHash

    override fun show(files: List<ChangedFile>, basis: DiffBasis, file: ChangedFile, reveal: DiffLine?) {
        val effective = if (basis is DiffBasis.WholePullRequest) DiffBasis.WholePullRequest(null) else basis
        val next = DiffChain(files.ifEmpty { listOf(file) }, effective)
        val changed = next != mutableChain.value
        if (changed) {
            synchronized(lock) {
                val keep = next.files.map { effective to it }.toSet()
                contents.entries.removeAll { (key, entry) -> (key !in keep).also { if (it) entry.job?.cancel() } }
                loaded.value = loaded.value.filterKeys { it in keep }
                rows.keys.retainAll(keep)
            }
            mutableChain.value = next
        }
        select(next, next.files.indexOf(file).coerceAtLeast(0), reveal, force = changed)
    }

    override fun select(index: Int, reveal: DiffLine?) = select(mutableChain.value, index, reveal, force = false)

    /**
     * Selects a file of [chain]. Selecting the file already shown only scrolls it ([reveals]), so its viewer, with its
     * folds and scroll position, stays.
     */
    private fun select(chain: DiffChain, index: Int, reveal: DiffLine?, force: Boolean, keepArrival: Boolean = false): Unit = synchronized(selectLock) {
        // Any other move or selection gives up a pending move.
        if (!keepArrival) arrival = null
        val size = chain.files.size
        if (size == 0) return
        val clamped = index.coerceIn(0, size - 1)
        position = if (reveal != null) positionAt(clamped, reveal.side, reveal.line) else DiffPosition(clamped, 0)
        val current = mutableView.value
        if (!force && current.selection.serial > 0 && current.chain == chain && current.selection.index == clamped) {
            if (reveal != null) mutableReveals.tryEmit(DiffReveal(chain.files[clamped], reveal))
            return
        }
        val selection = DiffSelection(clamped, reveal, ++serial)
        mutableSelection.value = selection
        mutableView.value = DiffView(chain, selection)
    }

    private fun order(): List<ThreadTarget> {
        val visibility = visibility.value
        val chain = mutableChain.value
        val read = loaded.value
        val shown = threads.value.map { it.visible(visibility) }
        // A file whose text is not read yet may have threads at its lines: those waiting for it, other than outdated
        // ones (listed at its top once read). A file already read is no such stop, whatever its threads wait for.
        val waiting = shown.mapIndexed { index, file ->
            val unread = chain.files.getOrNull(index)?.let { (chain.basis to it) !in read } ?: false
            if (unread) file.pending.firstOrNull { !it.isOutdated }?.id else null
        }
        return ThreadNavigation.order(shown.map { it.placed }, waiting, chain.files.map { rowsOf(chain.basis, it) })
    }

    private fun rowsOf(basis: DiffBasis, file: ChangedFile?): DiffRows = file?.let { rows[basis to it] } ?: DiffRows.NONE

    /** [line] of [side] in the file at [fileIndex] of the chain shown, with where it stands in that file's diff. */
    private fun positionAt(fileIndex: Int, side: DiffSide, line: Int): DiffPosition {
        val chain = mutableChain.value
        return DiffPosition(fileIndex, line, side, rowsOf(chain.basis, chain.files.getOrNull(fileIndex)).rank(side, line))
    }

    /**
     * A move to a file whose text was not read yet, in [chain]: once its threads are placed, the first (or last) of
     * them is moved to, unless the user moved in the meantime. Given up after [until] (a monotonic time in ms).
     */
    private class Arrival(val target: ThreadTarget, val chain: DiffChain, val file: ChangedFile, val until: Long)

    /** The pending [Arrival]; read and written under [selectLock]. */
    private var arrival: Arrival? = null

    private fun arrive(files: List<FileThreads>): Unit = synchronized(selectLock) {
        val pending = arrival ?: return
        val chain = mutableChain.value
        val index = mutableSelection.value.index
        if (chain != pending.chain || chain.files.getOrNull(index) != pending.file || now() > pending.until || mutableConfirmationFailed.value) {
            arrival = null
            return
        }
        if (files.size != chain.files.size) return
        val file = files[index].visible(visibility.value)
        if (file.placed.isEmpty()) {
            // Read, and nothing at a line or waiting any more: there is nothing to move to.
            if ((chain.basis to pending.file) in loaded.value && file.pending.none { !it.isOutdated }) arrival = null
            return
        }
        arrival = null
        val stops = ThreadNavigation.order(listOf(file.placed), rows = listOf(rowsOf(chain.basis, pending.file)))
        val stop = if (pending.target.fromBelow) stops.last() else stops.first()
        select(chain, index, DiffLine(stop.side, stop.line), force = false, keepArrival = false)
    }

    /** The user moved in the file shown (a click or a key in its text): a pending move is given up. */
    override fun userMoved() {
        synchronized(selectLock) { arrival = null }
    }

    private fun now(): Long = System.nanoTime() / NANOS_PER_MS

    override fun nextThread(caret: DiffLine?): ThreadTarget? = ThreadNavigation.next(order(), currentPosition(caret))

    override fun previousThread(caret: DiffLine?): ThreadTarget? = ThreadNavigation.previous(order(), currentPosition(caret))

    /** The caret in the file shown, else the last place moved to, or the top of the file shown when another was selected since. */
    private fun currentPosition(caret: DiffLine?): DiffPosition {
        val shown = mutableSelection.value.index
        if (caret != null) return positionAt(shown, caret.side, caret.line)
        return position.takeIf { it.fileIndex == shown } ?: DiffPosition(shown, 0)
    }

    override fun movedTo(place: DiffLine) {
        synchronized(selectLock) {
            arrival = null
            position = positionAt(mutableSelection.value.index, place.side, place.line)
        }
    }

    override fun goTo(target: ThreadTarget) {
        if (!target.waiting) {
            select(target.fileIndex, DiffLine(target.side, target.line))
            return
        }
        synchronized(selectLock) {
            val chain = mutableChain.value
            select(chain, target.fileIndex, null, force = false)
            val file = chain.files.getOrNull(mutableSelection.value.index) ?: return
            arrival = Arrival(target, chain, file, now() + arrivalLimitMs)
        }
        arrive(threads.value)
    }

    override val navigation: StateFlow<ThreadNavigationState> =
        combine(threads, mutableSelection, positionState, visibilityStore.visibility) { _, selection, _, _ ->
            ThreadNavigationState(selection.index, previousThread(null) != null, nextThread(null) != null)
        }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, ThreadNavigationState(0, hasPrevious = false, hasNext = false)).also { state ->
            // The toolbar follows a change of what the navigation buttons would do (a file switched to, or its threads
            // placed once its text is read).
            scope.launch { state.collect { updateToolbars() } }
            // And the number of drafts, which it names, with how many of them submitting the review sends.
            scope.launch { sessionState.flatMapLatest(UnsentDrafts::numbers).distinctUntilChanged().collect { updateToolbars() } }
        }

    override fun writtenOn(thread: CommentThreadViewModel): DiffBasis.AsOf? {
        val commits = thread.writtenOn ?: return null
        return DiffBasis.AsOf(commits.source, commits.destination, thread.anchor?.side ?: DiffSide.NEW)
    }

    override fun showWrittenOn(thread: CommentThreadViewModel, file: ChangedFile) {
        val basis = writtenOn(thread) ?: return
        val path = thread.anchor?.path ?: file.path
        // Only the comment's path is known for the code it was written on: the change to or from that path is shown.
        openWrittenOn(ChangedFile(FileChangeStatus.MODIFIED, path, path), basis, thread)
    }

    override fun viewerScope(): CoroutineScope = scope.supervisedChildScope()

    override fun close() {
        scope.cancel()
    }

    companion object {
        /** A view model over one [session] that is never acquired again. */
        fun of(
            parent: CoroutineScope,
            session: PullRequestSession,
            visibilityStore: ThreadVisibilityStore,
            confirmRetryFirstMs: Long = CONFIRM_RETRY_FIRST_MS,
            arrivalLimitMs: Long = ARRIVAL_LIMIT_MS,
            localState: LocalStateStore? = null,
            updateToolbars: () -> Unit = { ActivityTracker.getInstance().inc() },
            openWrittenOn: (file: ChangedFile, basis: DiffBasis.AsOf, thread: CommentThreadViewModel) -> Unit = { _, _, _ -> },
        ): PullRequestDiffViewModelImpl = PullRequestDiffViewModelImpl(
            parent, session.key, { session }, null, null, visibilityStore, CommentsConfirmations(parent, confirmRetryFirstMs),
            openWrittenOn = openWrittenOn, arrivalLimitMs = arrivalLimitMs, localState = localState, updateToolbars = updateToolbars,
        )

        /** How long a move to a file not read yet waits for its threads to be placed. */
        const val ARRIVAL_LIMIT_MS: Long = 10_000

        private const val NANOS_PER_MS = 1_000_000L

        /** The first pause before a failed confirmation of the comments' head is tried again; it doubles up to the maximum. */
        const val CONFIRM_RETRY_FIRST_MS: Long = CommentsConfirmations.RETRY_FIRST_MS
    }
}
