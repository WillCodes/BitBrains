package org.willcodes.bitbrains.ui.editor.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.ConfirmedComments
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.SessionHolder
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.FileChangeStatus
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.comment.CommentThreads
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.commentsProblem
import org.willcodes.bitbrains.ui.diff.NewSideThread
import org.willcodes.bitbrains.ui.diff.PlaceableThreads
import org.willcodes.bitbrains.ui.diff.PullRequestFileText
import org.willcodes.bitbrains.ui.diff.PullRequestFileTexts

/**
 * The review of the pull request of the checked-out branch, while review mode is on: the pull request's session (held
 * by a [SessionHolder] for as long as this review runs, replaced when it is closed under it), its details and changed
 * files, and, while the local code is [HeadRelation.reviewable], its threads, the comments' confirmation and the pull
 * request's text of each changed file, read once per source commit. Everything runs in [scope]; cancelling it lets
 * the session go.
 *
 * [relation] says how the commit checked out relates to the pull request's source commit as the session shows it now,
 * so a push to the pull request is noticed; while it is not reviewable editors only say why and offer to update.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ActiveReview(
    val scope: CoroutineScope,
    val key: ReviewKey,
    /** The git root the pull request's repository is checked out in; files are named relative to it. */
    val rootPath: String,
    sessions: PullRequestSessions,
    branch: StateFlow<BranchState?>,
    ancestry: CommitAncestry,
    /** The relation found when the pull request was chosen, shown until the session's details say otherwise. */
    initialRelation: HeadRelation,
    mode: StateFlow<ReviewMode>,
) {
    private val holder = SessionHolder(scope, key, { sessions.acquire(key, it) }, sessions.open)

    val session: StateFlow<PullRequestSession> get() = holder.session

    val details: StateFlow<PullRequest?> = holder.session.flatMapLatest { s -> s.details.map { it.lastValue } }
        .stateIn(scope, SharingStarted.Eagerly, holder.session.value.details.value.lastValue)

    /** The pull request's current source commit, null while unknown. */
    val head: StateFlow<String?> = details.map { it?.source?.commitHash }.distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, details.value?.source?.commitHash)

    /** The pull request's changed files, null until they are read. */
    val files: StateFlow<List<ChangedFile>?> = holder.session.flatMapLatest { s -> s.changes.map { it.lastValue?.files } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private val refreshCount = MutableStateFlow(0)

    /** Moves each time the session read the pull request's changes again, so what failed to be read can be read again. */
    val refreshes: StateFlow<Int> = refreshCount.asStateFlow()

    val threads: StateFlow<PlaceableThreads> = holder.session.flatMapLatest { s ->
        val people = s.details.map { state -> state.lastValue?.let { pr -> listOf(pr.author) + pr.reviewers + pr.participants.map { it.user } }.orEmpty() }
            .distinctUntilChanged()
        combine(s.comments, s.currentUser, people) { comments, user, users ->
            val items = comments.lastValue.orEmpty()
            PlaceableThreads.of(items, CommentThreads.build(items, user, MentionDirectory.of(users)))
        }
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, PlaceableThreads.EMPTY)

    /** Why no comments are shown, worded for display; null once they were read. */
    val commentsProblem: StateFlow<String?> = holder.session.flatMapLatest { it.commentsProblem() }.stateIn(scope, SharingStarted.Eagerly, null)

    /** Reads the comments again after [commentsProblem]. */
    fun retryComments() {
        scope.launch { holder.session.value.refresh(setOf(SessionPart.COMMENTS)) }
    }

    private val mutableConfirmed = MutableStateFlow<ConfirmedComments?>(null)

    /** What the last successful confirmation of the comments found, null before one succeeded. */
    val confirmed: StateFlow<ConfirmedComments?> = mutableConfirmed.asStateFlow()

    val relation: StateFlow<HeadRelation> = combine(branch.map { it?.localHead }.distinctUntilChanged(), head) { local, source -> local to source }
        .mapLatest { (local, source) ->
            if (source == null) initialRelation else BranchMatching.relation(rootPath, local, source, ancestry)
        }.stateIn(scope, SharingStarted.Eagerly, initialRelation)

    /** True while the local code cannot show this review, so the branch must be updated first. */
    val updateRequired: StateFlow<Boolean> = relation.map { !it.reviewable }.stateIn(scope, SharingStarted.Eagerly, !initialRelation.reviewable)

    /**
     * Each changed file's threads "next comment" stops at while it is not open, by its new path (see
     * [PlaceableThreads.stopsOnNewSide]); none while the local code cannot show the review.
     */
    val stops: StateFlow<Map<String, List<NewSideThread>>> = combine(threads, confirmed, head, files, combine(mode, updateRequired) { m, u -> m.takeUnless { u } }) { placeable, confirmed, head, files, shownMode ->
        if (head == null || files == null || shownMode == null || !shownMode.isOn) return@combine emptyMap()
        files.mapNotNull { file ->
            val path = file.newPath ?: return@mapNotNull null
            path to placeable.stopsOnNewSide(file, head, confirmed, shownMode.visibility)
        }.filter { it.second.isNotEmpty() }.toMap()
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private val texts = HashMap<Pair<String, ChangedFile>, Deferred<PullRequestFileText>>()

    init {
        scope.launch {
            combine(holder.session, relation.map { it.reviewable }.distinctUntilChanged()) { s, reviewable -> s to reviewable }.collectLatest { (s, reviewable) ->
                s.load(if (reviewable) setOf(SessionPart.COMMENTS, SessionPart.CHANGES) else setOf(SessionPart.CHANGES))
                if (!reviewable) return@collectLatest
                coroutineScope {
                    val held = sessions.confirmations.hold(s, this)
                    held.confirmed.collect { found -> if (found != null) mutableConfirmed.value = found }
                }
            }
        }
        scope.launch {
            holder.session.collectLatest { s ->
                var last: Any? = null
                s.changes.filterIsInstance<LoadingState.Loaded<*>>().collect { loaded ->
                    if (last != null && loaded !== last) refreshCount.value += 1
                    last = loaded
                }
            }
        }
        // A new source commit makes every text read so far an older one.
        scope.launch { head.collect { current -> synchronized(texts) { texts.keys.removeAll { (h, _) -> current == null || !CommitHashes.sameCommit(h, current) } } } }
    }

    /** The changed file at [path] (relative to [rootPath]) whose new side the editor shows, or null when the pull request does not change it. */
    fun changedFile(path: String): ChangedFile? = files.value?.let { changedFileIn(it, path) }

    /**
     * The pull request's text of [file] at the current source commit [head] (its merge base on the old side), shared
     * by every editor of the file. Only texts read in full are kept; anything else is read again by the next caller.
     */
    suspend fun texts(file: ChangedFile, head: String): PullRequestFileText {
        val reading = session.value
        val deferred = synchronized(texts) {
            texts.getOrPut(head to file) {
                scope.async {
                    try {
                        PullRequestFileTexts.load(reading, file, head) { reading.details.value.lastValue?.destination?.commitHash }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        PullRequestFileText.Failed(BitbucketError.Unexpected())
                    }
                }
            }
        }
        val content = deferred.await()
        if (content !is PullRequestFileText.Read) synchronized(texts) { if (texts[head to file] === deferred) texts.remove(head to file) }
        return content
    }

    fun close() = scope.cancel()

    companion object {
        /** The change among [files] that shows [path] on its new side, unless the pull request deletes it. */
        fun changedFileIn(files: List<ChangedFile>, path: String): ChangedFile? =
            files.firstOrNull { it.newPath == path && it.status != FileChangeStatus.REMOVED }
    }
}
