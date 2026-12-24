package org.willcodes.bitbrains.ui.review.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.DraftPublisher
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.drafts.SetAsideReason
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.CommentMarkdown
import org.willcodes.bitbrains.ui.comment.CommentMarker
import org.willcodes.bitbrains.ui.comment.CommentViewModel
import org.willcodes.bitbrains.ui.comment.EditorKey
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.WriteOutcome
import org.willcodes.bitbrains.ui.review.DiscardAllState
import org.willcodes.bitbrains.ui.review.DraftCode
import org.willcodes.bitbrains.ui.review.DraftCondition
import org.willcodes.bitbrains.ui.review.DraftPlace
import org.willcodes.bitbrains.ui.review.DraftTriageViewModel
import org.willcodes.bitbrains.ui.review.LeftOutReason
import org.willcodes.bitbrains.ui.review.NotPlaceableReason
import org.willcodes.bitbrains.ui.review.PublishAllState
import org.willcodes.bitbrains.ui.review.Publishable
import org.willcodes.bitbrains.ui.review.ReviewBar
import org.willcodes.bitbrains.ui.review.ReviewWriting
import org.willcodes.bitbrains.ui.review.TriageActionKind
import org.willcodes.bitbrains.ui.review.TriageContent
import org.willcodes.bitbrains.ui.review.TriageCounts
import org.willcodes.bitbrains.ui.review.TriageEditor
import org.willcodes.bitbrains.ui.review.TriageFilter
import org.willcodes.bitbrains.ui.review.TriageItem
import org.willcodes.bitbrains.ui.review.UiReviewBundle
import org.willcodes.bitbrains.ui.tasks.TaskEditorKey
import org.willcodes.bitbrains.ui.tasks.TaskRow
import org.willcodes.bitbrains.ui.tasks.TaskWriting
import org.willcodes.bitbrains.ui.text.OutsideText
import java.time.Instant

/** What reading the code of a draft gave: the file's text (lines separated by `\n`), or why there is none. */
internal sealed interface CodeRead {
    data class Text(val text: String) : CodeRead

    /** No code can be shown, for [reason] (plain text). */
    data class Unavailable(val reason: String) : CodeRead

    /** Reading failed with [message] (plain text); reading again may work. */
    data class Failed(val message: String, val details: String? = null) : CodeRead
}

/** Reads the text of the file a positioned draft is on, at [revision], the source commit it was written on. */
internal fun interface DraftCodeReader {
    suspend fun read(session: PullRequestSession, anchor: CommentAnchor, revision: String?): CodeRead
}

