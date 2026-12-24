package org.willcodes.bitbrains.ui.details.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.data.FileChanges
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestChanges
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.links.WebLinks
import org.willcodes.bitbrains.core.localstate.LocalLoad
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.localstate.ReviewMark
import org.willcodes.bitbrains.core.localstate.ReviewPoints
import org.willcodes.bitbrains.core.localstate.valueOrNull
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.combinedBuildState
import org.willcodes.bitbrains.core.data.failedWith
import org.willcodes.bitbrains.core.data.reloading
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.ParticipantRole
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.SafeLinks
import org.willcodes.bitbrains.ui.details.BuildRow
import org.willcodes.bitbrains.ui.details.BuildsSummary
import org.willcodes.bitbrains.ui.details.ChangedFileDiffRequest
import org.willcodes.bitbrains.ui.details.ChangedFilesContent
import org.willcodes.bitbrains.ui.details.CommitRow
import org.willcodes.bitbrains.ui.details.CommitSelection
import org.willcodes.bitbrains.ui.details.DetailsAvailability
import org.willcodes.bitbrains.ui.details.DetailsHeader
import org.willcodes.bitbrains.ui.details.DetailsPart
import org.willcodes.bitbrains.ui.details.DetailsSection
import org.willcodes.bitbrains.ui.details.DisplayState
import org.willcodes.bitbrains.ui.details.FilesComparison
import org.willcodes.bitbrains.ui.details.LastReviewOffer
import org.willcodes.bitbrains.ui.details.PartError
import org.willcodes.bitbrains.ui.details.PullRequestDetailsViewModel
import org.willcodes.bitbrains.ui.details.ReviewerRow
import org.willcodes.bitbrains.ui.details.TreeMode
import org.willcodes.bitbrains.ui.text.OutsideText
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The details view model over one pull request session. Every part is derived from the session's flows; the
 * changes of one commit, or since a commit, are read on demand and kept for a few selections.
 */
