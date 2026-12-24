package org.willcodes.bitbrains.ui.actions

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.ui.review.PublishAllState
import org.willcodes.bitbrains.ui.review.Publishable
import org.willcodes.bitbrains.ui.review.ReviewDrafts
import org.willcodes.bitbrains.ui.text.OutsideText

/** Why a draft is kept back from publishing. */
internal enum class KeptReason {
    REJECTED,

    /** An agent wrote it and the user has not accepted it. */
    NOT_ACCEPTED,
    LINES_TO_CHOOSE,
    BEING_EDITED,
    COMMENT_GONE,
    REPLIES_TO_KEPT,
    ;

    @get:Nls
    val text: String
        get() = when (this) {
            REJECTED -> UiActionsBundle.message("submit.kept.rejected")
            NOT_ACCEPTED -> UiActionsBundle.message("submit.kept.not.accepted")
            LINES_TO_CHOOSE -> UiActionsBundle.message("submit.kept.lines")
            BEING_EDITED -> UiActionsBundle.message("submit.kept.editing")
            COMMENT_GONE -> UiActionsBundle.message("submit.kept.comment.gone")
            REPLIES_TO_KEPT -> UiActionsBundle.message("submit.kept.reply")
        }
}

/**
 * One draft in the submit-review summary, as it is shown: [text] is its first line and then its file, plain text; [kept] says why
 * it stays a draft, and [isPlaceable] is false when the comment it belongs to is gone, whatever else keeps it back.
 */
internal data class SubmitItem(val draft: Draft, val text: String, val kept: KeptReason?, val isPlaceable: Boolean = true) {
    val id: DraftId get() = draft.id
    val kind: DraftKind get() = draft.kind

    /** The item as the summary names it: a comment or a task, by what it will be once published, and whether an agent wrote it. */
    @get:Nls
    val label: String
        get() {
            val isTask = kind == DraftKind.TASK || draft.asTask
            val key = when {
                draft.isByAgent -> if (isTask) "submit.item.task.agent" else "submit.item.comment.agent"
                else -> if (isTask) "submit.item.task" else "submit.item.comment"
            }
            return UiActionsBundle.message(key, text)
        }

    /**
     * The draft as it was written, below its file when it has one, for the tooltip of its shortened line; plain text. A
     * long one is cut, ending in "…", so that the tooltip never covers the dialog.
     */
    val tooltip: String
        get() {
            val whole = listOfNotNull(draft.anchor?.path?.let(OutsideText::line), OutsideText.block(draft.text.trim())).joinToString("\n")
            val lines = whole.lineSequence().take(MAX_TOOLTIP_LINES).joinToString("\n")
            val cut = if (lines.length <= MAX_TOOLTIP) lines else lines.take(MAX_TOOLTIP).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
            return if (cut.length == whole.length) whole else cut.trimEnd() + "\u2026"
        }

    private companion object {
        const val MAX_TOOLTIP = 1_000
        const val MAX_TOOLTIP_LINES = 20
    }
}

/** The verdict a review ends with. */
internal enum class SubmitVerdict(val verdict: ReviewVerdict) {
    COMMENT(ReviewVerdict.NONE),
    APPROVE(ReviewVerdict.APPROVED),
    REQUEST_CHANGES(ReviewVerdict.CHANGES_REQUESTED),
    ;

    /**
     * What submitting with this verdict and [drafts] drafts to send does, as its button is named: "Publish 2 Drafts",
     * "Publish 2 and Approve", or only the verdict when there is none to send.
     */
    @Nls
    fun submitText(drafts: Int): String = when (this) {
        COMMENT -> if (drafts > 0) UiActionsBundle.message("submit.ok.publish", drafts) else UiActionsBundle.message("submit.ok.publish.none")
        APPROVE -> if (drafts > 0) UiActionsBundle.message("submit.ok.publish.approve", drafts) else UiActionsBundle.message("submit.ok.approve")
        REQUEST_CHANGES -> if (drafts > 0) UiActionsBundle.message("submit.ok.publish.request.changes", drafts) else UiActionsBundle.message("submit.ok.request.changes")
    }

    /** The verdict change applied on its own, when the review's verdict was skipped or failed. */
    val action: VerdictAction?
        get() = when (this) {
            COMMENT -> null
            APPROVE -> VerdictAction.APPROVE
            REQUEST_CHANGES -> VerdictAction.REQUEST_CHANGES
        }

    /** That this verdict is not applied while drafts kept back for the reasons [inTheWay] should go before it, and what to do about them. */
    @Nls
    fun leftOutText(inTheWay: List<KeptReason>): String {
        // A reply to a draft kept back goes once that one does.
        val lines = inTheWay.count { it == KeptReason.LINES_TO_CHOOSE }
        val edits = inTheWay.count { it == KeptReason.BEING_EDITED }
        val wayOut = when {
            lines > 0 && edits > 0 -> UiActionsBundle.message("submit.way.out.both")
            edits > 0 -> UiActionsBundle.message("submit.way.out.editing", edits)
            lines > 0 -> UiActionsBundle.message("submit.way.out.lines", lines)
            else -> UiActionsBundle.message("submit.way.out.other")
        }
        return UiActionsBundle.message("submit.verdict.left.out", text, wayOut)
    }