/**
 * [DraftTriageViewModel] of the pull request [key], running in [scope].
 *
 * - [writing] is the pull request's shared writing state: comment editors and publishing or discarding several at once
 *   go through it, so every view of the pull request agrees; [tasks] is its task writing, whose session ([TaskWriting.session])
 *   is the one read here.
 * - [store] and [publisher] are looked up when used; changes to one draft go to them directly, each once.
 * - [codeReader] reads the code a draft is on; [navigate] opens a place in the review; [onPostedElsewhere] is told when a
 *   draft published on its own ended up on another commit than the one the user saw.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class DraftTriageViewModelImpl(
    private val scope: CoroutineScope,
    override val key: ReviewKey,
    private val writing: ReviewWriting,
    private val tasks: TaskWriting,
    private val store: () -> DraftStore,
    private val publisher: () -> DraftPublisher,
    private val codeReader: DraftCodeReader,
    private val onPostedElsewhere: () -> Unit = {},
    private val navigate: suspend (BitBrainsLink) -> Unit,
) : DraftTriageViewModel {
    private val session: StateFlow<PullRequestSession> get() = tasks.session

    // ---- reading the drafts --------------------------------------------------------------------------------------

    private sealed interface Read {
        data object Loading : Read

        data class Failed(val message: String, val details: String?) : Read

        data class Loaded(val drafts: List<Draft>) : Read
    }

    private val reads = MutableStateFlow(0)

    private val draftsRead: StateFlow<Read> = reads.flatMapLatest {
        flow { emit(store().drafts(key)) }
            .flatMapLatest { it }
            .map<List<Draft>, Read> { list -> Read.Loaded(list.sortedWith(compareBy<Draft> { it.createdAt }.thenBy { it.id.value })) }
            .onStart { emit(Read.Loading) }
            .catch { e -> if (e is RuntimeException) emit(Read.Failed(UiReviewBundle.message("triage.read.failed"), e.javaClass.simpleName)) else throw e }
    }.stateIn(scope, SharingStarted.Eagerly, Read.Loading)

    override fun reload() = reads.update { it + 1 }

    init {
        // Replies and tasks on published comments are checked against the comments, so they are read.
        scope.launch { session.collect { it.load(setOf(SessionPart.COMMENTS)) } }
    }

    // One at a time, and one more for however many were asked for meanwhile.
    private val rereads = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch { for (asked in rereads) session.value.readAgain(setOf(SessionPart.DETAILS)) }
    }

    override fun readPullRequestAgain() {
        rereads.trySend(Unit)
    }

    // ---- changes to one draft -------------------------------------------------------------------------------------

    /**
     * The change running on a draft ([busy]), or how the last one failed ([failure]), and which change that was.
     * [isUncheckable] when the draft's lines were found to be beyond checking, as [found] says while another change is
     * made to it: that stands until publishing it is tried again, or it is dismissed.
     */
    private data class ActionState(val last: TriageActionKind, val busy: Boolean, val failure: WriteOutcome.Failed? = null, val isUncheckable: Boolean = false, val found: WriteOutcome.Failed? = null) {
        /** What was found of its lines. */
        val finding: WriteOutcome.Failed? get() = found ?: failure?.takeIf { isUncheckable && last == TriageActionKind.PUBLISH }
    }

    private val actions = MutableStateFlow<Map<DraftId, ActionState>>(emptyMap())

    init {
        // A failure kept for a draft that has gone since (published or discarded elsewhere) is let go.
        scope.launch {
            draftsRead.collect { read ->
                if (read !is Read.Loaded) return@collect
                val present = read.drafts.map { it.id }.toSet()
                actions.update { states -> if (states.keys.all { it in present }) states else states.filter { (id, state) -> state.busy || id in present } }
            }
        }
    }

    // ---- what is shown --------------------------------------------------------------------------------------------

    private val mutableFilter = MutableStateFlow(TriageFilter.BOTH)
    override val filter: StateFlow<TriageFilter> = mutableFilter.asStateFlow()

    override fun setFilter(filter: TriageFilter) {
        mutableFilter.value = filter
    }

    override val blockedReason: StateFlow<String?> get() = writing.drafts.blockedReason

    override val publishState: StateFlow<PublishAllState> get() = writing.drafts.publishState

    override val discardState: StateFlow<DiscardAllState> get() = writing.drafts.discardState

    override val storeNotice: StateFlow<String?> = writing.drafts.setAside.map { files ->
        files.firstOrNull { it.reason == SetAsideReason.INACCESSIBLE || it.reason == SetAsideReason.OPEN_ELSEWHERE }?.let { ReviewBar.reasonText(it.reason) }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    override val keptEditNotice: StateFlow<String?> = combine(writing.comments.orphaned, tasks.orphaned) { comments, taskEditors ->
        listOfNotNull(
            "triage.kept.comment".takeIf { comments.any { it is EditorKey.Edit && it.inTriage } },
            "triage.kept.task".takeIf { taskEditors.any { it is TaskEditorKey.Edit && it.inTriage } },
        ).map { UiReviewBundle.message(it) }.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** The drafts open in an editor of their text, in any view of the pull request. */
    private val edited: Flow<Set<DraftId>> = combine(writing.comments.editors, tasks.editors) { comments, taskEditors ->
        val fromComments = comments.keys.mapNotNull { ((it as? EditorKey.Edit)?.comment as? EntityId.Draft)?.draftId }
        val fromTasks = taskEditors.keys.mapNotNull { ((it as? TaskEditorKey.Edit)?.task as? EntityId.Draft)?.draftId }
        (fromComments + fromTasks).toSet()
    }

    /** The comments as read, all of them unless [cutShort]. */
    private data class ReadComments(val list: List<ReviewComment>, val cutShort: Boolean)

    /** What the drafts are shown against: the comments as read, the drafts being edited, publishing several, and a closed pull request. */
    private data class Surroundings(
        val comments: ReadComments?,
        val edited: Set<DraftId>,
        val publishing: PublishAllState,
        val blocked: String?,
        val mentions: MentionDirectory,
    )

    override val mentions: StateFlow<MentionDirectory> = session.flatMapLatest { it.details }
        .map { state -> state.lastValue?.let { pr -> listOf(pr.author) + pr.reviewers + pr.participants.map { it.user } }.orEmpty() }
        .distinctUntilChanged()
        .map { MentionDirectory.of(it) }
        .stateIn(scope, SharingStarted.Eagerly, MentionDirectory.NONE)

    private val surroundings: Flow<Surroundings> = combine(
        session.flatMapLatest { s -> s.comments.map { state -> (state as? LoadingState.Loaded)?.let { ReadComments(it.value, s.commentsCutShort) } } }.distinctUntilChanged(),
        edited,
        writing.drafts.publishState,
        writing.drafts.blockedReason,
        mentions,
        ::Surroundings,
    )

    override val content: StateFlow<TriageContent> =
        combine(draftsRead, mutableFilter, actions, surroundings) { read, filter, actionStates, around ->
            when (read) {
                Read.Loading -> TriageContent.Loading
                is Read.Failed -> TriageContent.Failed(read.message, read.details)
                is Read.Loaded -> shown(read.drafts, filter, actionStates, around)
            }
        }.stateIn(scope, SharingStarted.Eagerly, TriageContent.Loading)

    private fun shown(all: List<Draft>, filter: TriageFilter, actionStates: Map<DraftId, ActionState>, around: Surroundings): TriageContent.Shown {
        val byId = all.associateBy { it.id }
        val published = around.comments?.list.orEmpty().mapNotNull { (it as? ReviewComment.Published)?.comment }.associateBy { it.id }
        val gone = Publishable.onGoneComments(all, around.comments?.list, around.comments?.cutShort == true)
        val everyItem = all.map { draft -> itemOf(draft, byId, published, gone, around, actionStates[draft.id]) }
        val items = everyItem.filter { filter.accepts(it.draft) }
        val counts = TriageCounts(
            shown = items.size,
            accepted = items.count { it.triage == TriageState.ACCEPTED },
            rejected = items.count { it.triage == TriageState.REJECTED },
            unreviewed = items.count { it.triage == TriageState.UNREVIEWED },
            notPlaceable = items.count { it.notPlaceable != null },
        )
        val (accepted, leftOut) = acceptedOf(all, everyItem, gone)
        return TriageContent.Shown(items, all.size, counts, accepted = accepted, anyByAgent = all.any { it.isByAgent }, leftOut = leftOut)
    }

    /** The accepted drafts of [all] that can be published together now, and how many of the others cannot for each reason. */
    private fun acceptedOf(all: List<Draft>, items: List<TriageItem>, gone: Set<DraftId>): Pair<List<Draft>, Map<LeftOutReason, Int>> {
        val accepted = items.filter { it.triage == TriageState.ACCEPTED }
        val heldBack = accepted.filter { it.beingEdited || it.isUncheckable }.map { it.id }.toSet()
        val going = Publishable.includedOf(all, accepted.map { it.id }.toSet(), heldBack, gone)
        val ids = going.map { it.id }.toSet()
        val leftOut = accepted.filter { it.id !in ids }.groupingBy { item ->
            when {
                item.notPlaceable == NotPlaceableReason.LINES_GONE -> LeftOutReason.LINES_GONE
                item.notPlaceable == NotPlaceableReason.COMMENT_GONE -> LeftOutReason.COMMENT_GONE
                item.isUncheckable -> LeftOutReason.UNCHECKABLE
                item.beingEdited -> LeftOutReason.BEING_EDITED
                else -> LeftOutReason.REPLIES_TO_KEPT
            }
        }.eachCount()
        return going to leftOut
    }

    private fun itemOf(
        draft: Draft,
        byId: Map<DraftId, Draft>,
        published: Map<Long, Comment>,
        gone: Set<DraftId>,
        around: Surroundings,
        action: ActionState?,
    ): TriageItem {
        val notPlaceable = when {
            draft.anchorStatus == AnchorStatus.NEEDS_ATTENTION -> NotPlaceableReason.LINES_GONE
            // Only once the comments are read: until then a comment not found is not known to be gone.
            draft.id in gone -> NotPlaceableReason.COMMENT_GONE
            else -> null
        }
        val publishing = around.publishing
        val batchFailed = (publishing as? PublishAllState.Failed)?.takeIf { it.failed == draft.entityId }
        val condition = when {
            action?.busy == true && action.last == TriageActionKind.PUBLISH -> DraftCondition.BeingPublished
            action?.busy == true -> DraftCondition.Busy(action.last)
            publishing is PublishAllState.Publishing && publishing.current == draft.id -> DraftCondition.BeingPublished
            action?.failure != null -> DraftCondition.Failed(action.last, action.failure.message, action.failure.details)
            batchFailed != null -> DraftCondition.Failed(TriageActionKind.PUBLISH, batchFailed.outcome.after(batchFailed.message), batchFailed.details)
            notPlaceable != null -> DraftCondition.NotPlaceable(notPlaceable)
            else -> DraftCondition.Placed(moved = draft.anchorStatus == AnchorStatus.REMAPPED)
        }
        val isUncheckable = notPlaceable == null && draft.anchor != null && (action?.isUncheckable == true || batchFailed?.isUncheckable == true)
        val beingEdited = draft.id in around.edited
        val parentDraft = (draft.parent as? EntityId.Draft)?.draftId?.let(byId::get)
        // What stands in the way of posting it anywhere.
        val whyNotPost = when {
            around.blocked != null -> around.blocked
            draft.triage == TriageState.REJECTED -> UiReviewBundle.message("triage.publish.rejected")
            draft.needsAcceptance -> UiReviewBundle.message("triage.publish.not.accepted")
            beingEdited -> UiReviewBundle.message("triage.publish.editing")
            // One publishing at a time: not while several are being published.
            publishing is PublishAllState.Publishing -> UiReviewBundle.message("triage.publish.batch.running")
            else -> null
        }
        val whyNowhere = when (notPlaceable) {
            NotPlaceableReason.LINES_GONE -> UiReviewBundle.message("triage.publish.lines.gone", TriageItem.lineCountOf(draft))
            NotPlaceableReason.COMMENT_GONE -> UiReviewBundle.message("triage.publish.comment.gone")
            null -> null
        }
        val whyNotPublish = when {
            around.blocked != null -> around.blocked
            whyNowhere != null -> whyNowhere
            whyNotPost != null -> whyNotPost
            // A parent posted already, though not a task yet, can be replied to.
            parentDraft != null && parentDraft.postedComment == null -> UiReviewBundle.message("triage.publish.parent.first")
            else -> null
        }
        val whyNotMove = whyNotPost.takeIf { notPlaceable != null || isUncheckable }
        val whyNotRetry = when ((condition as? DraftCondition.Failed)?.action) {
            TriageActionKind.PUBLISH -> whyNotPublish
            TriageActionKind.MOVE -> whyNotMove
            else -> null
        }
        val (codeAnchor, codeRevision) = codeOf(draft, parentDraft, published)
        return TriageItem(
            draft, placeOf(draft, parentDraft, published, around.mentions), OutsideText.block(draft.text), condition, beingEdited, whyNotPublish, notPlaceable,
            whyNotMove = whyNotMove,
            codeAnchor = codeAnchor,
            codeRevision = codeRevision,
            isUncheckable = isUncheckable,
            whyNotRetry = whyNotRetry,
        )
    }

    /**
     * The lines [draft]'s code is shown against, and the commit they are on: its own; for a reply or task, those of the
     * thread it is in (a draft's at its commit, a published comment's at the latest source commit).
     */
    private fun codeOf(draft: Draft, parentDraft: Draft?, published: Map<Long, Comment>): Pair<CommentAnchor?, String?> {
        draft.anchor?.let { return it to draft.baseCommit }
        return when (val parent = draft.parent) {
            is EntityId.Comment -> published[parent.commentId]?.let { threadAnchor(it, published) } to null
            is EntityId.Draft -> parentDraft?.anchor?.let { it to parentDraft.baseCommit } ?: (null to null)
            else -> null to null
        }
    }

    private fun placeOf(draft: Draft, parentDraft: Draft?, published: Map<Long, Comment>, mentions: MentionDirectory): DraftPlace {
        draft.anchor?.let { return DraftPlace.Lines(it.path, it.lines, it.side) }
        val parent = draft.parent ?: return DraftPlace.PullRequest
        val (firstLine, isDraft, anchor) = when (parent) {
            is EntityId.Comment -> published[parent.commentId].let { comment ->
                Triple(comment?.takeIf { !it.deleted }?.let { firstLineOfMarkdown(it.content.raw, mentions) }, false, comment?.let { threadAnchor(it, published) })
            }
            is EntityId.Draft -> Triple(parentDraft?.let { firstLineOfMarkdown(it.text, mentions) }, parentDraft != null, parentDraft?.anchor)
            else -> Triple(null, false, null)
        }
        return if (draft.kind == DraftKind.TASK) {
            DraftPlace.OnComment(parent, firstLine, isDraft, anchor?.path, anchor?.lines?.start)
        } else {
            DraftPlace.Reply(parent, firstLine, isDraft, anchor?.path, anchor?.lines?.start)
        }
    }

    /** The anchor of [comment]'s thread: its own, or its root's for a reply that carries none. */
    private fun threadAnchor(comment: Comment, published: Map<Long, Comment>): CommentAnchor? {
        var current = comment
        val seen = HashSet<Long>()
        while (current.anchor == null && seen.add(current.id)) current = current.parentId?.let(published::get) ?: return null
        return current.anchor
    }

    private fun items(): List<TriageItem> = (content.value as? TriageContent.Shown)?.items.orEmpty()

    private fun item(id: DraftId): TriageItem? = items().firstOrNull { it.id == id }

    // ---- stepping through ---------------------------------------------------------------------------------------

    /** The draft asked for and where it was in the list, so the one that takes its place is shown when it goes. */
    private data class Position(val id: DraftId?, val index: Int)

    private val position = MutableStateFlow(Position(null, 0))

    override val current: StateFlow<DraftId?> = combine(content, position) { shown, at -> resolve(shown, at) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private fun resolve(shown: TriageContent, at: Position): DraftId? {
        val items = (shown as? TriageContent.Shown)?.items ?: return null
        if (items.isEmpty()) return null
        if (at.id != null && items.any { it.id == at.id }) return at.id
        return items[at.index.coerceIn(0, items.size - 1)].id
    }

    private fun move(to: Int): Boolean {
        val items = items()
        val target = items.getOrNull(to) ?: return false
        position.value = Position(target.id, to)
        return true
    }

    private fun indexOfCurrent(): Int {
        val id = current.value ?: return -1
        return items().indexOfFirst { it.id == id }
    }

    override fun show(id: DraftId) {
        val index = items().indexOfFirst { it.id == id }
        if (index >= 0) position.value = Position(id, index)
    }

    override fun next(): Boolean {
        val index = indexOfCurrent()
        return index >= 0 && move(index + 1)
    }

    override fun previous(): Boolean {
        val index = indexOfCurrent()
        return index > 0 && move(index - 1)
    }

    /** Shows the draft after [id] when [id] is the one shown and another follows it. */
    private fun stepPast(id: DraftId) {
        if (current.value == id) next()
    }

    // ---- selection ------------------------------------------------------------------------------------------------

    /** The selected drafts as they were shown when selected: the selection is of what the user saw, not of whatever it says later. */
    private val chosen = MutableStateFlow<Map<DraftId, Draft>>(emptyMap())

    override val selected: StateFlow<Set<DraftId>> = combine(chosen, content) { ticked, shown ->
        (shown as? TriageContent.Shown)?.items.orEmpty().filter { it.isSelectable && isAsSelected(it.draft, ticked) }.map { it.id }.toSet()
    }.stateIn(scope, SharingStarted.Eagerly, emptySet())

    private fun isAsSelected(draft: Draft, ticked: Map<DraftId, Draft>): Boolean = ticked[draft.id]?.let(draft::saysSameAs) == true

    private val mutableUnselected = MutableStateFlow(0)
    override val unselectedAsChanged: StateFlow<Int> = mutableUnselected.asStateFlow()

    init {
        // A selected draft that says something else now is no longer selected, and that is told.
        scope.launch {
            combine(draftsRead, chosen) { read, ticked ->
                (read as? Read.Loaded)?.drafts.orEmpty().filter { it.id in ticked && !isAsSelected(it, ticked) }.map { ticked.getValue(it.id) }
            }.collect { stale ->
                if (stale.isEmpty()) return@collect
                chosen.update { ticked -> ticked.filterValues { draft -> stale.none { it === draft } } }
                mutableUnselected.update { it + stale.size }
            }
        }
        // One rejected after it was selected does not come back selected when its mark is cleared.
        scope.launch {
            combine(draftsRead, chosen) { read, ticked ->
                (read as? Read.Loaded)?.drafts.orEmpty().filter { it.id in ticked && it.triage == TriageState.REJECTED }.map { it.id }.toSet()
            }.collect { rejected -> if (rejected.isNotEmpty()) chosen.update { it - rejected } }
        }
    }

    override fun setSelected(shown: Draft, selected: Boolean) = selectAll(listOf(shown), selected)

    override fun selectAll(shown: List<Draft>, selected: Boolean) {
        mutableUnselected.value = 0
        chosen.update { ticked -> if (selected) ticked + shown.filter { it.triage != TriageState.REJECTED }.associateBy { it.id } else ticked - shown.map { it.id }.toSet() }
    }

    // ---- code -------------------------------------------------------------------------------------------------------

    /** What the code shown depends on: the draft's lines and the commit they are on. */
    private data class CodeAsk(val anchor: CommentAnchor, val revision: String?)

    private val codeReads = MutableStateFlow(0)

    override val code: StateFlow<DraftCode> =
        combine(current, content) { id, shown ->
            val item = (shown as? TriageContent.Shown)?.items?.firstOrNull { it.id == id }
            item?.codeAnchor?.let { CodeAsk(it, item.codeRevision) }
        }
            .distinctUntilChanged()
            .combine(codeReads) { ask, _ -> ask }
            .flatMapLatest { ask -> if (ask == null) flowOf<DraftCode>(DraftCode.None) else flow<DraftCode> { emit(DraftCode.Loading); emit(readCode(ask)) } }
            .stateIn(scope, SharingStarted.Eagerly, DraftCode.None)

    override fun readCodeAgain() = codeReads.update { it + 1 }

    private suspend fun readCode(ask: CodeAsk): DraftCode = try {
        when (val read = codeReader.read(session.value, ask.anchor, ask.revision)) {
            is CodeRead.Text -> excerpt(ask.anchor, read.text)
            is CodeRead.Unavailable -> DraftCode.Unavailable(read.reason)
            is CodeRead.Failed -> DraftCode.Failed(read.message, read.details)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        DraftCode.Failed(UiReviewBundle.message("triage.code.failed"), e.javaClass.simpleName)
    }

    // ---- editors ------------------------------------------------------------------------------------------------------

    override val editor: StateFlow<TriageEditor?> =
        combine(current, writing.comments.editors, tasks.editors) { id, comments, taskEditors ->
            val entity = EntityId.Draft(key.pr, id ?: return@combine null)
            comments[EditorKey.Edit(entity, inTriage = true)]?.takeIf { !it.closed.value }?.let { TriageEditor.Comment(it) }
                ?: taskEditors[TaskEditorKey.Edit(entity, inTriage = true)]?.takeIf { !it.closed.value }?.let { TriageEditor.Task(it) }
        }.stateIn(scope, SharingStarted.Eagerly, null)

    override fun edit(id: DraftId): TriageEditor? {
        val item = item(id) ?: return null
        if (blockedReason.value != null || item.condition is DraftCondition.BeingPublished || item.condition is DraftCondition.Busy) return null
        val draft = item.draft
        return when (draft.kind) {
            DraftKind.COMMENT -> TriageEditor.Comment(writing.comments.edit(DraftComment(draft), inTriage = true))
            DraftKind.TASK -> TriageEditor.Task(tasks.edit(taskRowOf(draft), inTriage = true))
        }
    }

    private fun taskRowOf(draft: Draft): TaskRow = tasks.tasks.value.firstOrNull { it.id == draft.entityId }
        ?: TaskRow(draft.entityId, draft.text, resolved = false, author = null, createdAt = draft.createdAt, attachedTo = draft.parent, isDraft = true, byAgent = draft.isByAgent, draft = draft)

    // ---- changes to one draft -------------------------------------------------------------------------------------

    /**
     * Runs [change] on the draft [id] in [scope], once: false, doing nothing, while a change of it runs or when it is not
     * among the drafts. It is given the draft as [shown], when it depends on what was shown. A failure is kept for [retry],
     * as one of the change under way by then ([nowDoing]).
     */
    private fun run(id: DraftId, kind: TriageActionKind, shown: Draft? = null, change: suspend (Draft) -> WriteOutcome): Boolean {
        val draft = item(id)?.draft?.let { shown ?: it } ?: return false
        synchronized(actions) {
            if (actions.value[id]?.busy == true) return false
            // Publishing it finds out again; until then it stays as it was found.
            actions.update { states ->
                val before = states[id]?.takeIf { it.isUncheckable && kind != TriageActionKind.PUBLISH }
                states + (id to ActionState(kind, busy = true, isUncheckable = before != null, found = before?.finding))
            }
        }
        val work: suspend () -> Unit = {
            val outcome = try {
                change(draft)
            } catch (e: CancellationException) {
                actions.update { it - id }
                throw e
            } catch (e: RuntimeException) {
                WriteOutcome.Failed(UiReviewBundle.message("triage.action.unexpected"), e.javaClass.simpleName)
            }
            actions.update { states ->
                when (outcome) {
                    // The user's decision on it changes nothing about its lines: it still says so, and can be checked again,
                    // posted elsewhere or let be.
                    WriteOutcome.Done -> states[id]?.takeIf { it.isUncheckable && it.last in MARKS }
                        ?.let { states + (id to ActionState(TriageActionKind.PUBLISH, busy = false, failure = it.found, isUncheckable = true)) } ?: (states - id)
                    is WriteOutcome.Failed ->
                        states + (id to ActionState(states[id]?.last ?: kind, busy = false, failure = outcome, isUncheckable = states[id]?.isUncheckable == true, found = states[id]?.found))
                }
            }
        }
        // In the shared writing state's scope, so closing this view does not cut a write off halfway.
        if (!writing.drafts.runKept(work)) scope.launch { work() }
        return true
    }

    /** The change running on [id] goes on as [kind]. */
    private fun nowDoing(id: DraftId, kind: TriageActionKind) = actions.update { it + (id to ActionState(kind, busy = true)) }

    private fun refused(): WriteOutcome.Failed = WriteOutcome.Failed(storeNotice.value ?: UiReviewBundle.message("triage.change.refused"))

    /** Whether [item] is being published or changed now, so nothing else is started on it. */
    private fun busy(item: TriageItem): Boolean = item.condition is DraftCondition.BeingPublished || item.condition is DraftCondition.Busy

    private fun mark(shown: Draft, kind: TriageActionKind, state: TriageState): Boolean {
        val item = item(shown.id) ?: return false
        if (busy(item)) return false
        val started = run(shown.id, kind, shown) { draft ->
            val draftStore = store()
            when {
                draftStore.setTriage(draft, state) != null -> WriteOutcome.Done
                draftStore.find(key.account, draft.entityId)?.saysSameAs(draft) == false -> WriteOutcome.Failed(UiReviewBundle.message("triage.change.changed"))
                else -> refused()
            }
        }
        // One that cannot go where it was written for is accepted to be posted elsewhere, which is offered on it.
        val isPostedNext = state == TriageState.ACCEPTED && item.canMoveToPullRequest
        if (started && state != TriageState.UNREVIEWED && !isPostedNext) stepPast(shown.id)
        return started
    }

    override fun accept(shown: Draft): Boolean = mark(shown, TriageActionKind.ACCEPT, TriageState.ACCEPTED)

    override fun reject(shown: Draft): Boolean = mark(shown, TriageActionKind.REJECT, TriageState.REJECTED)

    override fun unmark(shown: Draft): Boolean = mark(shown, TriageActionKind.UNMARK, TriageState.UNREVIEWED)

    override fun discard(id: DraftId): Boolean {
        // Not while its text is being edited: what is open in the editor would be lost.
        val item = item(id) ?: return false
        if (item.beingEdited || busy(item)) return false
        return run(id, TriageActionKind.DISCARD) { draft -> if (store().discard(key.account, draft.entityId)) WriteOutcome.Done else WriteOutcome.Failed(discardRefusal(draft)) }
    }

    /** Why discarding [draft] was refused: being published, other drafts under it, or the general reason. */
    private suspend fun discardRefusal(draft: Draft): String {
        val draftStore = store()
        return UiReviewBundle.message(
            when {
                draftStore.isBeingPublished(key.account, draft.entityId) -> "triage.discard.publishing"
                draftStore.drafts(key).value.any { it.parent == draft.entityId } -> "triage.discard.children"
                else -> "triage.change.refused"
            },
        )
    }

    override fun publish(shown: Draft): Boolean {
        val item = item(shown.id) ?: return false
        if (item.whyNotPublish != null) return false
        return run(shown.id, TriageActionKind.PUBLISH, shown, ::post)
    }

    private suspend fun post(draft: Draft): WriteOutcome {
        val report = publisher().publishShown(key, listOf(draft))
        if (report.elsewhere.isNotEmpty()) onPostedElsewhere()
        // The draft itself says that its lines are gone, and what can be done with it.
        if (draft.entityId in report.lostLines) return WriteOutcome.Done
        if (draft.entityId in report.uncheckable) actions.update { states -> states[draft.id]?.let { states + (draft.id to it.copy(isUncheckable = true)) } ?: states }
        return when (val result = report.drafts.firstOrNull { it.first == draft.entityId }?.second) {
            is BitbucketResult.Success -> WriteOutcome.Done
            is BitbucketResult.Failure -> WriteOutcome.of(result.error).let { it.copy(message = report.failureOf(draft.entityId).after(it.message)) }
            null -> WriteOutcome.Failed(UiReviewBundle.message("triage.action.unexpected"))
        }
    }

    override fun moveToPullRequest(shown: Draft): Boolean {
        val item = item(shown.id) ?: return false
        if (!item.canMoveToPullRequest || item.whyNotMove != null || busy(item)) return false
        return run(shown.id, TriageActionKind.MOVE, shown) { draft ->
            val draftStore = store()
            val moved = draftStore.moveToPullRequest(key.account, draft.entityId, draft)
            if (moved == null) {
                val now = draftStore.find(key.account, draft.entityId)
                when {
                    now?.saysSameAs(draft) == false -> WriteOutcome.Failed(UiReviewBundle.message("triage.move.changed"))
                    now?.needsAcceptance == true -> WriteOutcome.Failed(UiReviewBundle.message("triage.publish.not.accepted"))
                    else -> refused()
                }
            } else {
                nowDoing(draft.id, TriageActionKind.PUBLISH)
                post(moved)
            }
        }
    }

    override fun retry(shown: Draft): Boolean {
        val id = shown.id
        val state = actions.value[id]
        if (state?.failure != null) {
            return when (state.last) {
                TriageActionKind.ACCEPT -> accept(shown)
                TriageActionKind.REJECT -> reject(shown)
                TriageActionKind.UNMARK -> unmark(shown)
                TriageActionKind.DISCARD -> discard(id)
                TriageActionKind.MOVE -> moveToPullRequest(shown)
                TriageActionKind.PUBLISH -> publish(shown)
            }
        }
        val batch = publishState.value as? PublishAllState.Failed
        return batch?.failed?.draftId == id && publish(shown)
    }

    override fun dismiss(id: DraftId) {
        actions.update { states -> states[id]?.takeIf { !it.busy }?.let { states - id } ?: states }
        if ((publishState.value as? PublishAllState.Failed)?.failed?.draftId == id) writing.drafts.dismiss()
    }

    // ---- places ---------------------------------------------------------------------------------------------------------

    override fun jumpTarget(id: DraftId): BitBrainsLink? {
        val item = item(id) ?: return null
        val draft = item.draft
        return when (val place = item.place) {
            is DraftPlace.Lines ->
                BitBrainsLink.FilePosition(key.pr, place.path, place.lines.start.takeIf { item.notPlaceable == null }, place.side)
            // On the whole pull request: there is no place of its own to go to.
            DraftPlace.PullRequest -> null
            is DraftPlace.Reply -> BitBrainsLink.Item(draft.entityId)
            is DraftPlace.OnComment ->
                if (place.path != null && place.line != null && item.notPlaceable == null) {
                    val side = anchorSideOf(place.comment) ?: DiffSide.NEW
                    BitBrainsLink.FilePosition(key.pr, place.path, place.line, side)
                } else {
                    BitBrainsLink.Item(place.comment)
                }
        }
    }

    private fun anchorSideOf(comment: EntityId): DiffSide? = when (comment) {
        is EntityId.Draft -> items().firstOrNull { it.draft.entityId == comment }?.draft?.anchor?.side
        is EntityId.Comment -> session.value.comments.value.lastValue.orEmpty()
            .firstNotNullOfOrNull { (it as? ReviewComment.Published)?.comment?.takeIf { c -> c.id == comment.commentId } }?.anchor?.side
        else -> null
    }

    override fun jump(id: DraftId) {
        val target = jumpTarget(id) ?: return
        scope.launch { navigate(target) }
    }

    override fun textOf(id: DraftId): String? = item(id)?.draft?.text

    // ---- several at once --------------------------------------------------------------------------------------------

    override fun publishSelected(shown: List<Draft>): Boolean {
        val ticked = chosen.value
        return writing.drafts.publishSelected(shown.filter { it.triage != TriageState.REJECTED && isAsSelected(it, ticked) })
    }

    override fun discardSelected(): Boolean = writing.drafts.discardSelected(selected.value)

    override fun discardRejected(shown: List<Draft>): Boolean {
        val now = (draftsRead.value as? Read.Loaded)?.drafts.orEmpty().associateBy { it.id }
        val rejected = shown.filter { draft -> draft.triage == TriageState.REJECTED && now[draft.id]?.let { it.triage == TriageState.REJECTED && it.saysSameAs(draft) } == true }
        return writing.drafts.discardSelected(rejected.mapTo(HashSet()) { it.id })
    }

    override fun publishAccepted(shown: List<Draft>): Boolean =
        writing.drafts.publishSelected(shown.filter { it.triage == TriageState.ACCEPTED })

    override fun resumePublishing(): Boolean = writing.drafts.resumePublishing((draftsRead.value as? Read.Loaded)?.drafts.orEmpty())

    override fun resultShown() = writing.drafts.resultShown()

    override fun dismissResult() {
        mutableUnselected.value = 0
        writing.drafts.resultShown()
        writing.drafts.dismiss()
    }

    companion object {
        /** Lines of code shown before and after a draft's own lines. */
        const val CODE_CONTEXT: Int = 3

        /** The most characters of a comment's first line a place names. */
        const val FIRST_LINE_LENGTH: Int = 80

        /** How many lines are looked at for one with anything to read. */
        private const val LINES_TO_READ = 50

        /** The user's decisions on a draft. */
        private val MARKS = setOf(TriageActionKind.ACCEPT, TriageActionKind.REJECT, TriageActionKind.UNMARK)

        private const val ELLIPSIS = "\u2026"

        /**
         * The lines of [text] around [anchor]'s lines, [CODE_CONTEXT] before and after, each one line of plain text with
         * tabs as four spaces; unavailable when the file is shorter than the draft's lines.
         */
        fun excerpt(anchor: CommentAnchor, text: String): DraftCode {
            val lines = text.split('\n').let { if (text.endsWith('\n')) it.dropLast(1) else it }
            if (anchor.lines.end > lines.size) return DraftCode.Unavailable(UiReviewBundle.message("triage.code.beyond"))
            val first = (anchor.lines.start - CODE_CONTEXT).coerceAtLeast(1)
            val last = (anchor.lines.end + CODE_CONTEXT).coerceAtMost(lines.size)
            val shown = lines.subList(first - 1, last).map { OutsideText.line(it.replace("\t", "    ")) }
            return DraftCode.Shown(anchor.path, anchor.side, first, shown, LineRange(anchor.lines.start, anchor.lines.end))
        }

        /** The first line of [text] that is not blank, as one line of plain text, cut with an ellipsis; null when none. */
        fun firstLine(text: String): String? {
            val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
            return cut(OutsideText.line(line).trim())
        }

        /** The first line of the Markdown [text] with anything to read on it, as [firstLine] but without the Markdown marks. */
        fun firstLineOfMarkdown(text: String, mentions: MentionDirectory = MentionDirectory.NONE): String? =
            text.lineSequence().filter { it.isNotBlank() }.take(LINES_TO_READ)
                .map { OutsideText.line(CommentMarkdown.toPlainText(it.trim(), 2 * FIRST_LINE_LENGTH, mentions)).trim() }
                .firstOrNull { it.isNotEmpty() }?.let(::cut)
                ?: firstLine(text)

        private fun cut(shown: String): String? {
            if (shown.isEmpty()) return null
            if (shown.length <= FIRST_LINE_LENGTH) return shown
            var end = FIRST_LINE_LENGTH - 1
            if (Character.isHighSurrogate(shown[end - 1])) end--
            return shown.substring(0, end).trimEnd() + ELLIPSIS
        }
    }
}

/** A comment draft as the comment writing edits it. */
private class DraftComment(override val draft: Draft) : CommentViewModel {
    override val id: EntityId = draft.entityId
    override val author: User? = null
    override val createdAt: Instant = draft.createdAt
    override val editedAt: Instant? = null
    override val isDeleted: Boolean = false
    override val body: String = draft.text
    override val mentions: MentionDirectory = MentionDirectory.NONE
    override val markers: List<CommentMarker> = listOf(CommentMarker.LocalDraft)
}
