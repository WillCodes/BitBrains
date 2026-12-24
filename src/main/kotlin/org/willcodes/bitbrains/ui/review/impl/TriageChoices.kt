package org.willcodes.bitbrains.ui.review.impl

import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.ui.review.TriageItem

/** What can come next for a draft being triaged. */
internal enum class TriageChoice { EDIT, REJECT, ACCEPT, PUBLISH }

/**
 * The buttons a draft's state calls for: those [shown], in their order, and the [main] one among them, the usual next
 * step; null while there is none. This decides what is offered, not what is allowed: that is for the view model.
 */
internal data class TriageChoices(val shown: List<TriageChoice>, val main: TriageChoice?) {
    companion object {
        /**
         * The choices for [item], the same whoever wrote it. Accepting is the usual step, except for the user's own draft
         * that cannot go where it was written for: it can be posted elsewhere without, as an agent's cannot.
         */
        fun of(item: TriageItem): TriageChoices = of(item.triage, isAcceptUsual = item.notPlaceable == null || item.isByAgent, canPublish = item.whyNotPublish == null)

        /**
         * A draft not marked yet is rejected or accepted, an accepted one published, and a rejected one accepted after all,
         * which is not the usual step. Without [isAcceptUsual] or [canPublish] there is none for a draft not marked, or accepted.
         */
        fun of(mark: TriageState, isAcceptUsual: Boolean, canPublish: Boolean): TriageChoices = when (mark) {
            TriageState.UNREVIEWED -> TriageChoices(listOf(TriageChoice.EDIT, TriageChoice.REJECT, TriageChoice.ACCEPT), TriageChoice.ACCEPT.takeIf { isAcceptUsual })
            TriageState.ACCEPTED -> TriageChoices(listOf(TriageChoice.EDIT, TriageChoice.PUBLISH), TriageChoice.PUBLISH.takeIf { canPublish })
            TriageState.REJECTED -> TriageChoices(listOf(TriageChoice.EDIT, TriageChoice.ACCEPT), null)
        }
    }
}