    @get:Nls
    val text: String
        get() = when (this) {
            COMMENT -> UiActionsBundle.message("submit.verdict.comment")
            APPROVE -> UiActionsBundle.message("submit.verdict.approve")
            REQUEST_CHANGES -> UiActionsBundle.message("submit.verdict.request.changes")
        }
}

/** Where submitting the review stands, worded for display (plain text). */
internal sealed interface SubmitOutcome {
    data object Idle : SubmitOutcome

    data class Publishing(val done: Int, val total: Int) : SubmitOutcome

    /**
     * Every draft that could be was published, and the verdict (if any) applied. [changed] of the [kept] were held back
     * because they changed after they were shown; [linesNews] is what only publishing told of the lines of others, or null.
     */
    data class Done(val published: Int, val kept: Int, val changed: Int = 0, @Nls val linesNews: String? = null) : SubmitOutcome

    /**
     * The drafts went out, but the verdict was not applied because drafts that should go first are still there; [changed]
     * of them changed after they were shown; [linesNews] as for [Done]. With [wasLeftOut] the verdict was not asked for at
     * all, as the user had been told before.
     */
    data class VerdictSkipped(val published: Int, val kept: Int, val changed: Int = 0, @Nls val linesNews: String? = null, val wasLeftOut: Boolean = false) : SubmitOutcome

    /** Every draft was published, the verdict failed with [message]. */
    data class VerdictFailed(val published: Int, @Nls val message: String, val details: String?) : SubmitOutcome

    /**
     * Publishing stopped after [published] drafts, null when that is not known; [text] says so, with why and what is known
     * of the draft it stopped at. The rest stay drafts, submitting again resumes.
     */
    data class Failed(val published: Int?, @Nls val text: String, val details: String?) : SubmitOutcome
}

/**
 * Submitting a review without Swing: what will be published and what is kept back and why, the verdict to end with,
 * and the outcome. Publishing goes through [drafts] in one go with the verdict; when the verdict was skipped or failed
 * it can be applied alone through [actions]. [changes] emits when something else than the drafts themselves changes what
 * is kept back: a draft editor opening, closing or changing, or the pull request's comments, which drafts may reply to.
 */
