package org.willcodes.bitbrains.ui.review.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.drafts.PublishBatch
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.ui.comment.SessionAccess
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftPublisher
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.drafts.SetAsideDraftFile
import org.willcodes.bitbrains.core.drafts.SetAsideRestoreResult
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.ui.review.DiscardAllState
import org.willcodes.bitbrains.ui.review.PublishAllState
import org.willcodes.bitbrains.ui.review.Publishable
import org.willcodes.bitbrains.ui.review.ReviewDrafts
import org.willcodes.bitbrains.ui.review.SetAsideActionState
import org.willcodes.bitbrains.ui.review.UiReviewBundle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * [ReviewDrafts] of the pull request [key], reading its state through [access] (the session its views show now); runs
 * in [scope], which outlives any one view. [store] and [publisher] are looked up when used; [beingEdited] gives the
 * drafts open in an editor with changed text, which publishing all leaves as they are.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ReviewDraftsImpl(
    private val scope: CoroutineScope,
    override val key: ReviewKey,
    private val access: SessionAccess,
    private val store: () -> DraftStore,
    private val publisher: () -> DraftPublisher,
    private val beingEdited: () -> Set<DraftId> = { emptySet() },
    private val opened: () -> Set<DraftId> = { emptySet() },
) : ReviewDrafts {
    override fun heldBack(): Set<DraftId> = beingEdited()

    override fun unplaceable(): Set<DraftId> = unplaceableOf(drafts.value)

    private fun unplaceableOf(all: List<Draft>): Set<DraftId> = access.session.value.let { Publishable.onGoneComments(all, it.comments.value.lastValue, it.commentsCutShort) }

    override val drafts: StateFlow<List<Draft>> =
        flow { emit(store().drafts(key)) }
            .flatMapLatest { it }
            .map { list -> list.sortedWith(compareBy<Draft> { it.createdAt }.thenBy { it.id.value }) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val blockedReason: StateFlow<String?> =
        access.session.flatMapLatest { it.details }.map { state ->
            when (state.lastValue?.state) {
                null, PullRequestState.OPEN -> null
                PullRequestState.MERGED -> UiReviewBundle.message("review.blocked.merged")
                PullRequestState.DECLINED -> UiReviewBundle.message("review.blocked.declined")
                PullRequestState.SUPERSEDED -> UiReviewBundle.message("review.blocked.superseded")
            }
        }.stateIn(scope, SharingStarted.Eagerly, null)

    private val mutablePublish = MutableStateFlow<PublishAllState>(PublishAllState.Idle)
    override val publishState: StateFlow<PublishAllState> = mutablePublish.asStateFlow()

    private val mutableDiscard = MutableStateFlow<DiscardAllState>(DiscardAllState.Idle)
    override val discardState: StateFlow<DiscardAllState> = mutableDiscard.asStateFlow()

    // Publishing all and discarding all exclude each other and themselves: a second click while one runs does nothing.
    // It ends together with its result being shown, so whoever sees that result can start the next one at once.
    private val runLock = Any()
    private var running = false

    /** Starts the only run there is, [showing] that it runs; false, and nothing, while another is running. */
    private fun startRun(showing: () -> Unit): Boolean = synchronized(runLock) {
        if (running) return false
        running = true
        begin()
        showing()
        true
    }

    private fun endRun(showing: () -> Unit) = synchronized(runLock) {
        running = false
        showing()
    }

    // Work started here and not ended yet, counted from the click; and whether the last result of publishing all is unseen.
    private val working = AtomicInteger()

    @Volatile
    private var unseen = false
    private val keeps = MutableStateFlow(false)
    override val keepsState: StateFlow<Boolean> = keeps.asStateFlow()

    private fun updateKeeps() {
        keeps.value = working.get() > 0 || unseen
    }

    private fun begin() {
        working.incrementAndGet()
        updateKeeps()
    }

    private fun end() {
        working.decrementAndGet()
        updateKeeps()
    }

    private fun setUnseen(value: Boolean) {
        unseen = value
        updateKeeps()
    }

    override fun resultShown() = setUnseen(false)

    override fun publishAll(shown: List<Draft>, verdict: ReviewVerdict): Boolean = startPublishing(shown.toList(), verdict, everything = true)

    override fun publishSelected(shown: List<Draft>): Boolean = shown.isNotEmpty() && startPublishing(shown.toList(), ReviewVerdict.NONE, everything = false)

    /**
     * Publishes the publishable drafts of [shown], then [verdict]; an agent's that was not accepted is left out. With
     * [everything], they are all the drafts shown; otherwise ones the user chose, which resuming takes again.
     */
    private fun startPublishing(shown: List<Draft>, verdict: ReviewVerdict, everything: Boolean): Boolean {
        val selection = shown.takeIf { !everything }
        if (blockedReason.value != null) return false
        val started = startRun {
            setUnseen(false)
            mutablePublish.value = PublishAllState.Publishing(0, 0)
        }
        if (!started) return false
        fun unexpected(details: String?) = PublishAllState.Failed(null, null, UiReviewBundle.message("review.publish.unexpected"), details, selection = selection)
        scope.launch {
            // Whatever ends the run, also an error nobody expects, the next one can start and this one is not shown as going on.
            var result: PublishAllState? = unexpected(null)
            try {
                result = publishEach(shown, verdict, everything)
            } catch (e: CancellationException) {
                result = null
                throw e
            } catch (e: RuntimeException) {
                result = unexpected(e.javaClass.simpleName)
            } finally {
                endRun {
                    result?.let {
                        setUnseen(true)
                        mutablePublish.value = it
                    }
                }
                end()
            }
        }
        return true
    }

    private suspend fun publishEach(shown: List<Draft>, verdict: ReviewVerdict, everything: Boolean): PublishAllState {
        val selection = shown.takeIf { !everything }
        val asShown = shown.associateBy { it.id }
        val draftStore = store()
        val all = draftStore.drafts(key).value
        val unplaceable = unplaceableOf(all)
        // By what was shown, not by what they are now: accepting is a decision on what the user saw.
        val notAccepted = all.mapNotNull { asShown[it.id] }.filter { it.awaitsAcceptance }.map { it.id }.toSet()
        val queue = Publishable.orderOf(all, asShown.keys, beingEdited() + notAccepted, unplaceable)
        val keptBefore = all.count { it.id in asShown } - queue.size
        val lostBefore = all.count { it.id in asShown && it.anchorStatus == AnchorStatus.NEEDS_ATTENTION && it.triage != TriageState.REJECTED && it.id !in notAccepted }
        // Held back when their turn came: changed since they were shown, not to be placed now, or replying to one that is held back.
        val heldBack = HashSet<DraftId>()
        val batch = PublishBatch()
        var changed = 0
        var refusedAcceptance = 0
        var lostLines = 0
        var behind = 0
        var unlisted = 0
        var elsewhere = 0
        var done = 0
        mutablePublish.value = PublishAllState.Publishing(0, queue.size)
        for (draft in queue) {
            if ((draft.parent as? EntityId.Draft)?.draftId in heldBack) {
                heldBack += draft.id
                continue
            }
            mutablePublish.value = PublishAllState.Publishing(done + heldBack.size, queue.size, draft.id)
            val report = publisher().publishShown(key, listOf(asShown.getValue(draft.id)), batch)
            val isHeldBack = when (draft.entityId) {
                in report.changed -> true.also { changed++ }
                in report.notAccepted -> true.also { refusedAcceptance++ }
                in report.lostLines -> true.also { lostLines++ }
                in report.behind -> true.also { behind++ }
                in report.parentUnlisted -> true.also { unlisted++ }
                // Counted among those kept.
                in report.parentGone -> true
                else -> false
            }
            if (isHeldBack) {
                heldBack += draft.id
                continue
            }
            if (draft.entityId in report.elsewhere) elsewhere++
            when (val result = report.drafts.firstOrNull { it.first == draft.entityId }?.second) {
                is BitbucketResult.Success -> done++
                is BitbucketResult.Failure ->
                    return PublishAllState.Failed(
                        done, draft.entityId, ErrorText.message(result.error), ErrorText.details(result.error), selection = selection, elsewhere = elsewhere,
                        isUncheckable = draft.entityId in report.uncheckable, outcome = report.failureOf(draft.entityId),
                    )
                null -> return PublishAllState.Failed(null, draft.entityId, UiReviewBundle.message("review.publish.unexpected"), selection = selection, elsewhere = elsewhere)
            }
            mutablePublish.value = PublishAllState.Publishing(done + heldBack.size, queue.size)
        }
        val finished = PublishAllState.Finished(
            done, keptBefore + heldBack.size, changed = changed, notAccepted = notAccepted.size + refusedAcceptance,
            lostLines = lostBefore + lostLines, lostMeanwhile = lostLines, behind = behind, elsewhere = elsewhere, unlisted = unlisted,
        )
        if (verdict == ReviewVerdict.NONE) return finished
        // Read again: a draft added meanwhile, or one left out, must be published before a verdict.
        val remaining = draftStore.drafts(key).value
        if (heldBack.isNotEmpty() || !Publishable.allowsVerdict(remaining, unplaceableOf(remaining))) return finished.copy(verdictSkipped = true)
        val report = publisher().publish(key, emptyList(), verdict)
        val result = report.verdict
        return when {
            report.verdictNotAttempted -> finished.copy(verdictSkipped = true)
            result is BitbucketResult.Failure ->
                PublishAllState.Failed(done, null, ErrorText.message(result.error), ErrorText.details(result.error), verdictFailed = true, elsewhere = elsewhere)
            else -> finished
        }
    }

    override fun runKept(work: suspend () -> Unit): Boolean {
        if (!scope.isActive) return false
        begin()
        // Started even if the scope is cancelled meanwhile, so the count always goes back down.
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                work()
            } finally {
                end()
            }
        }
        return true
    }

    override fun discardAll(): Boolean = startDiscarding(null)

    override fun discardSelected(ids: Set<DraftId>): Boolean = ids.isNotEmpty() && startDiscarding(ids.toSet())

    /** Discards every draft ([selection] null) or those of [selection]. */
    private fun startDiscarding(selection: Set<DraftId>?): Boolean {
        if (!startRun { mutableDiscard.value = DiscardAllState.Discarding }) return false
        fun unexpected() = DiscardAllState.Incomplete(drafts.value.size, UiReviewBundle.message("review.discard.unexpected"))
        scope.launch {
            var result: DiscardAllState? = null
            var isCancelled = false
            try {
                result = discardEach(selection)
            } catch (e: CancellationException) {
                isCancelled = true
                throw e
            } catch (e: RuntimeException) {
                result = unexpected()
            } finally {
                endRun { if (!isCancelled) mutableDiscard.value = result ?: unexpected() }
                end()
            }
        }
        return true
    }

    private suspend fun discardEach(selection: Set<DraftId>?): DiscardAllState {
        val draftStore = store()
        // Replies first, so no draft is refused for having a reply that is still there.
        val all = draftStore.drafts(key).value
        // A selection leaves out drafts open in an editor, which would be left on a draft that is gone.
        val held = if (selection == null) emptySet() else opened() + beingEdited()
        val chosen = if (selection == null) all else all.filter { it.id in selection }
        var kept = chosen.count { it.id in held }
        for (draft in chosen.filter { it.id !in held }.sortedByDescending { depth(it, all) }) {
            if (!draftStore.discard(key.account, draft.entityId)) kept++
        }
        return if (kept == 0) DiscardAllState.Idle else DiscardAllState.Incomplete(kept, UiReviewBundle.message("review.discard.incomplete", kept))
    }

    /** How many drafts [draft] is below through replies to drafts; replies are discarded before what they reply to. */
    private fun depth(draft: Draft, all: List<Draft>): Int {
        var depth = 0
        var current: Draft? = draft
        val seen = HashSet<Any>()
        while (current != null && seen.add(current.id)) {
            val parent = (current.parent as? EntityId.Draft)?.draftId ?: break
            current = all.firstOrNull { it.id == parent }
            depth++
        }
        return depth
    }

    override fun dismiss() {
        setUnseen(false)
        mutablePublish.update { if (it is PublishAllState.Publishing) it else PublishAllState.Idle }
        mutableDiscard.update { if (it is DiscardAllState.Discarding) it else DiscardAllState.Idle }
    }

    override val setAside: StateFlow<List<SetAsideDraftFile>> =
        flow { emit(store().setAside) }
            .flatMapLatest { it }
            .map { files -> files.filter { it.key == key } }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val setAsideStates = ConcurrentHashMap<SetAsideDraftFile, MutableStateFlow<SetAsideActionState>>()

    override fun setAsideState(file: SetAsideDraftFile): StateFlow<SetAsideActionState> = stateOf(file).asStateFlow()

    private fun stateOf(file: SetAsideDraftFile) = setAsideStates.getOrPut(file) { MutableStateFlow(SetAsideActionState()) }

    override fun restore(file: SetAsideDraftFile) = runOn(file) {
        when (val result = store().restoreSetAside(file)) {
            is SetAsideRestoreResult.Restored -> SetAsideActionState(
                message = when {
                    result.left > 0 -> UiReviewBundle.message("review.set.aside.restored.partly", result.restored, result.left)
                    result.fileKept -> UiReviewBundle.message("review.set.aside.restored.unsaved", result.restored)
                    else -> UiReviewBundle.message("review.set.aside.restored", result.restored)
                },
            )
            is SetAsideRestoreResult.Refused -> SetAsideActionState(message = result.reason, failed = true)
        }
    }

    override fun discard(file: SetAsideDraftFile) = runOn(file) {
        if (store().discardSetAside(file)) {
            SetAsideActionState()
        } else {
            SetAsideActionState(message = UiReviewBundle.message("review.set.aside.discard.failed"), failed = true)
        }
    }

    private fun runOn(file: SetAsideDraftFile, action: suspend () -> SetAsideActionState) {
        val state = stateOf(file)
        synchronized(state) {
            if (state.value.busy) return
            state.value = SetAsideActionState(busy = true)
        }
        begin()
        scope.launch {
            try {
                state.value = try {
                    action()
                } catch (e: CancellationException) {
                    state.value = SetAsideActionState()
                    throw e
                } catch (e: RuntimeException) {
                    SetAsideActionState(message = UiReviewBundle.message("review.set.aside.unexpected"), failed = true)
                }
            } finally {
                end()
            }
        }
    }
}
