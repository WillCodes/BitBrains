package org.willcodes.bitbrains.ui.review.impl

import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.ui.review.DiscardAllState
import org.willcodes.bitbrains.ui.review.DraftCondition
import org.willcodes.bitbrains.ui.review.DraftPlace
import org.willcodes.bitbrains.ui.review.LeftOutReason
import org.willcodes.bitbrains.ui.review.NotPlaceableReason
import org.willcodes.bitbrains.ui.review.PublishAllState
import org.willcodes.bitbrains.ui.review.TriageActionKind
import org.willcodes.bitbrains.ui.review.TriageCounts
import org.willcodes.bitbrains.ui.review.TriageItem
import org.willcodes.bitbrains.ui.review.UiReviewBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import java.awt.event.KeyEvent

/** How the triage view words drafts, places and states: plain text, with text from outside kept to one line. */
internal object TriageTexts {
    /** Between two facts on one line. */
    const val SEPARATOR: String = " \u00B7 "

    /** The start of the draft's text as it reads, without Markdown marks, for its row in the list. A task's text is no Markdown. */
    @Nls
    fun title(item: TriageItem): String =
        (if (item.kind == DraftKind.TASK) DraftTriageViewModelImpl.firstLine(item.text) else DraftTriageViewModelImpl.firstLineOfMarkdown(item.text))
            ?: kindAndAuthor(item)

    /** In a word or two, where the draft goes and, when that was an agent, who wrote it, for its row in the list. */
    @Nls
    fun shortPlace(item: TriageItem): String {
        val kind = kindOf(item)
        val place = when (val place = item.place) {
            DraftPlace.PullRequest -> if (kind == KIND_COMMENT) UiReviewBundle.message("triage.short.general") else UiReviewBundle.message("$kind.general")
            is DraftPlace.Lines -> {
                val at = fileAt(place.path, place.lines.start, place.lines.end)
                if (kind == KIND_COMMENT) at else UiReviewBundle.message("triage.short.kind.on", UiReviewBundle.message(kind), at)
            }
            is DraftPlace.Reply -> threadAt(kind, place.path, place.line)
            is DraftPlace.OnComment -> threadAt(kind, place.path, place.line)
        }
        return if (item.isByAgent) author(item) + SEPARATOR + place else place
    }

    private fun threadAt(kind: String, path: String?, line: Int?): String =
        if (path == null || line == null) UiReviewBundle.message(kind) else UiReviewBundle.message("triage.short.kind.on", UiReviewBundle.message(kind), fileAt(path, line, line))

    private fun fileAt(path: String, from: Int, to: Int): String =
        fileName(path) + ":" + if (from == to) "$from" else "$from\u2013$to"

    fun fileName(path: String): String = OutsideText.line(path).substringAfterLast('/')

    /** What is wrong with the draft, in a word or two; null when nothing is. */
    @Nls
    fun problem(item: TriageItem): String? = when {
        item.condition is DraftCondition.Failed -> UiReviewBundle.message("triage.short.failed")
        item.notPlaceable == NotPlaceableReason.LINES_GONE -> UiReviewBundle.message("triage.short.lines.gone", item.lineCount)
        item.notPlaceable == NotPlaceableReason.COMMENT_GONE -> UiReviewBundle.message("triage.short.comment.gone")
        else -> null
    }

    /** All a row says, for when it is cut off. */
    fun rowTooltip(item: TriageItem): List<String> =
        listOfNotNull(title(item), listOfNotNull(mark(item.triage), kindAndAuthor(item), place(item.place)).joinToString(SEPARATOR), condition(item)?.first)

    private const val KIND_COMMENT = "triage.kind.comment"

    private fun kindOf(item: TriageItem): String = when {
        item.kind == DraftKind.TASK || item.draft.asTask -> "triage.kind.task"
        item.place is DraftPlace.Reply -> "triage.kind.reply"
        else -> KIND_COMMENT
    }