internal class SubmitReviewViewModel(
    scope: CoroutineScope,
    private val drafts: ReviewDrafts,
    private val actions: ReviewActions,
    changes: Flow<Unit> = emptyFlow(),
) {
    private val chosen = MutableStateFlow(SubmitVerdict.COMMENT)
    val verdict: StateFlow<SubmitVerdict> = chosen.asStateFlow()

    val items: StateFlow<List<SubmitItem>> = combine(drafts.drafts, changes.onStart { emit(Unit) }) { list, _ -> itemsOf(list, drafts.heldBack(), drafts.unplaceable()) }
        .stateIn(scope, SharingStarted.Eagerly, itemsOf(drafts.drafts.value, drafts.heldBack(), drafts.unplaceable()))

    /** Whether this summary started the publishing shown (or it was running when the summary opened). */
    private val mine = MutableStateFlow(drafts.publishState.value is PublishAllState.Publishing)

    /** Whether the last submit left the chosen verdict out, see [leavesVerdictOut]. */
    private val leftOut = MutableStateFlow(false)

    /** The outcome of publishing started here; an earlier result is not this review's. */
    val outcome: StateFlow<SubmitOutcome> = combine(drafts.publishState, mine, leftOut) { state, ours, isLeftOut -> if (ours) outcomeOf(state, isLeftOut) else SubmitOutcome.Idle }
        .stateIn(scope, SharingStarted.Eagerly, if (mine.value) outcomeOf(drafts.publishState.value) else SubmitOutcome.Idle)

    /** The verdict the last submit asked for. */
    private val submitted = MutableStateFlow<SubmitVerdict?>(null)

    /**
     * The verdict that can be applied alone: the one the last submit asked for, when it was skipped or failed; null
     * otherwise (and for comment only).
     */
    val verdictToApplyAlone: StateFlow<SubmitVerdict?> = combine(outcome, submitted, ::applicable)
        .stateIn(scope, SharingStarted.Eagerly, applicable(outcome.value, submitted.value))

    /** Why the review cannot be submitted now, plain text, or null. */
    val blocked: StateFlow<String?> = drafts.blockedReason

    fun choose(verdict: SubmitVerdict) {
        chosen.value = verdict
    }

    /** Whether submitting [shown] leaves the chosen verdict out, because drafts kept back should go before it. */
    fun leavesVerdictOut(shown: List<SubmitItem>): Boolean = chosen.value != SubmitVerdict.COMMENT && !allowsVerdict(shown)

    /**
     * Publishes the drafts of [shown] (the summary as the user saw it) that can be, each only while it is what was shown,
     * then the verdict; false, doing nothing, while publishing runs or when blocked. A verdict the user was told is left
     * out ([leavesVerdictOut]) is not asked for, whatever becomes of the drafts meanwhile; it can be applied alone after.
     */
    fun submit(shown: List<SubmitItem>): Boolean {
        val verdict = chosen.value
        val isLeftOut = leavesVerdictOut(shown)
        val before = leftOut.value
        // Known before publishing can end, so its end is never taken for that of a review with nothing left to say.
        if (isLeftOut) leftOut.value = true
        val started = drafts.publishAll(shown.map { it.draft }, if (isLeftOut) ReviewVerdict.NONE else verdict.verdict)
        leftOut.value = if (started) isLeftOut else before
        if (started) {
            submitted.value = verdict
            mine.value = true
        }
        return started
    }

    /** True when the verdict of the last submit can be applied alone. */
    val canApplyVerdictAlone: Boolean
        get() = applicable(outcome.value, submitted.value) != null

    /** Applies the verdict the last submit asked for on its own, leaving the kept drafts as they are. */
    fun applyVerdictAlone(): Boolean {
        val action = applicable(outcome.value, submitted.value)?.action ?: return false
        val started = actions.run(drafts.key, ReviewActionRequest.Verdict(action))
        if (started) drafts.dismiss()
        return started
    }

    /** The outcome was shown; clears it. */
    fun dismiss() {
        drafts.resultShown()
        drafts.dismiss()
    }

    private fun applicable(outcome: SubmitOutcome, submitted: SubmitVerdict?): SubmitVerdict? =
        submitted?.takeIf { it.action != null && (outcome is SubmitOutcome.VerdictSkipped || outcome is SubmitOutcome.VerdictFailed) }

    companion object {
        /** Every draft, with why it is kept back when it is. */
        fun itemsOf(all: List<Draft>, heldBack: Set<DraftId>, unplaceable: Set<DraftId> = emptySet()): List<SubmitItem> {
            val included = Publishable.included(all, heldBack, unplaceable).map { it.id }.toSet()
            return all.map { draft ->
                val kept = when {
                    draft.id in included -> null
                    draft.triage == TriageState.REJECTED -> KeptReason.REJECTED
                    draft.awaitsAcceptance -> KeptReason.NOT_ACCEPTED
                    draft.anchorStatus == AnchorStatus.NEEDS_ATTENTION -> KeptReason.LINES_TO_CHOOSE
                    draft.id in unplaceable -> KeptReason.COMMENT_GONE
                    draft.id in heldBack -> KeptReason.BEING_EDITED
                    else -> KeptReason.REPLIES_TO_KEPT
                }
                SubmitItem(draft, describe(draft), kept, isPlaceable = draft.id !in unplaceable)
            }
        }

        /** Whether a verdict is applied after what [items] says is sent, by the rule publishing itself follows for the drafts then left. */
        fun allowsVerdict(items: List<SubmitItem>): Boolean =
            Publishable.allowsVerdict(items.filter { it.kept != null }.map { it.draft }, items.filter { !it.isPlaceable }.map { it.id }.toSet())

        /** Why each of [items] that stands in the way of a verdict is kept back: none exactly when [allowsVerdict]. */
        fun inTheWayOfVerdict(items: List<SubmitItem>): List<KeptReason> {
            val kept = items.filter { it.kept != null }.associateBy { it.id }
            fun isPassedOver(item: SubmitItem) = allowsVerdict(listOf(item))
            // A reply to a draft that is passed over is passed over with it.
            fun isInTheWay(item: SubmitItem): Boolean {
                val seen = HashSet<DraftId>()
                return generateSequence(item) { (it.draft.parent as? EntityId.Draft)?.draftId?.let(kept::get) }.takeWhile { seen.add(it.id) }.none(::isPassedOver)
            }
            return kept.values.filter(::isInTheWay).mapNotNull { it.kept }
        }

        private fun describe(draft: Draft): String {
            val line = OutsideText.line(draft.text.trim().lineSequence().firstOrNull().orEmpty())
            val path = draft.anchor?.path?.let(OutsideText::line)
            return if (path == null) line else UiActionsBundle.message("submit.item.on.file", line, path)
        }

        /** What [state] is for the user, who chose a verdict that was not asked for when [leftOut]. */
        fun outcomeOf(state: PublishAllState, leftOut: Boolean = false): SubmitOutcome = when (state) {
            PublishAllState.Idle -> SubmitOutcome.Idle
            is PublishAllState.Publishing -> SubmitOutcome.Publishing(state.done, state.total)
            is PublishAllState.Finished -> {
                val news = state.linesText().takeIf { state.hasNewsOfLines }
                if (state.verdictSkipped || leftOut) SubmitOutcome.VerdictSkipped(state.published, state.kept, state.changed, news, wasLeftOut = leftOut)
                else SubmitOutcome.Done(state.published, state.kept, state.changed, news)
            }
            is PublishAllState.Failed ->
                if (state.verdictFailed) SubmitOutcome.VerdictFailed(state.published ?: 0, state.message, state.details)
                else SubmitOutcome.Failed(state.published, state.text(), state.details)
        }
    }
}