internal class PullRequestDetailsViewModelImpl(
    private val scope: CoroutineScope,
    private val session: PullRequestSession,
    private val treeModeStore: TreeModeStore,
    private val maxCachedSelections: Int = MAX_CACHED_COMMITS,
    private val localState: LocalStateStore? = null,
    private val detailsRetryPause: Duration = DETAILS_RETRY_PAUSE,
    private val server: ServerAddress = ServerAddress.Cloud,
    private val diffOpener: (ChangedFileDiffRequest, Boolean) -> Unit = { _, _ -> },
) : PullRequestDetailsViewModel {
    override val key: ReviewKey get() = session.key

    override val webUrl: String = WebLinks.of(server).pullRequest(key.pr)

    override val showsBuilds: Boolean = ServerCapabilities.of(server).buildStatuses

    /** The parts of the session the details show: loaded when the view opens and read again on refresh. */
    private val shownParts: Set<SessionPart> =
        setOfNotNull(SessionPart.DETAILS, SessionPart.STATUSES.takeIf { showsBuilds }, SessionPart.CHANGES)

    override val availability: StateFlow<DetailsAvailability> = session.details.map(::availabilityOf)
        .stateIn(scope, SharingStarted.Eagerly, availabilityOf(session.details.value))

    override val header: StateFlow<DetailsPart<DetailsHeader>> = combine(session.details, session.currentUser) { details, user ->
        DetailsPart.of(details) { header(it, user) }
    }.stateIn(scope, SharingStarted.Eagerly, DetailsPart.of(session.details.value) { header(it, session.currentUser.value) })

    override val reviewers: StateFlow<DetailsPart<List<ReviewerRow>>> = combine(session.details, session.currentUser) { details, user ->
        DetailsPart.of(details) { reviewerRows(it, user) }
    }.stateIn(scope, SharingStarted.Eagerly, DetailsPart.of(session.details.value) { reviewerRows(it, session.currentUser.value) })

    override val builds: StateFlow<DetailsPart<BuildsSummary>> = combine(session.statuses, session.details) { statuses, details ->
        DetailsPart.of(statuses) { buildsSummary(it, details.lastValue?.source?.commitHash) }
    }.stateIn(scope, SharingStarted.Eagerly, DetailsPart.of(session.statuses.value) { buildsSummary(it, session.details.value.lastValue?.source?.commitHash) })

    override val commits: StateFlow<DetailsPart<List<CommitRow>>> = session.changes.map { changes -> DetailsPart.of(changes, ::commitRows) }
        .stateIn(scope, SharingStarted.Eagerly, DetailsPart.of(session.changes.value, ::commitRows))

    private val selection = MutableStateFlow<CommitSelection>(CommitSelection.All)
    override val commitSelection: StateFlow<CommitSelection> = selection.asStateFlow()

    /**
     * The changed files of single commits and of ranges, by [FileSource.key], read on demand; at most
     * [maxCachedSelections] are kept, never the selected one's dropped.
     */
    private val selectionFiles = MutableStateFlow<Map<String, LoadingState<FileChanges>>>(emptyMap())

    /** The running or finished read of each key in [selectionFiles]; pruned with it. Guarded by itself. */
    private val selectionLoads = HashMap<String, Job>()

    override val files: StateFlow<DetailsPart<ChangedFilesContent>> =
        combine(selection, session.changes, session.details, selectionFiles) { selected, changes, details, cached ->
            filesPart(selected, changes, details, cached)
        }.stateIn(scope, SharingStarted.Eagerly, filesPart(selection.value, session.changes.value, session.details.value, selectionFiles.value))

    override val treeMode: StateFlow<TreeMode> get() = treeModeStore.mode

    private val refreshRunning = MutableStateFlow(false)
    override val refreshing: StateFlow<Boolean> = refreshRunning.asStateFlow()

    init {
        // Held before its state is asked for, so the store keeps that state for as long as this view lives.
        localState?.view(key, scope)
    }

    /** Commits of earlier reviews found gone from the repository (after a force push) when their changes were read. */
    private val goneReviews = MutableStateFlow<Set<String>>(emptySet())

    override val lastReview: StateFlow<LastReviewOffer?> = if (localState == null) {
        MutableStateFlow(null)
    } else {
        combine(localState.state(key), session.details, goneReviews) { state, details, gone -> offerOf(state.valueOrNull?.lastReview, details.lastValue?.source?.commitHash, gone) }
            .stateIn(scope, SharingStarted.Eagerly, offerOf(localState.state(key).value.valueOrNull?.lastReview, sourceHead(), emptySet()))
    }

    override val lastReviewGone: StateFlow<Boolean> = if (localState == null) {
        MutableStateFlow(false)
    } else {
        combine(localState.state(key), goneReviews) { state, gone -> state.valueOrNull?.lastReview?.commit?.let { it in gone } == true }
            .stateIn(scope, SharingStarted.Eagerly, false)
    }

    init {
        session.load(shownParts)
        localState?.let(::rememberWhatIsSeen)
        // A commit that is no longer part of the pull request (after a force push) falls back to all commits.
        scope.launch {
            session.changes.collect { changes ->
                val current = selection.value
                if (changes is LoadingState.Loaded && current is CommitSelection.One && changes.value.commits.none { CommitHashes.sameCommit(it.hash, current.hash) }) {
                    selection.compareAndSet(current, CommitSelection.All)
                }
            }
        }
        // The selection's files are read when first needed, and again for a range when the source head moves.
        scope.launch {
            combine(selection, session.details.map { it.lastValue?.source?.commitHash }.distinctUntilChanged(), ::fileSource).collect { source ->
                if (source != null && selectionFiles.value[source.key] == null) load(source, fresh = false)
            }
        }
    }

    override fun selectCommit(selection: CommitSelection) {
        val chosen = when (selection) {
            CommitSelection.All -> selection
            is CommitSelection.One -> session.changes.value.lastValue?.commits
                ?.firstOrNull { CommitHashes.sameCommit(it.hash, selection.hash) }?.let { CommitSelection.One(it.hash) } ?: CommitSelection.All
            is CommitSelection.Since -> if (CommitHashes.isValid(selection.hash)) selection else CommitSelection.All
        }
        this.selection.value = chosen
        val source = fileSource(chosen, sourceHead()) ?: return
        val state = selectionFiles.value[source.key]
        if (state == null || state is LoadingState.Failed) load(source, fresh = false)
    }

    override fun setTreeMode(mode: TreeMode) = treeModeStore.set(mode)

    override fun refresh() {
        if (!refreshRunning.compareAndSet(expect = false, update = true)) return
        scope.launch {
            try {
                // The files of a single commit or range are read again only for the selection on show; others when next chosen.
                val shown = fileSource(selection.value, sourceHead())
                synchronized(selectionLoads) {
                    selectionFiles.update { cached -> cached.filterKeys { it == shown?.key } }
                    prune(selectionFiles.value.keys)
                }
                if (shown != null) load(shown, fresh = true)
                // Parts other views of the pull request show are read again too, so they show what the details show.
                session.refresh(shownParts + session.startedParts(), bypassCache = true)
            } finally {
                refreshRunning.value = false
            }
        }
    }

    override fun retry(section: DetailsSection) {
        val part = when (section) {
            DetailsSection.HEADER, DetailsSection.REVIEWERS -> SessionPart.DETAILS
            DetailsSection.BUILDS -> SessionPart.STATUSES
            DetailsSection.COMMITS -> SessionPart.CHANGES
            DetailsSection.FILES -> when (val shown = selection.value) {
                CommitSelection.All -> SessionPart.CHANGES
                is CommitSelection.One, is CommitSelection.Since -> {
                    val source = fileSource(shown, sourceHead())
                    if (source != null) {
                        load(source, fresh = true)
                        return
                    }
                    // A range needs the source head first; once it is known, its files are read.
                    SessionPart.DETAILS
                }
            }
        }
        scope.launch { session.refresh(setOf(part), bypassCache = true) }
    }

    override fun openDiff(file: ChangedFile, focus: Boolean) {
        val content = files.value.value ?: return
        if (file !in content.files) return
        diffOpener(ChangedFileDiffRequest(key, file, content.selection, content.files, content.comparison), focus)
    }

    private fun sourceHead(): String? = session.details.value.lastValue?.source?.commitHash

    /**
     * While this view is open: the pull request counts as read and each version of it shown is recorded as seen. After
     * the user's own approval, change request or comment here, the details are read again, so a later update time
     * Bitbucket gives the pull request for it is seen too and the pull request is not unread once the view closes.
     *
     * The last review comes from Bitbucket's activity alone, with Bitbucket's times. The activity is read only when no
     * review is recorded or the source moved on since the recorded one: a review at the current head changes nothing
     * the view offers. Once read, the session reads it again after each of the user's own writes.
     */
    private fun rememberWhatIsSeen(store: LocalStateStore) {
        scope.launch {
            combine(store.state(key), session.details.map { it.lastValue?.source?.commitHash }.distinctUntilChanged(), ::Pair)
                .first { (state, head) ->
                    val known = (state as? LocalLoad.Ready)?.value ?: return@first false
                    head != null && known.lastReview?.commit?.let { CommitHashes.sameCommit(it, head) } != true
                }
            session.load(setOf(SessionPart.ACTIVITY))
        }
        scope.launch {
            combine(session.activity, session.currentUser, ::Pair).collect { (activity, me) ->
                val events = (activity as? LoadingState.Loaded)?.value ?: return@collect
                ReviewPoints.lastReview(events, me ?: return@collect)?.let { store.recordReview(key, it) }
            }
        }
        scope.launch {
            var before: Shown? = null
            combine(session.details, session.currentUser, ::Pair).collect { (details, me) ->
                val pr = (details as? LoadingState.Loaded)?.value ?: return@collect
                store.markSeen(key.account, pr)
                val now = Shown(pr.source.commitHash, pr.updatedOn, pr.commentCount, me?.let(pr::verdictOf))
                val previous = before
                before = now
                if (previous != null && now.followsOwnWrite(previous)) readDetailsAgain()
            }
        }
    }

    /** What the details showed of the pull request, to tell the user's own writes here from others' changes read. */
    private data class Shown(val head: String?, val updatedOn: Instant, val comments: Int, val verdict: ReviewVerdict?) {
        /**
         * True when this follows [previous] through the user's own write here: the verdict changed with the source
         * where it was, or a comment was added with no update read (the session counts the user's own comment at once).
         */
        fun followsOwnWrite(previous: Shown): Boolean =
            head == previous.head && (verdict != previous.verdict || (updatedOn == previous.updatedOn && comments != previous.comments))
    }
    /** Reads the details again; a read that fails is tried once more after [detailsRetryPause]. */
    private fun readDetailsAgain() {
        scope.launch {
            session.refresh(setOf(SessionPart.DETAILS), bypassCache = true)
            if (session.details.value !is LoadingState.Failed) return@launch
            delay(detailsRetryPause)
            session.refresh(setOf(SessionPart.DETAILS), bypassCache = true)
        }
    }
    /** Where the files of [selected] are read from; null for all commits, and for a range until the source head is known. */
    private fun fileSource(selected: CommitSelection, head: String?): FileSource? = when (selected) {
        CommitSelection.All -> null
        is CommitSelection.One -> FileSource(selected.hash) { session.commitChanges(selected.hash) }
        is CommitSelection.Since -> head?.let { to -> FileSource("${selected.hash}..$to", since = selected.hash) { session.changesBetween(selected.hash, to) } }
    }

    private fun load(source: FileSource, fresh: Boolean) {
        synchronized(selectionLoads) {
            if (!fresh && (selectionLoads[source.key]?.isActive == true || selectionFiles.value[source.key] is LoadingState.Loaded)) return
            selectionLoads.remove(source.key)?.cancel()
            selectionFiles.update { cached -> cached + (source.key to (cached[source.key] ?: LoadingState.INITIAL).reloading()) }
            evict(source.key)
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                val read = source.read()
                synchronized(selectionLoads) {
                    // A read whose entry was dropped or replaced in the meantime writes nothing.
                    if (selectionLoads[source.key] !== job) return@launch
                    selectionFiles.update { cached ->
                        val before = cached[source.key] ?: LoadingState.INITIAL
                        cached + (source.key to when (read) {
                            is BitbucketResult.Success -> LoadingState.Loaded(read.value)
                            is BitbucketResult.Failure -> before.failedWith(read.error)
                        })
                    }
                    if (source.since != null && read is BitbucketResult.Failure && read.error is BitbucketError.NotFound) sinceGone(source.since)
                }
            }
            selectionLoads[source.key] = job
            job.start()
        }
    }

    /** Drops the oldest entries beyond the limit, never [loading] nor the selection on show; their reads stop. Holds the lock. */
    private fun evict(loading: String) {
        val cached = selectionFiles.value
        if (cached.size <= maxCachedSelections) return
        val shown = fileSource(selection.value, sourceHead())?.key
        val drop = cached.keys.filter { it != loading && it != shown }.take(cached.size - maxCachedSelections).toSet()
        selectionFiles.update { current -> current.filterKeys { it !in drop } }
        prune(selectionFiles.value.keys)
    }

    /** Stops and forgets the reads of keys no longer in [kept]. Holds the lock. */
    private fun prune(kept: Set<String>) {
        selectionLoads.keys.filter { it !in kept }.forEach { selectionLoads.remove(it)?.cancel() }
    }

    /** The number of reads remembered, for tests. */
    internal val rememberedReads: Int get() = synchronized(selectionLoads) { selectionLoads.size }

    private fun filesPart(
        selected: CommitSelection,
        changes: LoadingState<PullRequestChanges>,
        details: LoadingState<PullRequest>,
        cached: Map<String, LoadingState<FileChanges>>,
    ): DetailsPart<ChangedFilesContent> {
        val head = details.lastValue?.source?.commitHash
        return when (selected) {
            CommitSelection.All -> DetailsPart.of(changes) { content(selected, it.files, FilesComparison.WholePullRequest(head), it.filesCutShort) }
            is CommitSelection.One -> {
                val parent = changes.lastValue?.commits?.firstOrNull { it.hash == selected.hash }?.parents?.firstOrNull()
                DetailsPart.of(cached[selected.hash] ?: LoadingState.INITIAL) { content(selected, it.files, FilesComparison.SingleCommit(selected.hash, parent), it.cutShort) }
            }
            is CommitSelection.Since -> when (head) {
                // Until the source head is known the range cannot be read; a failed details read is the range's failure.
                null -> if (details is LoadingState.Failed) DetailsPart(null, loading = false, error = PartError.of(details.error)) else DetailsPart.LOADING
                else -> DetailsPart.of(cached["${selected.hash}..$head"] ?: LoadingState.INITIAL) {
                    content(selected, it.files, FilesComparison.Between(selected.hash, head), it.cutShort)
                }
            }
        }
    }

    /**
     * The commit [since] a range starts at is gone from the repository (after a force push): the changes since it
     * cannot be shown, so the offer of them is dropped and all commits are shown instead.
     */
    private fun sinceGone(since: String) {
        goneReviews.update { it + since }
        selection.compareAndSet(CommitSelection.Since(since), CommitSelection.All)
    }

    /** A read of changed files, cached under [key]; [since] is the commit a range starts at. */
    private class FileSource(val key: String, val since: String? = null, val read: suspend () -> BitbucketResult<FileChanges>)

    companion object {
        /** How many single commits' or ranges' changes are kept once read. */
        const val MAX_CACHED_COMMITS: Int = 20

        /** The pause before a failed read of the details after the user's own write is tried once more. */
        val DETAILS_RETRY_PAUSE: Duration = 3.seconds

        private fun availabilityOf(details: LoadingState<PullRequest>): DetailsAvailability =
            when ((details as? LoadingState.Failed)?.error) {
                is BitbucketError.NotFound -> DetailsAvailability.NOT_FOUND
                is BitbucketError.Forbidden -> DetailsAvailability.FORBIDDEN
                else -> DetailsAvailability.AVAILABLE
            }

        /**
         * The offer of the changes since [mark], given the source [head]: changes exist when the head is known and is
         * another commit. None when the reviewed commit is among [gone].
         */
        fun offerOf(mark: ReviewMark?, head: String?, gone: Set<String> = emptySet()): LastReviewOffer? =
            mark?.takeIf { it.commit !in gone }?.let { LastReviewOffer(it.commit, it.at, head != null && !CommitHashes.sameCommit(head, it.commit)) }

        fun displayState(pr: PullRequest): DisplayState = when (pr.state) {
            PullRequestState.OPEN -> if (pr.draft) DisplayState.DRAFT else DisplayState.OPEN
            PullRequestState.MERGED -> DisplayState.MERGED
            PullRequestState.DECLINED -> DisplayState.DECLINED
            PullRequestState.SUPERSEDED -> DisplayState.SUPERSEDED
        }

        fun header(pr: PullRequest, me: User?): DetailsHeader = DetailsHeader(
            number = pr.id.number,
            title = OutsideText.line(pr.title),
            state = displayState(pr),
            sourceBranch = OutsideText.line(pr.source.branch),
            targetBranch = OutsideText.line(pr.destination.branch),
            sourceRepository = pr.source.repository.fullName.takeIf { pr.isFromFork },
            author = pr.author,
            authorIsCurrentUser = me != null && me.uuid == pr.author.uuid,
            createdOn = pr.createdOn,
            updatedOn = pr.updatedOn,
            description = pr.description,
        )

        fun reviewerRows(pr: PullRequest, me: User?): List<ReviewerRow> {
            val byUser = pr.participants.associateBy { it.user.uuid }
            val reviewers = LinkedHashMap<String, ReviewerRow>()
            fun row(user: User, role: ParticipantRole) =
                ReviewerRow(user, role, byUser[user.uuid]?.verdict ?: ReviewVerdict.NONE, me != null && me.uuid == user.uuid)
            pr.reviewers.forEach { reviewers.putIfAbsent(it.uuid, row(it, ParticipantRole.REVIEWER)) }
            pr.participants.filter { it.role == ParticipantRole.REVIEWER }.forEach { reviewers.putIfAbsent(it.user.uuid, row(it.user, ParticipantRole.REVIEWER)) }
            val others = pr.participants
                .filter { it.user.uuid !in reviewers }
                .filter { it.user.uuid != pr.author.uuid || it.verdict != ReviewVerdict.NONE }
                .distinctBy { it.user.uuid }
                .map { row(it.user, ParticipantRole.PARTICIPANT) }
            return reviewers.values.toList() + others
        }

        fun buildsSummary(statuses: List<BuildStatus>, headCommit: String?): BuildsSummary {
            fun isCurrent(status: BuildStatus) = headCommit == null || CommitHashes.sameCommit(status.commitHash, headCommit)
            val current = statuses.filter(::isCurrent)
            val currentKeys = current.map { it.key }.toSet()
            val older = statuses.filter { !isCurrent(it) && it.key !in currentKeys }.distinctBy { it.key }
            val rows = (current + older).map { status ->
                BuildRow(
                    key = status.key,
                    name = OutsideText.line(status.name?.takeIf { it.isNotBlank() } ?: status.key),
                    state = status.state,
                    description = status.description?.takeIf { it.isNotBlank() }?.let(OutsideText::line),
                    url = SafeLinks.httpUrl(status.url),
                    current = isCurrent(status),
                )
            }
            return BuildsSummary(rows, combinedBuildState(current))
        }

        fun commitRows(changes: PullRequestChanges): List<CommitRow> = changes.commits.reversed().map(::commitRow)

        private fun commitRow(commit: Commit): CommitRow = CommitRow(
            hash = commit.hash,
            message = OutsideText.block(commit.message),
            author = OutsideText.line(commit.author.user?.displayName ?: commit.author.name),
            authorUser = commit.author.user,
            date = commit.date,
        )

        private fun content(selection: CommitSelection, files: List<ChangedFile>, comparison: FilesComparison, cutShort: Boolean) =
            ChangedFilesContent(selection, files.take(ChangedFilesContent.MAX_FILES), files.size, comparison, cutShort)
    }
}
