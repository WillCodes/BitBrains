package org.willcodes.bitbrains.ui.actions

import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.model.MergeStrategy

/** The merge checks as the dialog shows them: the latest read (kept while reading again), and the error of a failed read. */
internal data class MergeChecksState(val view: MergeChecksView?, val loading: Boolean, @Nls val error: String?)

/** Where the merge stands in the dialog. */
internal sealed interface MergeProgress {
    data object Idle : MergeProgress

    /** Sent; Bitbucket is merging, which can take a while. */
    data object Merging : MergeProgress

    /** The merge failed but may still have happened; the pull request is being read again. */
    data object Verifying : MergeProgress

    data object Merged : MergeProgress

    /** [failure] says why; with [ActionFailure.outcomeUnknown] the merge may still complete. */
    data class Failed(val failure: ActionFailure) : MergeProgress
}

/**
 * The merge dialog without Swing: the strategies the target branch allows (its default chosen first), the commit
 * message (pre-filled the way Bitbucket words it, editable), whether to close the source branch (the pull request's
 * own choice first), and the merge checks with what blocks.
 *
 * A message the user did not change is not sent, so Bitbucket writes its own; one the user changed is sent as typed.
 * Where Bitbucket's wording is not known ([prefillsMessage] false) the message starts empty, and an empty one is not sent.
 * Strategies that make no merge commit take no message. Merging runs through [ReviewActions], so it goes on when the
 * dialog closes: [stopWaiting] ends the dialog's wait, never the merge, and the outcome is then reported apart.
 */
internal interface MergeViewModel {
    /** The dialog's subject, `#12 title` with the title as one line of plain text. */
    @get:Nls
    val subject: StateFlow<String>

    /** Source and target branch names, outside text made one line each. */
    val branches: StateFlow<Pair<String, String>?>

    val strategies: StateFlow<List<MergeStrategy>>

    /** True when Bitbucket did not say which strategies the target branch allows, so every strategy is offered. */
    val strategiesUnknown: StateFlow<Boolean>

    val strategy: StateFlow<MergeStrategy>

    val message: StateFlow<String>

    /** Whether the message starts as Bitbucket would word it, rather than empty. */
    val prefillsMessage: Boolean get() = true

    /** False for strategies that make no merge commit, which take no message. */
    val messageUsed: StateFlow<Boolean>

    /**
     * True while the message is the pre-filled one, or empty where none is pre-filled: it is then not sent, and Bitbucket writes its own (which may be
     * worded differently); the dialog says so.
     */
    val messageLeftToBitbucket: StateFlow<Boolean>

    val closeSourceBranch: StateFlow<Boolean>

    val checks: StateFlow<MergeChecksState>

    /** Why merging cannot be asked for now (plain text), or null when it can. */
    val blocked: StateFlow<String?>

    val progress: StateFlow<MergeProgress>

    fun selectStrategy(strategy: MergeStrategy)

    fun setMessage(text: String)

    fun setCloseSourceBranch(close: Boolean)

    /** True while the pull request or its checks, as last read, keep it from being merged: reading them again may change that. */
    val refreshOffered: StateFlow<Boolean>

    /** Reads the pull request and its checks again, bypassing the response cache. */
    fun refreshChecks()

    /** Merges once; false, sending nothing, while blocked or while an action of the pull request runs. */
    fun merge(): Boolean

    /** The dialog stops waiting for a running merge; its outcome is reported as a notification. */
    fun stopWaiting()

    /** True when the last merge or decline may have happened and the pull request must be read again before merging. */
    val needsReadAgain: StateFlow<Boolean>

    /** Reads the pull request again after a merge whose result is not known; false when there is none. */
    fun readAgain(): Boolean

    companion object {
        /** Bitbucket's name for [strategy], for display. */
        @Nls
        fun strategyText(strategy: MergeStrategy): String = when (strategy) {
            MergeStrategy.MERGE_COMMIT -> UiActionsBundle.message("strategy.merge.commit")
            MergeStrategy.SQUASH -> UiActionsBundle.message("strategy.squash")
            MergeStrategy.FAST_FORWARD -> UiActionsBundle.message("strategy.fast.forward")
            MergeStrategy.SQUASH_FAST_FORWARD -> UiActionsBundle.message("strategy.squash.fast.forward")
            MergeStrategy.REBASE_FAST_FORWARD -> UiActionsBundle.message("strategy.rebase.fast.forward")
            MergeStrategy.REBASE_MERGE -> UiActionsBundle.message("strategy.rebase.merge")
            MergeStrategy.FAST_FORWARD_OR_MERGE -> UiActionsBundle.message("strategy.fast.forward.or.merge")
        }

        /** True when [strategy] writes a commit whose message can be chosen. */
        fun takesMessage(strategy: MergeStrategy): Boolean = org.willcodes.bitbrains.core.data.MergeRules.takesMessage(strategy)
    }
}
