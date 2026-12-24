package org.willcodes.bitbrains.ui.actions

import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.MergeBlocker
import org.willcodes.bitbrains.core.data.MergeReadiness
import org.willcodes.bitbrains.core.data.MergeRules
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState

/** Whether a pull request can be merged as far as it and its checks go: decided here for the button and the dialog alike. */
internal object MergeDecision {
    /**
     * Why [pr] cannot be merged, given the read of its merge checks ([checks]), as plain text; null when it can. The
     * server's own checks decide, and where the plugin's own rules count
     * ([ServerCapabilities.ownMergeRules]) those come before them. While the checks are first read
     * it waits for them; when that read failed the server is left to decide.
     */
    @Nls
    fun blockedReason(pr: PullRequest, checks: LoadingState<MergeReadiness>, capabilities: ServerCapabilities): String? {
        if (pr.state != PullRequestState.OPEN) return UiActionsBundle.message("merge.blocked.closed")
        val readiness = checks.lastValue?.let { counted(it, capabilities) }
        if (readiness == null && checks !is LoadingState.Failed) return UiActionsBundle.message("merge.blocked.checks.loading")
        return when (val blocker = if (capabilities.ownMergeRules) MergeRules.blocker(pr, readiness) else MergeRules.serverBlocker(pr, readiness)) {
            null -> null
            MergeBlocker.NotOpen -> UiActionsBundle.message("merge.blocked.closed")
            MergeBlocker.ChangesRequested -> UiActionsBundle.message("merge.blocked.changes.requested")
            MergeBlocker.NotApproved -> UiActionsBundle.message("merge.blocked.not.approved")
            MergeBlocker.NoPermission -> UiActionsBundle.message("check.permission.failed")
            is MergeBlocker.CheckFails -> {
                val key = if (blocker.check.status.decided) "merge.blocked.check" else "merge.blocked.check.undecided"
                UiActionsBundle.message(key, MergeChecksView.checkText(blocker.check))
            }
        }
    }

    /**
     * What the plugin's own rules hold the merge of [pr] back for, as plain text: requested changes or a missing approval;
     * null when nothing does, and where only the server's checks decide.
     */
    @Nls
    fun ownRuleBroken(pr: PullRequest, capabilities: ServerCapabilities): String? =
        // Without any check of the server's, only the plugin's own rules are left to hold the merge back.
        if (capabilities.ownMergeRules) blockedReason(pr, LoadingState.Loaded(MergeReadiness(emptyList(), emptyList())), capabilities) else null

    /** [readiness] as the decision and the checks' lines read it: conflicting files count where only the server's checks decide. */
    fun counted(readiness: MergeReadiness, capabilities: ServerCapabilities): MergeReadiness =
        if (capabilities.ownMergeRules) readiness else MergeRules.withConflictsCounted(readiness)
}

/**
 * The details view's Merge button: whether it is [shown] (only on an open pull request), whether it is [enabled], and
 * when it is not, [reason], plain text saying why. [warnings] are what speaks against a merge that can still be made.
 */
internal data class MergeAvailability(
    val shown: Boolean,
    val enabled: Boolean,
    @Nls val reason: String?,
    val warnings: List<@Nls String> = emptyList(),
) {
    companion object {
        /** No button: the pull request is not known or not open. */
        val HIDDEN: MergeAvailability = MergeAvailability(shown = false, enabled = false, reason = null)

        /**
         * The button for [pr] given the read of its merge checks ([checks]) and the actions running on it ([actions]).
         * It is enabled only when no other action is running on it and [MergeDecision] finds nothing in the way;
         * otherwise it says what is. A merge or decline whose result is not known leaves it enabled: the merge dialog
         * offers to read the pull request again. The warnings, from [statuses], [openTasks] and [draftTasks] as in
         * [MergeChecksView.of], come with an enabled button only.
         */
        fun of(
            pr: PullRequest?,
            checks: LoadingState<MergeReadiness>,
            actions: ActionRunState,
            capabilities: ServerCapabilities,
            statuses: List<BuildStatus>? = null,
            openTasks: Int? = null,
            draftTasks: Int = 0,
        ): MergeAvailability {
            if (pr == null || pr.state != PullRequestState.OPEN) return HIDDEN
            actions.running?.let { return off(UiActionsBundle.message("merge.blocked.running", it.text)) }
            if (actions.verifying) return off(UiActionsBundle.message("merge.verifying"))
            MergeDecision.blockedReason(pr, checks, capabilities)?.let { return off(it) }
            val view = MergeChecksView.of(pr, checks.lastValue ?: MergeReadiness(emptyList(), emptyList()), statuses, openTasks, capabilities = capabilities, draftTasks = draftTasks)
            // Where the plugin's own rules decide, the button says only what blocks it.
            val warnings = if (capabilities.ownMergeRules) emptyList() else view.warnings.map { it.text }
            return MergeAvailability(shown = true, enabled = true, reason = null, warnings = warnings)
        }

        private fun off(@Nls reason: String) = MergeAvailability(shown = true, enabled = false, reason = reason)
    }
}
