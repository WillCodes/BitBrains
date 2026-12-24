package org.willcodes.bitbrains.ui.timeline.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentThreads
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.timeline.SnippetState
import org.willcodes.bitbrains.ui.comment.ThreadResolution
import org.willcodes.bitbrains.ui.details.ChangedFileDiffRequest
import org.willcodes.bitbrains.ui.details.CommitSelection
import org.willcodes.bitbrains.ui.details.DiffLine
import org.willcodes.bitbrains.ui.details.FilesComparison
import org.willcodes.bitbrains.ui.timeline.PullRequestTimelineViewModel
import org.willcodes.bitbrains.ui.timeline.TimelineAvailability
import org.willcodes.bitbrains.ui.timeline.TimelineContent
import org.willcodes.bitbrains.ui.timeline.TimelineError
import org.willcodes.bitbrains.ui.timeline.TimelineHeader
import org.willcodes.bitbrains.ui.timeline.TimelineItem
import org.willcodes.bitbrains.ui.timeline.TimelinePartStatus
import org.willcodes.bitbrains.ui.timeline.TimelineSection
import java.time.Instant

/**
 * The timeline over one session. Every update of the details, comments or activity builds the entries again on a
 * background thread; an entry whose content did not change keeps the same object, so views only rebuild what changed.
 * Snippets are read only for the code threads shown.
 *
 * Order: the description first, then comment threads (by their first comment) and events by time. At equal times
 * events come before threads, and each keeps the order of its source.
 */
