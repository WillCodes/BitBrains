package org.willcodes.bitbrains.ui.actions.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.MergeReadiness
import org.willcodes.bitbrains.core.data.MergeRules
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.ui.actions.ActionRunState
import org.willcodes.bitbrains.ui.actions.MergeChecksState
import org.willcodes.bitbrains.ui.actions.MergeChecksView
import org.willcodes.bitbrains.ui.actions.MergeDecision
import org.willcodes.bitbrains.ui.actions.MergeProgress
import org.willcodes.bitbrains.ui.actions.MergeViewModel
import org.willcodes.bitbrains.ui.actions.ReviewActionRequest
import org.willcodes.bitbrains.ui.actions.ReviewActions
import org.willcodes.bitbrains.ui.actions.UiActionsBundle
import org.willcodes.bitbrains.ui.tasks.TaskCounts
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.core.data.ErrorText

/** [MergeViewModel] over [session]'s details, merge readiness, builds and commits; merging goes through [actions]. */
internal class MergeViewModelImpl(
    private val scope: CoroutineScope,
    private val session: PullRequestSession,
    private val actions: ReviewActions,
    private val showsBuilds: Boolean = true,
    override val prefillsMessage: Boolean = true,
) : MergeViewModel {
    /** What the pull request's server offers, which says whose rules decide about a merge. */
    private val capabilities get() = session.capabilities

    private val key get() = session.key

    private val pullRequest: StateFlow<PullRequest?> =
        session.details.map { it.lastValue }.stateIn(scope, SharingStarted.Eagerly, session.details.value.lastValue)

    override val subject: StateFlow<String> = pullRequest.map(::subjectOf).stateIn(scope, SharingStarted.Eagerly, subjectOf(pullRequest.value))

    override val branches: StateFlow<Pair<String, String>?> = pullRequest.map(::branchesOf).stateIn(scope, SharingStarted.Eagerly, branchesOf(pullRequest.value))

    override val strategies: StateFlow<List<MergeStrategy>> =
        pullRequest.map(::strategiesOf).stateIn(scope, SharingStarted.Eagerly, strategiesOf(pullRequest.value))

    override val strategiesUnknown: StateFlow<Boolean> =
        pullRequest.map { it != null && it.mergeStrategies.isEmpty() }.stateIn(scope, SharingStarted.Eagerly, pullRequest.value?.mergeStrategies?.isEmpty() == true)

    private val chosenStrategy = MutableStateFlow<MergeStrategy?>(null)
    private val currentStrategy = MutableStateFlow(strategyOf(pullRequest.value, null))
    override val strategy: StateFlow<MergeStrategy> = currentStrategy.asStateFlow()

    // Set with the strategy, so it never lags behind the strategy and message shown.
    private val usesMessage = MutableStateFlow(MergeViewModel.takesMessage(currentStrategy.value))
    override val messageUsed: StateFlow<Boolean> = usesMessage.asStateFlow()

    /** The message to send: the one the user typed, unless it is blank where a blank one leaves it to Bitbucket. */
    private fun ownMessage(): String? = typedMessage.value?.takeIf { prefillsMessage || it.isNotBlank() }

    /** The message the user typed, or null while they have not changed the pre-filled one. */
    private val typedMessage = MutableStateFlow<String?>(null)

    private fun commits(): List<Commit> = session.changes.value.lastValue?.commits.orEmpty()

    private fun prefilled(): String = if (!prefillsMessage) "" else session.details.value.lastValue?.let { defaultMessage(it, currentStrategy.value, commits()) }.orEmpty()

    private val currentMessage = MutableStateFlow(prefilled())

    private val leftToBitbucket = MutableStateFlow(MergeViewModel.takesMessage(currentStrategy.value))
    override val messageLeftToBitbucket: StateFlow<Boolean> = leftToBitbucket.asStateFlow()
    override val message: StateFlow<String> = currentMessage.asStateFlow()

    private val chosenClose = MutableStateFlow<Boolean?>(null)
    private val currentClose = MutableStateFlow(pullRequest.value?.closeSourceBranch ?: false)
    override val closeSourceBranch: StateFlow<Boolean> = currentClose.asStateFlow()

    /** Brings the strategy, message and close choice up to date with the pull request and the user's choices. */
    // Runs on the caller's thread and on the pull request's updates; one at a time, so a late run cannot write back an older choice.
    @Synchronized
    private fun recompute() {
        val pr = session.details.value.lastValue
        currentStrategy.value = strategyOf(pr, chosenStrategy.value)
        usesMessage.value = MergeViewModel.takesMessage(currentStrategy.value)
        currentMessage.value = typedMessage.value ?: prefilled()
        leftToBitbucket.value = ownMessage() == null && MergeViewModel.takesMessage(currentStrategy.value)
        currentClose.value = chosenClose.value ?: pr?.closeSourceBranch ?: false
    }

    override val checks: StateFlow<MergeChecksState> = combine(session.details, session.mergeReadiness, session.statuses, TaskCounts.openTaskCount(session), TaskCounts.draftTaskCount(session)) { details, readiness, statuses, openTasks, draftTasks ->
        checksOf(details.lastValue, readiness, shownBuilds(statuses), openTasks, draftTasks)
    }.stateIn(scope, SharingStarted.Eagerly, checksOf(session.details.value.lastValue, session.mergeReadiness.value, shownBuilds(session.statuses.value), draftTasks = TaskCounts.draftTaskCountNow(session)))

    /** The builds the checks show; null, showing no line for them, where the server shows none. */
    private fun shownBuilds(statuses: LoadingState<List<BuildStatus>>): List<BuildStatus>? = statuses.lastValue.takeIf { showsBuilds }

    /** Whether this dialog asked for the merge (or one was running when it opened), so the actions' state is its progress. */
    private val mine = MutableStateFlow(actions.state(key).value.let { it.agent == null && (it.running is ReviewActionRequest.Merge || (it.unclear && it.failure?.request is ReviewActionRequest.Merge)) })

    override val progress: StateFlow<MergeProgress> = combine(actions.state(key), mine, ::progressOf)
        .stateIn(scope, SharingStarted.Eagerly, progressOf(actions.state(key).value, mine.value))

    /** Set once the server took this dialog's merge without carrying it out yet: it is not sent again from here. */
    @Volatile
    private var accepted = false

    private fun blockedNow(pr: PullRequest?, checks: LoadingState<MergeReadiness>, state: ActionRunState, mine: Boolean): String? {
        if (mine && state.failure?.let { it.accepted && it.request is ReviewActionRequest.Merge } == true) accepted = true
        return blockedOf(pr, checks, state) ?: UiActionsBundle.message("merge.blocked.accepted").takeIf { accepted }
    }

    override val blocked: StateFlow<String?> = combine(pullRequest, session.mergeReadiness, actions.state(key), mine, ::blockedNow)
        .stateIn(scope, SharingStarted.Eagerly, blockedNow(pullRequest.value, session.mergeReadiness.value, actions.state(key).value, mine.value))

    // After a failed read the checks offer to retry it.
    private fun refreshOffered(pr: PullRequest?, checks: LoadingState<MergeReadiness>, state: ActionRunState): Boolean =
        pr != null && pr.state == PullRequestState.OPEN && !state.busy && !state.unclear &&
            checks.lastValue != null && checks !is LoadingState.Failed && MergeDecision.blockedReason(pr, checks, capabilities) != null

    override val refreshOffered: StateFlow<Boolean> = combine(pullRequest, session.mergeReadiness, actions.state(key), ::refreshOffered)
        .stateIn(scope, SharingStarted.Eagerly, refreshOffered(pullRequest.value, session.mergeReadiness.value, actions.state(key).value))

    init {
        session.load(setOfNotNull(SessionPart.DETAILS, SessionPart.MERGE_READINESS, SessionPart.STATUSES.takeIf { showsBuilds }, SessionPart.CHANGES))
        scope.launch { combine(session.details, session.changes) { _, _ -> }.collect { recompute() } }
    }

    override fun selectStrategy(strategy: MergeStrategy) {
        if (strategy !in strategiesOf(session.details.value.lastValue)) return
        chosenStrategy.value = strategy
        recompute()
    }

    override fun setMessage(text: String) {
        if (text == currentMessage.value) return
        typedMessage.value = text
        recompute()
    }

    override fun setCloseSourceBranch(close: Boolean) {
        chosenClose.value = close
        recompute()
    }

    override fun refreshChecks() {
        scope.launch { session.refresh(setOfNotNull(SessionPart.DETAILS, SessionPart.MERGE_READINESS, SessionPart.STATUSES.takeIf { showsBuilds }), bypassCache = true) }
    }

    override fun merge(): Boolean {
        if (blockedNow(session.details.value.lastValue, session.mergeReadiness.value, actions.state(key).value, mine.value) != null) return false
        val chosen = strategy.value
        val text = ownMessage()?.takeIf { MergeViewModel.takesMessage(chosen) }
        val started = actions.run(key, ReviewActionRequest.Merge(chosen, text, closeSourceBranch.value))
        if (started) mine.value = true
        return started
    }

    override fun stopWaiting() = actions.notifyWhenDone(key)

    override val needsReadAgain: StateFlow<Boolean> = actions.state(key).map { !it.busy && it.unclear }
        .stateIn(scope, SharingStarted.Eagerly, actions.state(key).value.let { !it.busy && it.unclear })

    override fun readAgain(): Boolean {
        val failure = actions.state(key).value.failure ?: return false
        if (!failure.needsReadAgain) return false
        mine.value = true
        return actions.retry(key)
    }

    private fun checksOf(
        pr: PullRequest?,
        readiness: LoadingState<MergeReadiness>,
        statuses: List<BuildStatus>?,
        openTasks: Int? = null,
        draftTasks: Int = 0,
    ): MergeChecksState {
        // Checks that could not be read leave the plugin's own warnings to show beside the error.
        val read = readiness.lastValue ?: MergeReadiness(emptyList(), emptyList()).takeIf { readiness is LoadingState.Failed && !capabilities.ownMergeRules }
        val view = if (pr != null && read != null) MergeChecksView.of(pr, read, statuses, openTasks, capabilities = capabilities, draftTasks = draftTasks) else null
        val error = (readiness as? LoadingState.Failed)?.error?.let(ErrorText::message)
        return MergeChecksState(view, loading = readiness is LoadingState.Loading, error = error)
    }

    private fun blockedOf(pr: PullRequest?, checks: LoadingState<MergeReadiness>, state: ActionRunState): String? = when {
        pr == null -> UiActionsBundle.message("merge.blocked.loading")
        pr.state != PullRequestState.OPEN -> UiActionsBundle.message("merge.blocked.closed")
        state.verifying -> UiActionsBundle.message("merge.verifying")
        state.running != null && state.agent != null -> UiActionsBundle.message("merge.blocked.running.agent", state.running.text, state.agent)
        state.running != null -> UiActionsBundle.message("merge.blocked.running", state.running.text)
        state.unclear -> UiActionsBundle.message("merge.blocked.unclear")
        else -> MergeDecision.blockedReason(pr, checks, capabilities)
    }

    companion object {
        fun subjectOf(pr: PullRequest?): String =
            pr?.let { UiActionsBundle.message("subject", it.id.number, OutsideText.line(it.title)) }.orEmpty()

        private fun branchesOf(pr: PullRequest?): Pair<String, String>? = pr?.let { OutsideText.line(it.source.branch) to OutsideText.line(it.destination.branch) }

        /** The strategies the target branch allows; every known one when Bitbucket did not say. */
        fun strategiesOf(pr: PullRequest?): List<MergeStrategy> = MergeRules.strategiesOf(pr)

        /** The user's choice, else the target branch's default, else a merge commit when allowed, else the first allowed. */
        fun strategyOf(pr: PullRequest?, chosen: MergeStrategy?): MergeStrategy = MergeRules.strategyOf(pr, chosen)

        /**
         * The commit message as Bitbucket words its own: "Merged in <source> (pull request #N)", the title, for a
         * squash the commits' first lines, and an "Approved-by" line per approver. Outside text is kept as typed in
         * Bitbucket (the message is plain text in a text field), only made safe for display.
         */
        fun defaultMessage(pr: PullRequest, strategy: MergeStrategy, commits: List<Commit>): String {
            if (!MergeViewModel.takesMessage(strategy)) return ""
            val lines = mutableListOf("Merged in ${OutsideText.line(pr.source.branch)} (pull request #${pr.id.number})", "", OutsideText.line(pr.title))
            if (strategy == MergeStrategy.SQUASH || strategy == MergeStrategy.SQUASH_FAST_FORWARD) {
                val summaries = commits.reversed().map { OutsideText.line(it.message.substringBefore('\n').trim()) }.filter { it.isNotEmpty() }
                if (summaries.isNotEmpty()) {
                    lines += ""
                    summaries.forEach { lines += "* $it" }
                }
            }
            val approvers = pr.participants.filter { it.verdict == ReviewVerdict.APPROVED }.map { OutsideText.line(it.user.displayName) }
            if (approvers.isNotEmpty()) {
                lines += ""
                approvers.forEach { lines += "Approved-by: $it" }
            }
            return lines.joinToString("\n")
        }

        private fun progressOf(state: ActionRunState, mine: Boolean): MergeProgress = when {
            !mine -> MergeProgress.Idle
            state.verifying -> MergeProgress.Verifying
            state.running is ReviewActionRequest.Merge -> MergeProgress.Merging
            state.done is ReviewActionRequest.Merge -> MergeProgress.Merged
            state.failure?.request is ReviewActionRequest.Merge -> MergeProgress.Failed(checkNotNull(state.failure))
            else -> MergeProgress.Idle
        }
    }
}