    @Nls
    private fun author(item: TriageItem): String = when (val by = item.draft.author) {
        DraftAuthor.User -> UiReviewBundle.message("triage.author.you")
        is DraftAuthor.Agent -> by.clientName?.let(OutsideText::line)?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { UiReviewBundle.message("triage.author.agent.named", it) }
            ?: UiReviewBundle.message("triage.author.agent")
    }

    /** What the draft is and who wrote it, such as "Reply by an agent (Helper)". */
    @Nls
    fun kindAndAuthor(item: TriageItem): String = UiReviewBundle.message("triage.kind.by", UiReviewBundle.message(kindOf(item)), author(item))

    /** The lines of a file the draft is on, by the file's name alone. */
    @Nls
    fun fileAndLines(place: DraftPlace.Lines): String = place(place.copy(path = fileName(place.path)))

    /** Where the draft goes, such as "src/App.kt, lines 4-6" or "Reply to "Why not a map?"". */
    @Nls
    fun place(place: DraftPlace): String = when (place) {
        DraftPlace.PullRequest -> UiReviewBundle.message("triage.place.pull.request")
        is DraftPlace.Lines -> {
            val path = OutsideText.line(place.path)
            val lines = if (place.lines.isSingleLine) {
                UiReviewBundle.message("triage.place.line", path, place.lines.start)
            } else {
                UiReviewBundle.message("triage.place.lines", path, place.lines.start, place.lines.end)
            }
            if (place.side == DiffSide.OLD) UiReviewBundle.message("triage.place.old.side", lines) else lines
        }
        is DraftPlace.Reply -> under("triage.place.reply", place.firstLine, place.isDraft)
        is DraftPlace.OnComment -> under("triage.place.task", place.firstLine, place.isDraft)
    }

    private fun under(prefix: String, firstLine: String?, isDraft: Boolean): String = when {
        firstLine == null -> UiReviewBundle.message("$prefix.unknown")
        isDraft -> UiReviewBundle.message("$prefix.draft", firstLine)
        else -> UiReviewBundle.message(prefix, firstLine)
    }

    /** The triage mark, or null for a draft not marked yet. */
    @Nls
    fun mark(state: TriageState): String? = when (state) {
        TriageState.UNREVIEWED -> null
        TriageState.ACCEPTED -> UiReviewBundle.message("triage.mark.accepted")
        TriageState.REJECTED -> UiReviewBundle.message("triage.mark.rejected")
    }

    /** Where the draft stands, and whether that is a problem the user should see; null while it is simply placed. */
    fun condition(item: TriageItem): Pair<String, Boolean>? = when (val condition = item.condition) {
        is DraftCondition.Placed -> if (item.draft.postedComment != null) UiReviewBundle.message("triage.state.posted") to true else if (condition.moved) UiReviewBundle.message("triage.state.moved") to false else null
        is DraftCondition.NotPlaceable -> notPlaceable(condition.reason, item.lineCount) to true
        DraftCondition.BeingPublished -> UiReviewBundle.message("triage.state.publishing") to false
        is DraftCondition.Busy -> busy(condition.action) to false
        is DraftCondition.Failed -> UiReviewBundle.message("triage.state.failed", failed(condition.action), condition.message) to true
    }

    @Nls
    fun notPlaceable(reason: NotPlaceableReason, lineCount: Int): String = when (reason) {
        NotPlaceableReason.LINES_GONE -> UiReviewBundle.message("triage.state.lines.gone", lineCount)
        NotPlaceableReason.COMMENT_GONE -> UiReviewBundle.message("triage.state.comment.gone")
    }

    private fun busy(action: TriageActionKind): String = UiReviewBundle.message(
        when (action) {
            TriageActionKind.PUBLISH -> "triage.state.publishing"
            TriageActionKind.DISCARD -> "triage.state.discarding"
            TriageActionKind.MOVE -> "triage.state.moving"
            TriageActionKind.ACCEPT, TriageActionKind.REJECT, TriageActionKind.UNMARK -> "triage.state.marking"
        },
    )

    private fun failed(action: TriageActionKind): String = UiReviewBundle.message(
        when (action) {
            TriageActionKind.PUBLISH -> "triage.failed.publish"
            TriageActionKind.DISCARD -> "triage.failed.discard"
            TriageActionKind.MOVE -> "triage.failed.move"
            TriageActionKind.ACCEPT, TriageActionKind.REJECT, TriageActionKind.UNMARK -> "triage.failed.mark"
        },
    )