internal class PullRequestTimelineViewModelImpl(
    private val scope: CoroutineScope,
    private val session: PullRequestSession,
    override val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val outdatedStore: TimelineOutdatedStore = TimelineOutdatedStore.InMemory(),
    private val openDiffTarget: (TimelineDiffTarget) -> Unit,
) : PullRequestTimelineViewModel {
    init {
        require(batchSize > 0) { "Batches hold at least one entry" }
        // The changed files are for opening a thread's file in the diff.
        session.load(setOf(SessionPart.DETAILS, SessionPart.COMMENTS, SessionPart.ACTIVITY, SessionPart.CHANGES))
    }

    override val key: ReviewKey get() = session.key

    private val shown = MutableStateFlow(batchSize)

    /**
     * The oldest entry shown while older ones wait behind "show more", and how many entries were shown: entries that
     * arrive newer than it are added to those shown, so a new one never pushes an older one back out of view.
     * Written by [build], which runs one at a time.
     */
    @Volatile
    private var oldestShown: Pair<String, java.time.Instant>? = null

    @Volatile
    private var lastShownCount = 0
    private val mutableUnfolded = MutableStateFlow<Set<String>>(emptySet())
    private val snippets = SnippetLoader(scope, session)

    // Used only by the builder, which runs one update at a time.
    private var cache: Map<String, CachedItem> = emptyMap()
    private var events: Pair<List<ActivityEvent>, List<TimelineItem.Event>>? = null


    /** Where each code thread's code comes from, for opening it in the diff. */
    @Volatile
    private var sources: Map<String, SnippetSource> = emptyMap()

    /** Snippet state per code thread, kept across updates: rows keep their flow, and a new snippet replaces the old one only once it is read. */
    private val threadSnippets = java.util.concurrent.ConcurrentHashMap<String, ThreadSnippet>()

    private class CachedItem(val signature: Any, val item: TimelineItem)

    /** A comment whose thread is to be shown; [serial] tells a request for the same comment again apart. */
    private data class RevealRequest(val comment: EntityId, val serial: Long)

    private val revealSerial = java.util.concurrent.atomic.AtomicLong()

    /** The latest request; it is answered (or dropped) by the first build that has the comments read. */
    private val revealRequest = MutableStateFlow<RevealRequest?>(null)

    // Used only by the builder: the latest request answered, and the entry it named.
    private var answeredReveal: Long = 0
    private var lastReveal: org.willcodes.bitbrains.ui.timeline.TimelineReveal? = null

    private class ThreadSnippet {
        val state = MutableStateFlow<SnippetState>(SnippetState.Loading)

        @Volatile
        var requested: SnippetKey? = null
    }

    override val showOutdated: StateFlow<Boolean> get() = outdatedStore.showOutdated

    override val unfolded: StateFlow<Set<String>> = mutableUnfolded.asStateFlow()

    override val content: StateFlow<TimelineContent> =
        combine(
            session.details,
            session.comments,
            session.activity,
            session.currentUser,
            combine(shown, outdatedStore.showOutdated, revealRequest) { count, outdated, _ -> count to outdated },
        ) { details, comments, activity, user, (count, outdated) ->
            build(details, comments, activity, user, count, outdated)
        }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, TimelineContent.INITIAL)

    override fun reveal(comment: EntityId) {
        // Where a task is a comment, it is revealed as that comment.
        val shownAs = if (comment is EntityId.Task && session.capabilities.tasksAreComments) EntityId.Comment(comment.pr, comment.taskId) else comment
        revealRequest.value = RevealRequest(shownAs, revealSerial.incrementAndGet())
    }

    override fun setShowOutdated(show: Boolean) = outdatedStore.set(show)

    override fun isFoldable(item: TimelineItem): Boolean = when (item) {
        is TimelineItem.GeneralThread -> item.thread.resolution != null
        is TimelineItem.CodeThread -> item.thread.resolution != null || item.outdated
        else -> false
    }

    override fun setUnfolded(item: TimelineItem, unfolded: Boolean) {
        mutableUnfolded.update { if (unfolded) it + item.id else it - item.id }
    }

    override fun showMore() {
        shown.update { (maxOf(it, lastShownCount).toLong() + batchSize).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
    }

    override fun showAll() {
        shown.value = Int.MAX_VALUE
    }

    override fun retry(section: TimelineSection) {
        val part = when (section) {
            TimelineSection.DETAILS -> SessionPart.DETAILS
            TimelineSection.COMMENTS -> SessionPart.COMMENTS
            TimelineSection.ACTIVITY -> SessionPart.ACTIVITY
        }
        scope.launch { session.refresh(setOf(part), bypassCache = true) }
    }

    override fun refresh() {
        scope.launch { session.refresh(setOf(SessionPart.DETAILS, SessionPart.COMMENTS, SessionPart.ACTIVITY), bypassCache = true) }
        retryFailedSnippets()
    }

    override fun retryFailedSnippets() {
        threadSnippets.values.forEach { snippet ->
            val key = snippet.requested ?: return@forEach
            if (snippet.state.value is SnippetState.Failed) reload(snippet, key)
        }
    }

    /**
     * Opens [item]'s file in the diff at the thread's line: the pull request's current diff for a current thread, and
     * for an outdated one the code it was written on, the same as its snippet. An outdated thread whose commits are not
     * known opens the current diff at its file, from the start, as its line belongs to other code.
     */
    override fun openDiff(item: TimelineItem.CodeThread) {
        val anchor = item.anchor
        val line = DiffLine(anchor.side, anchor.lines.end)
        val writtenOn = sources[item.id] as? SnippetSource.WrittenOn
        if (item.outdated && writtenOn != null) {
            // Only the comment's path is known for the code it was written on: the change to or from that path is shown.
            val file = ChangedFile(FileChangeStatus.MODIFIED, anchor.path, anchor.path)
            val comparison = FilesComparison.AsOf(writtenOn.source, writtenOn.destination, anchor.side)
            openDiffTarget(TimelineDiffTarget(ChangedFileDiffRequest(key, file, CommitSelection.All, listOf(file), comparison), line))
            return
        }
        val files = currentFiles()
        val (file, atLine) = currentFileOf(anchor, files)
        openDiffTarget(TimelineDiffTarget(currentDiff(file, files), line.takeIf { atLine && !item.outdated }))
    }

    /**
     * The file of the pull request's current diff that [anchor] is on, and whether the diff shows the anchor at a line
     * of it ([ChangedFile.holds]). An anchor that names only the other side's path of a file (an old-side thread on a
     * renamed file's new path) is shown at the top of that file, not at a line. A path no file has gives a file of its
     * own, at the line.
     */
    private fun currentFileOf(anchor: CommentAnchor, files: List<ChangedFile>): Pair<ChangedFile, Boolean> {
        files.firstOrNull { it.holds(anchor) }?.let { return it to true }
        files.firstOrNull { it.names(anchor.path) }?.let { return it to false }
        return ChangedFile(FileChangeStatus.MODIFIED, anchor.path, anchor.path) to true
    }

    override fun retrySnippet(item: TimelineItem.CodeThread) {
        val source = sources[item.id] ?: return
        val snippet = threadSnippets[item.id] ?: return
        reload(snippet, SnippetKey(item.anchor, source))
    }

    private fun reload(snippet: ThreadSnippet, key: SnippetKey) {
        snippet.requested = key
        snippet.state.value = SnippetState.Loading
        snippets.load(key) { state -> if (snippet.requested == key) snippet.state.value = state }
    }

    override fun opensAtLine(item: TimelineItem.CodeThread): Boolean =
        if (item.outdated) sources[item.id] is SnippetSource.WrittenOn else currentFileOf(item.anchor, currentFiles()).second

    override fun openFile(item: TimelineItem.GeneralThread) {
        val path = item.filePath ?: return
        val files = currentFiles()
        val file = files.firstOrNull { it.newPath == path } ?: files.firstOrNull { it.oldPath == path }
            ?: ChangedFile(FileChangeStatus.MODIFIED, path, path)
        openDiffTarget(TimelineDiffTarget(currentDiff(file, files), null))
    }

    private fun currentFiles(): List<ChangedFile> = session.changes.value.lastValue?.files.orEmpty()

    /** The pull request's current diff of [files] at [file]; a file not among them (one only a comment names) is added at the end. */
    private fun currentDiff(file: ChangedFile, files: List<ChangedFile>) = ChangedFileDiffRequest(
        key = key,
        file = file,
        selection = CommitSelection.All,
        // The file shown is always among the files the diff moves between, so the diff selects that file.
        files = if (file in files) files else files + file,
        comparison = FilesComparison.WholePullRequest(session.details.value.lastValue?.source?.commitHash),
    )

    private fun build(
        details: LoadingState<PullRequest>,
        comments: LoadingState<List<ReviewComment>>,
        activity: LoadingState<List<ActivityEvent>>,
        user: User?,
        count: Int,
        showOutdated: Boolean,
    ): TimelineContent {
        val pr = details.lastValue
        val mentions = pr?.let { MentionDirectory.of(listOf(it.author) + it.reviewers + it.participants.map { p -> p.user }) } ?: MentionDirectory.NONE
        val nextCache = HashMap<String, CachedItem>()
        fun reuse(id: String, signature: Any, create: () -> TimelineItem): TimelineItem {
            val cached = cache[id]?.takeIf { it.signature == signature }?.item ?: create()
            nextCache[id] = CachedItem(signature, cached)
            return cached
        }

        val description = pr?.let {
            val signature = listOf(it.author, it.createdOn, it.description, it.reviewers, it.participants.map { p -> p.user })
            reuse("description", signature) { TimelineItem.Description(it.entityId, it.author, it.createdOn, it.description, mentions) }
        }

        val head = pr?.source?.commitHash
        val roots = comments.lastValue.orEmpty().mapNotNull { (it as? ReviewComment.Published)?.comment }.associateBy { it.entityId as EntityId }
        val threads = CommentThreads.build(comments.lastValue.orEmpty(), user, mentions)
        val nextSources = HashMap<String, SnippetSource>()
        val threadItems = threads.map { thread ->
            val anchor = thread.anchor
            val signature = ThreadSignature.of(thread, mentions)
            if (anchor == null) {
                val filePath = roots[thread.id]?.filePath
                reuse("thread:" + thread.id.asString(), signature to filePath) { TimelineItem.GeneralThread(thread, thread.root.createdAt, filePath) }
            } else {
                val source = sourceOf(thread, head)
                val snippetKey = SnippetKey(anchor, source)
                val id = "thread:" + thread.id.asString()
                nextSources[id] = source
                val snippet = threadSnippets.getOrPut(id) { ThreadSnippet() }
                reuse(id, signature) {
                    TimelineItem.CodeThread(thread, thread.root.createdAt, anchor, thread.isOutdated, snippet.state.asStateFlow())
                }
            }
        }

        val activityEvents = activity.lastValue.orEmpty()
        val eventItems = events?.takeIf { it.first === activityEvents }?.second ?: TimelineEvents.from(activityEvents).also { events = activityEvents to it }
        val listedThreads = if (showOutdated) threadItems else threadItems.filterNot { it is TimelineItem.CodeThread && it.outdated }
        val ordered = order(eventItems.map { reuse(it.id, it) { it } }, listedThreads)

        // Newest first, so what happened last is at the top, by the field for a new comment; the description, the
        // oldest entry, ends the list. Each thread keeps its comments in the order they were written.
        val all = ordered.asReversed() + listOfNotNull(description)
        // Counted from the oldest end: everything newer than the oldest entry shown stays shown.
        // When that entry is gone (deleted), the entries no older than it stay shown.
        val kept = oldestShown?.let { (id, date) ->
            all.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.plus(1) ?: (all.indexOfLast { it.date >= date } + 1)
        } ?: 0
        val visible = all.take(maxOf(count, kept, answerReveal(all, comments)))
        lastShownCount = visible.size
        oldestShown = if (visible.size < all.size) visible.lastOrNull()?.let { it.id to it.date } else null
        cache = nextCache
        sources = nextSources
        threadSnippets.keys.retainAll(nextSources.keys)
        visible.filterIsInstance<TimelineItem.CodeThread>().forEach { item ->
            val source = nextSources[item.id] ?: return@forEach
            val snippet = threadSnippets[item.id] ?: return@forEach
            val key = SnippetKey(item.anchor, source)
            if (snippet.requested != key) {
                snippet.requested = key
                snippets.load(key) { state -> if (snippet.requested == key) snippet.state.value = state }
            }
        }

        return TimelineContent(
            availability = availabilityOf(details),
            header = pr?.let { TimelineHeader(it.id.number, it.title, it.state, it.draft) },
            items = visible,
            hidden = all.size - visible.size,
            details = statusOf(details),
            comments = statusOf(comments),
            activity = statusOf(activity),
            hiddenOutdated = threadItems.size - listedThreads.size,
            reveal = lastReveal,
            all = all,
        )
    }

    /**
     * Answers the latest reveal request once the comments are read: the entry of the thread holding its comment is
     * named in [lastReveal], unfolded, and kept among the entries shown. Returns how many entries must be shown for
     * it (0 for no new answer). A comment not listed drops the request once the comments are fully read.
     */
    private fun answerReveal(all: List<TimelineItem>, comments: LoadingState<List<ReviewComment>>): Int {
        val request = revealRequest.value?.takeIf { it.serial > answeredReveal } ?: return 0
        if (comments.lastValue == null) return 0
        val index = all.indexOfFirst { item -> threadOf(item)?.let { holds(it, request.comment) } == true }
        if (index < 0) {
            if (comments is LoadingState.Loaded) answeredReveal = request.serial
            return 0
        }
        val item = all[index]
        answeredReveal = request.serial
        lastReveal = org.willcodes.bitbrains.ui.timeline.TimelineReveal(item.id, request.serial)
        if (isFoldable(item)) mutableUnfolded.update { it + item.id }
        shown.update { maxOf(it, index + 1) }
        return index + 1
    }

    private fun threadOf(item: TimelineItem): CommentThreadViewModel? = when (item) {
        is TimelineItem.GeneralThread -> item.thread
        is TimelineItem.CodeThread -> item.thread
        else -> null
    }

    private fun holds(thread: CommentThreadViewModel, comment: EntityId): Boolean =
        thread.id == comment || thread.root.id == comment || thread.replies.any { it.id == comment }

    /** Where [thread]'s snippet comes from: the current diff, or for an outdated thread the commits it was written on. */
    private fun sourceOf(thread: CommentThreadViewModel, head: String?): SnippetSource {
        if (!thread.isOutdated) return SnippetSource.Current(head)
        val commits = thread.writtenOn ?: return SnippetSource.None
        return SnippetSource.WrittenOn(commits.source, commits.destination)
    }

    private fun availabilityOf(details: LoadingState<PullRequest>): TimelineAvailability {
        val error = (details as? LoadingState.Failed)?.error
        return when {
            details.lastValue != null -> TimelineAvailability.AVAILABLE
            error is BitbucketError.NotFound -> TimelineAvailability.NOT_FOUND
            error is BitbucketError.Forbidden -> TimelineAvailability.FORBIDDEN
            error is BitbucketError.Unauthorized -> TimelineAvailability.SIGNED_OUT
            else -> TimelineAvailability.AVAILABLE
        }
    }

    private fun statusOf(state: LoadingState<*>): TimelinePartStatus = TimelinePartStatus(
        loading = state is LoadingState.Loading,
        error = (state as? LoadingState.Failed)?.error?.let(TimelineError::of),
        loaded = state.lastValue != null,
    )

    companion object {
        const val DEFAULT_BATCH_SIZE: Int = 50

        /**
         * Events and threads in time order. At equal times events come first (an approval and the comment written with
         * it read in that order), and items of one kind keep their source's order.
         */
        fun order(events: List<TimelineItem>, threads: List<TimelineItem>): List<TimelineItem> {
            val indexed = events.mapIndexed { index, item -> Triple(item, 0, index) } + threads.mapIndexed { index, item -> Triple(item, 1, index) }
            return indexed.sortedWith(compareBy<Triple<TimelineItem, Int, Int>>({ it.first.date }, { it.second }, { it.third })).map { it.first }
        }
    }
}