    /** The single keys that do something now, those [offered], and what. */
    @Nls
    fun keys(offered: (keyCode: Int) -> Boolean): String {
        val keys = KEYS.filterKeys(offered).values
        return UiReviewBundle.message("triage.keys", keys.joinToString(", ") { UiReviewBundle.message("triage.keys.$it") })
    }

    private val KEYS = linkedMapOf(
        KeyEvent.VK_A to "accept",
        KeyEvent.VK_R to "reject",
        KeyEvent.VK_U to "unmark",
        KeyEvent.VK_E to "edit",
        KeyEvent.VK_P to "publish",
        KeyEvent.VK_DELETE to "discard",
        KeyEvent.VK_SPACE to "select",
        KeyEvent.VK_ENTER to "jump",
        KeyEvent.VK_J to "step",
    )

    /** The counts line, such as "5 drafts: 2 accepted, 1 rejected, 2 not reviewed". */
    @Nls
    fun counts(counts: TriageCounts): String {
        val main = UiReviewBundle.message("triage.counts", counts.shown, counts.accepted, counts.rejected, counts.unreviewed)
        return if (counts.notPlaceable == 0) main else UiReviewBundle.message("triage.counts.not.placeable", main, counts.notPlaceable)
    }

    /**
     * What to know about publishing the accepted drafts, [canGo] of which can go now: how many others are left out and why
     * ([leftOut]), or that none is accepted; null when all of them go.
     */
    @Nls
    fun acceptedNote(canGo: Int, leftOut: Map<LeftOutReason, Int>): String? = when {
        leftOut.isNotEmpty() -> UiReviewBundle.message(
            "triage.publish.accepted.left.out",
            leftOut.values.sum(),
            LeftOutReason.entries.mapNotNull { reason -> leftOut[reason]?.let { UiReviewBundle.message(keyOf(reason), it) } }.joinToString(", "),
        )
        canGo == 0 -> UiReviewBundle.message("triage.publish.accepted.none")
        else -> null
    }

    private fun keyOf(reason: LeftOutReason): String = when (reason) {
        LeftOutReason.LINES_GONE -> "triage.left.out.lines.gone"
        LeftOutReason.COMMENT_GONE -> "triage.left.out.comment.gone"
        LeftOutReason.UNCHECKABLE -> "triage.left.out.uncheckable"
        LeftOutReason.BEING_EDITED -> "triage.left.out.edited"
        LeftOutReason.REPLIES_TO_KEPT -> "triage.left.out.replies"
    }

    /** What publishing or discarding several says now, whether it reports a problem, and details for a tooltip. */
    fun batch(publishing: PublishAllState, discarding: DiscardAllState, unselected: Int): Triple<String, Boolean, String?> {
        val (message, error, details) = batch(publishing, discarding)
        if (unselected == 0) return Triple(message, error, details)
        return Triple(listOf(message, UiReviewBundle.message("triage.unselected.changed", unselected)).filter { it.isNotEmpty() }.joinToString(". "), error, details)
    }

    private fun batch(publishing: PublishAllState, discarding: DiscardAllState): Triple<String, Boolean, String?> = when (publishing) {
        is PublishAllState.Publishing -> Triple(UiReviewBundle.message("review.publish.progress", publishing.done + 1, publishing.total.coerceAtLeast(1)), false, null)
        is PublishAllState.Failed -> Triple(
            publishing.text(),
            true,
            publishing.details,
        )
        is PublishAllState.Finished -> Triple(
            publishing.text("triage.publish.done.kept"),
            false,
            null,
        )
        PublishAllState.Idle -> when (discarding) {
            DiscardAllState.Discarding -> Triple(UiReviewBundle.message("review.discarding"), false, null)
            is DiscardAllState.Incomplete -> Triple(discarding.message, true, null)
            DiscardAllState.Idle -> Triple("", false, null)
        }
    }
}