/**
 * What a thread shows, compared to tell whether a live update changed it. View models are rebuilt on every update; a
 * thread whose signature is unchanged keeps its old view model, so its view is not rebuilt.
 */
private data class ThreadSignature(
    val comments: List<CommentSignature>,
    val resolution: ThreadResolution?,
    val outdated: Boolean,
    val anchor: CommentAnchor?,
    val mentionNames: Map<String, String?>,
) {
    data class CommentSignature(
        val id: EntityId,
        val author: User?,
        val createdAt: Instant,
        val editedAt: Instant?,
        val deleted: Boolean,
        val body: String,
        val markers: List<Any>,
        /** The user's decision on a draft, which decides whether it can be published. */
        val triage: TriageState?,
    )

    companion object {
        private val MENTION = Regex("""@\{([^{}\s]{1,128})}""")

        /** Only the names of the users the thread mentions count, so a new participant does not rebuild every thread. */
        fun of(thread: CommentThreadViewModel, mentions: MentionDirectory): ThreadSignature {
            val comments = listOf(thread.root) + thread.replies
            return ThreadSignature(
                comments = comments.map { CommentSignature(it.id, it.author, it.createdAt, it.editedAt, it.isDeleted, it.body, it.markers, it.draft?.triage) },
                resolution = thread.resolution,
                outdated = thread.isOutdated,
                anchor = thread.anchor,
                mentionNames = comments.flatMap { comment -> MENTION.findAll(comment.body).map { it.groupValues[1] } }
                    .distinct().associateWith { mentions.displayName(it) },
            )
        }
    }
}
