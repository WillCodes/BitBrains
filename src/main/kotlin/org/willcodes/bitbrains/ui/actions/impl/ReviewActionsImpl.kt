package org.willcodes.bitbrains.ui.actions.impl

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.ide.progress.withBackgroundProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.ActionHolder
import org.willcodes.bitbrains.core.data.AgentActionEnd
import org.willcodes.bitbrains.core.data.AgentOutcome
import org.willcodes.bitbrains.core.data.ClosingOutcome
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.MERGE_OUTCOME_UNKNOWN_STATUS
import org.willcodes.bitbrains.core.data.PullRequestActionKind
import org.willcodes.bitbrains.core.data.PullRequestActionRunner
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.isAcceptedMerge
import org.willcodes.bitbrains.core.data.settleClosing
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.localstate.valueOrNull
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.LoggedFailure
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.actions.ActionFailure
import org.willcodes.bitbrains.ui.actions.ActionRunState
import org.willcodes.bitbrains.ui.actions.FailureNext
import org.willcodes.bitbrains.ui.actions.ReviewActionRequest
import org.willcodes.bitbrains.ui.actions.ReviewActions
import org.willcodes.bitbrains.ui.actions.UiActionsBundle
import org.willcodes.bitbrains.ui.actions.VerdictAction
import org.willcodes.bitbrains.ui.list.PullRequestListUi
import org.willcodes.bitbrains.ui.list.RefreshTrigger
import java.util.concurrent.ConcurrentHashMap

private val LOG = Logger.getInstance("bitbrains.ui.actions")

/** Where the outcome of an action is reported when no view shows it. */
internal interface ActionOutcomeReporter {
    /** [request] on [key]'s pull request finished. */
    fun done(key: ReviewKey, request: ReviewActionRequest)

    /** [failure] on [key]'s pull request; [retry] sends it again. */
    fun failed(key: ReviewKey, failure: ActionFailure, retry: () -> Unit)

    /**
     * The merge of [key]'s pull request went through, but its source branch is still there, for [reason]. Stands in
     * for [done].
     */
    fun sourceBranchKept(key: ReviewKey, reason: BitbucketError) {}
}

/**
 * [ReviewActions] in [scope]. [sessions] is looked up when used; [progress] runs an action under a progress indicator
 * titled with its text, which cannot cancel it (a merge that was sent cannot be called back); [closed] runs after a
 * merge, a decline or a reopening went through (the list refreshes); [changed] is given a pull request as it is after it
 * became a draft or ready (its row in the list changes, in its place). [runner], when there is one, is the pull
 * request's action slot shared with agents: it is held while an action of the views is busy or unclear, and an agent's
 * action shows as running.
 */
internal class ReviewActionsCore(
    private val scope: CoroutineScope,
    private val sessions: () -> PullRequestSessions,
    private val reporter: ActionOutcomeReporter,
    private val progress: suspend (String, suspend () -> BitbucketResult<*>) -> BitbucketResult<*> = { _, body -> body() },
    private val closed: suspend (ReviewKey) -> Unit = {},
    private val changed: suspend (ReviewKey, PullRequest) -> Unit = { _, _ -> },
    private val runner: () -> PullRequestActionRunner? = { null },
) : ReviewActions {
    /** The state of every pull request with something running or to show; idle ones are left out. */
    private val states = MutableStateFlow<Map<ReviewKey, ActionRunState>>(emptyMap())

    /** The keys whose running action reports its outcome as a notification. */
    private val reporting: MutableSet<ReviewKey> = ConcurrentHashMap.newKeySet()

    override fun state(key: ReviewKey): StateFlow<ActionRunState> = runner()?.let { SharedKeyStateFlow(states, it.running, it.ended, key) } ?: KeyStateFlow(states, key)

    /** How many pull requests have something running or to show. */
    val tracked: Int get() = states.value.size

    private fun current(key: ReviewKey): ActionRunState = states.value[key] ?: IDLE

    /** Sets [key]'s state; an idle state is removed. */
    private fun set(key: ReviewKey, state: ActionRunState) {
        states.update { if (state.idle) it - key else it + (key to state) }
        if (!state.unclear) release(key)
        if (state.accepting) runner()?.finish(key, USER)
    }

    /** Changes [key]'s state with [change] when [allowed] holds for the current one; false otherwise. */
    private fun change(key: ReviewKey, allowed: (ActionRunState) -> Boolean, change: (ActionRunState) -> ActionRunState): Boolean {
        while (true) {
            val all = states.value
            val now = all[key] ?: IDLE
            if (!allowed(now)) return false
            val next = change(now)
            if (states.compareAndSet(all, if (next.idle) all - key else all + (key to next))) {
                if (!next.unclear) release(key)
                if (next.accepting) runner()?.finish(key, USER)
                return true
            }
        }
    }

    override fun run(key: ReviewKey, request: ReviewActionRequest, notifyOutcome: Boolean): Boolean {
        // One action at a time per pull request: a second click while one runs, or while a failed merge or decline
        // is not yet known not to have happened, sends nothing.
        val slot = runner()
        if (slot != null && !slot.tryStart(key, USER.copy(action = kindOf(request)))) return false
        if (!change(key, { it.accepting }) { ActionRunState(running = request) }) {
            if (current(key).accepting) slot?.finish(key, USER)
            return false
        }
        if (notifyOutcome) reporting += key else reporting -= key
        scope.launch {
            var kept: BitbucketError? = null
            val result = try {
                progress(UiActionsBundle.message("progress.action", request.text, key.pr.number)) {
                    sessions().withSession(key) { session -> perform(session, request).also { kept = keptBranch(session, request) } }
                }
            } catch (e: CancellationException) {
                set(key, IDLE)
                throw e
            } catch (e: RuntimeException) {
                LOG.warn("A pull request action failed unexpectedly", LoggedFailure(e))
                BitbucketResult.failure(BitbucketError.Unexpected())
            }
            finish(key, request, result, kept)
        }
        return true
    }

    private suspend fun finish(key: ReviewKey, request: ReviewActionRequest, result: BitbucketResult<*>, kept: BitbucketError?) {
        val closes = request is ReviewActionRequest.Merge || request is ReviewActionRequest.Decline
        when (result) {
            is BitbucketResult.Success -> {
                val pullRequest = result.value as? PullRequest
                if (request is ReviewActionRequest.SetDraft && pullRequest != null) safely { changed(key, pullRequest) }
                succeeded(key, request, closes || request == ReviewActionRequest.Reopen, kept)
            }
            is BitbucketResult.Failure -> {
                val error = result.error
                val failure = ActionFailure(
                    request,
                    ErrorText.messageWithReason(error),
                    ErrorText.details(error),
                    outcomeUnknown = error is BitbucketError.Unexpected && error.status == MERGE_OUTCOME_UNKNOWN_STATUS,
                    next = if (error.isAcceptedMerge) FailureNext.DISMISS else if (closes) FailureNext.READ_AGAIN else FailureNext.RETRY,
                    accepted = error.isAcceptedMerge,
                )
                when {
                    // Nothing is unclear: the pull request was read again already, and the server has the merge.
                    failure.accepted -> {
                        closed(key)
                        report(key, failure)
                    }
                    // Nothing reached the server, so there is nothing to read again first.
                    closes && error is BitbucketError.Network && error.neverSent -> report(
                        key,
                        failure.copy(message = UiActionsBundle.message("failure.never.sent", failure.message), next = FailureNext.RETRY),
                    )
                    closes -> verify(key, failure)
                    else -> report(key, failure)
                }
            }
        }
    }

    /**
     * [request] went through: the list refresh is asked for and the outcome reported before the state says it is
     * done, and neither failing leaves the pull request running. A source branch that was [kept] is told whether or not
     * the outcome is asked for, and tells of the merge too, so it is the only notification.
     */
    private suspend fun succeeded(key: ReviewKey, request: ReviewActionRequest, closes: Boolean, kept: BitbucketError? = null) {
        try {
            if (closes) closed(key)
            val asked = reporting.remove(key)
            if (kept != null) reporter.sourceBranchKept(key, kept) else if (asked) reporter.done(key, request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            LOG.warn("Reporting a finished pull request action failed", LoggedFailure(e))
        } finally {
            set(key, ActionRunState(done = request))
        }
        // Asked to report while the state was being set: the outcome is reported all the same.
        if (reporting.remove(key) && kept == null) safely { reporter.done(key, request) }
    }

    /** Reports [failure] as the final state of [key]'s action. */
    private fun report(key: ReviewKey, failure: ActionFailure) {
        try {
            if (reporting.remove(key)) notifyFailed(key, failure)
        } finally {
            set(key, ActionRunState(failure = failure))
        }
        if (reporting.remove(key)) notifyFailed(key, failure)
    }

    private fun notifyFailed(key: ReviewKey, failure: ActionFailure) = safely {
        reporter.failed(key, failure) {
            when (failure.next) {
                FailureNext.RETRY -> run(key, failure.request, notifyOutcome = true)
                FailureNext.READ_AGAIN -> reverify(key, notify = true)
                FailureNext.DISMISS -> dismiss(key)
            }
        }
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            LOG.warn("Reporting a pull request action failed", LoggedFailure(e))
        }
    }

    /**
     * A merge or decline failed, but may still have happened. Reads the pull request again (and, for a merge whose
     * outcome was unknown, asks Bitbucket about its merge task): when it is still open and not being merged the action
     * may be sent again; when it is closed the way the action closes it, it went through after all; when it is closed
     * another way, the failure is settled; when it cannot be read, or Bitbucket is still merging, nothing may be sent
     * until it is read again. While the result is not known the session is kept, so its merge task is not forgotten.
     */
    private suspend fun verify(key: ReviewKey, failure: ActionFailure) {
        set(key, ActionRunState(running = failure.request, failure = failure, verifying = true))
        val asksTask = failure.request is ReviewActionRequest.Merge && failure.outcomeUnknown
        if (asksTask) hold(key)
        val expected = when (failure.request) {
            is ReviewActionRequest.Merge -> PullRequestState.MERGED
            else -> PullRequestState.DECLINED
        }
        var kept: BitbucketError? = null
        val outcome = try {
            sessions().withSession(key) { session -> settleClosing(session, expected, asksTask).also { kept = keptBranch(session, failure.request) } }
        } catch (e: CancellationException) {
            set(key, ActionRunState(failure = failure))
            throw e
        } catch (e: RuntimeException) {
            LOG.warn("Reading a pull request again failed unexpectedly", LoggedFailure(e))
            ClosingOutcome.Unreadable
        }
        when (outcome) {
            ClosingOutcome.WentThrough -> succeeded(key, failure.request, closes = true, kept)
            ClosingOutcome.Unreadable -> report(key, failure.copy(
                message = UiActionsBundle.message("failure.unknown.unread", failure.message),
                next = FailureNext.READ_AGAIN,
            ))
            ClosingOutcome.StillMerging -> {
                closed(key)
                report(key, failure.copy(message = UiActionsBundle.message("failure.still.merging", failure.message), next = FailureNext.READ_AGAIN))
            }
            ClosingOutcome.Unanswered -> {
                closed(key)
                report(key, failure.copy(message = UiActionsBundle.message("failure.unanswered"), next = FailureNext.READ_AGAIN))
            }
            is ClosingOutcome.StillOpen -> {
                // Bitbucket refused it, or it never arrived: the pull request is still open, so it may be sent again.
                if (failure.outcomeUnknown) closed(key)
                val reason = outcome.taskError?.let(ErrorText::messageWithReason) ?: failure.message
                report(key, failure.copy(message = UiActionsBundle.message("failure.still.open", reason), next = FailureNext.RETRY))
            }
            ClosingOutcome.ClosedOtherwise -> {
                closed(key)
                report(key, failure.copy(message = UiActionsBundle.message("failure.closed.otherwise", failure.message), next = FailureNext.DISMISS))
            }
        }
    }

    /** Sessions kept while a merge's result is not known, so the merge task stays known. */
    private val holds = ConcurrentHashMap<ReviewKey, Job>()

    private fun hold(key: ReviewKey) {
        holds.computeIfAbsent(key) {
            val holder = Job(scope.coroutineContext[Job])
            sessions().acquire(key, CoroutineScope(scope.coroutineContext + holder))
            holder
        }
    }

    private fun release(key: ReviewKey) {
        holds.remove(key)?.cancel()
    }

    /** Reads the pull request again after a merge or decline whose result is not known. */
    private fun reverify(key: ReviewKey, notify: Boolean): Boolean {
        var failure: ActionFailure? = null
        val started = change(key, { !it.busy && it.failure?.needsReadAgain == true }) {
            failure = it.failure
            it.copy(verifying = true)
        }
        val unclear = failure ?: return false
        if (!started) return false
        if (notify) reporting += key else reporting -= key
        scope.launch { verify(key, unclear) }
        return true
    }

    override fun retry(key: ReviewKey): Boolean {
        if (state(key).value.agent != null) return retryAgents(key)
        val failure = current(key).failure ?: return false
        if (failure.needsReadAgain) return reverify(key, notify = false)
        if (!failure.retryable) return false
        if (!change(key, { !it.busy && it.failure == failure }) { it.copy(failure = null) }) return false
        return run(key, failure.request, notifyOutcome = false)
    }

    /**
     * Reads the pull request again for an agent's merge or decline whose result is not known: at once while the agent
     * still holds the pull request; once it gave it back, the views take it over and read it again as for their own.
     */
    private fun retryAgents(key: ReviewKey): Boolean {
        val slot = runner() ?: return false
        if (slot.settleNow(key)) return true
        val shown = state(key).value
        val failure = shown.failure?.takeIf { it.needsReadAgain && !shown.busy && shown.agent != null } ?: return false
        if (!slot.tryStart(key, USER.copy(action = kindOf(failure.request)))) return false
        set(key, ActionRunState(failure = failure))
        return reverify(key, notify = false)
    }

    override fun dismiss(key: ReviewKey) {
        val shown = state(key).value
        if (shown.agent != null && !shown.busy && !shown.unclear) runner()?.forget(key)
        // A failed merge or decline whose result is not known stays until the pull request was read again.
        change(key, { !it.busy && !it.unclear }) { IDLE }
    }

    override fun notifyWhenDone(key: ReviewKey) {
        if (current(key).busy) reporting += key
    }

    companion object {
        /**
         * Sends [request] through [session]. Withdrawing a verdict Bitbucket no longer has (`NotFound`) counts as
         * done: the user's verdict is already gone; the details are read again so the view shows it.
         */
        suspend fun perform(session: PullRequestSession, request: ReviewActionRequest): BitbucketResult<*> = when (request) {
            is ReviewActionRequest.Verdict -> when (request.action) {
                VerdictAction.APPROVE -> session.approve()
                VerdictAction.REQUEST_CHANGES -> session.requestChanges()
                VerdictAction.REMOVE_APPROVAL -> withdrawn(session, session.removeApproval())
                VerdictAction.REMOVE_CHANGE_REQUEST -> withdrawn(session, session.removeChangeRequest())
            }
            is ReviewActionRequest.Merge -> session.merge(request.strategy, request.message, request.closeSourceBranch)
            is ReviewActionRequest.Decline -> session.decline(request.reason)
            ReviewActionRequest.Reopen -> session.reopen()
            is ReviewActionRequest.SetDraft -> session.setDraft(request.draft)
        }

        /** Why the merge just made left the source branch it was asked to delete; null when it did not. */
        private fun keptBranch(session: PullRequestSession, request: ReviewActionRequest): BitbucketError? =
            if (request is ReviewActionRequest.Merge) session.sourceBranchKept.value else null

        private suspend fun withdrawn(session: PullRequestSession, result: BitbucketResult<Unit>): BitbucketResult<Unit> {
            if (result is BitbucketResult.Failure && result.error is BitbucketError.NotFound) {
                // A read already under way may predate the withdrawal elsewhere, so it reads once more.
                session.readAgain(setOf(SessionPart.DETAILS))
                return BitbucketResult.success(Unit)
            }
            return result
        }
    }
}

/** One pull request's state in [states]: idle when it has no entry. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class KeyStateFlow(private val states: StateFlow<Map<ReviewKey, ActionRunState>>, private val key: ReviewKey) : StateFlow<ActionRunState> {
    override val value: ActionRunState get() = states.value[key] ?: IDLE

    override val replayCache: List<ActionRunState> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<ActionRunState>): Nothing {
        states.map { it[key] ?: IDLE }.distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}

private val IDLE = ActionRunState()

/** The review views as holder of a pull request's action slot. */
private val USER = ActionHolder(PullRequestActionKind.APPROVE, agent = null)

private fun kindOf(request: ReviewActionRequest): PullRequestActionKind = when (request) {
    is ReviewActionRequest.Verdict -> when (request.action) {
        VerdictAction.APPROVE -> PullRequestActionKind.APPROVE
        VerdictAction.REQUEST_CHANGES -> PullRequestActionKind.REQUEST_CHANGES
        VerdictAction.REMOVE_APPROVAL -> PullRequestActionKind.REMOVE_APPROVAL
        VerdictAction.REMOVE_CHANGE_REQUEST -> PullRequestActionKind.REMOVE_CHANGE_REQUEST
    }
    is ReviewActionRequest.Merge -> PullRequestActionKind.MERGE
    is ReviewActionRequest.Decline -> PullRequestActionKind.DECLINE
    // No agent does these, and only an agent's action is shown by its kind.
    ReviewActionRequest.Reopen, is ReviewActionRequest.SetDraft -> USER.action
}

/** An agent's action as the views show it, marked as the agent's: running, or a merge or decline whose result is not known. */
private fun agentState(holder: ActionHolder): ActionRunState {
    val request = requestOf(holder)
    return when {
        holder.settling && holder.reading -> ActionRunState(running = request, verifying = true, agent = holder.agent)
        holder.settling -> ActionRunState(failure = unknown(request), agent = holder.agent)
        else -> ActionRunState(running = request, agent = holder.agent)
    }
}

private fun unknown(request: ReviewActionRequest) =
    ActionFailure(request, UiActionsBundle.message("failure.agent.unknown"), "", outcomeUnknown = true, next = FailureNext.READ_AGAIN)

/** How an agent's action ended, in the views' terms; a failure of an agent's is not sent again from the views. */
private fun endState(end: AgentActionEnd): ActionRunState {
    val request = requestOf(end.holder)
    val agent = end.holder.agent
    return when (end.outcome) {
        AgentOutcome.DONE -> ActionRunState(done = request, agent = agent)
        AgentOutcome.FAILED -> ActionRunState(
            failure = ActionFailure(
                request,
                end.error?.let(ErrorText::messageWithReason) ?: UiActionsBundle.message("failure.agent.failed"),
                end.error?.let(ErrorText::details).orEmpty(),
                next = FailureNext.DISMISS,
                accepted = end.error?.isAcceptedMerge == true,
            ),
            agent = agent,
        )
        AgentOutcome.CLOSED_OTHERWISE -> ActionRunState(
            failure = ActionFailure(request, UiActionsBundle.message("failure.agent.closed.otherwise"), "", next = FailureNext.DISMISS),
            agent = agent,
        )
        AgentOutcome.UNKNOWN -> ActionRunState(failure = unknown(request), agent = agent)
    }
}

/** The request an agent's action stands for, by its kind. */
private fun requestOf(holder: ActionHolder): ReviewActionRequest {
    return when (holder.action) {
        PullRequestActionKind.APPROVE -> ReviewActionRequest.Verdict(VerdictAction.APPROVE)
        PullRequestActionKind.REQUEST_CHANGES -> ReviewActionRequest.Verdict(VerdictAction.REQUEST_CHANGES)
        PullRequestActionKind.REMOVE_APPROVAL -> ReviewActionRequest.Verdict(VerdictAction.REMOVE_APPROVAL)
        PullRequestActionKind.REMOVE_CHANGE_REQUEST -> ReviewActionRequest.Verdict(VerdictAction.REMOVE_CHANGE_REQUEST)
        PullRequestActionKind.MERGE -> ReviewActionRequest.Merge(MergeStrategy.MERGE_COMMIT, null, false)
        PullRequestActionKind.DECLINE -> ReviewActionRequest.Decline(null)
    }
}

/**
 * One pull request's state: the views' own while it runs or is unclear; else an agent's action running on it; else how
 * the last agent action ended (newer than any finished state of the views' own, as taking the slot forgets it); else
 * the views' own; else idle.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class SharedKeyStateFlow(
    private val states: StateFlow<Map<ReviewKey, ActionRunState>>,
    private val holders: StateFlow<Map<ReviewKey, ActionHolder>>,
    private val ends: StateFlow<Map<ReviewKey, AgentActionEnd>>,
    private val key: ReviewKey,
) : StateFlow<ActionRunState> {
    override val value: ActionRunState get() = of(states.value, holders.value, ends.value)

    override val replayCache: List<ActionRunState> get() = listOf(value)

    private fun of(states: Map<ReviewKey, ActionRunState>, holders: Map<ReviewKey, ActionHolder>, ends: Map<ReviewKey, AgentActionEnd>): ActionRunState {
        val own = states[key]
        if (own != null && !own.accepting) return own
        holders[key]?.takeIf { !it.byUser }?.let { return agentState(it) }
        ends[key]?.let { return endState(it) }
        return own ?: IDLE
    }

    override suspend fun collect(collector: FlowCollector<ActionRunState>): Nothing {
        combine(states, holders, ends, ::of).distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}

/**
 * Shows [pullRequest] in its row of [list] as the user's own change left it. A row that was read stays read, unless
 * there are also new commits or comments the user has not seen.
 */
internal suspend fun showOwnChange(key: ReviewKey, pullRequest: PullRequest, list: PullRequestListService, seen: LocalStateStore) {
    val row = list.list.value.lastValue?.items?.firstOrNull { it.id == pullRequest.id }
    val marks = seen.seenMarks(key.account).value.valueOrNull
    if (row != null && marks != null && !marks.isUnread(row)) {
        val head = row.source.commitHash
        val sameHead = head == pullRequest.source.commitHash || CommitHashes.sameCommit(head, pullRequest.source.commitHash)
        // Marked before it is shown, so the row does not turn unread for a moment.
        if (sameHead && pullRequest.commentCount <= row.commentCount) seen.markSeen(key.account, pullRequest)
    }
    list.show(key.account, pullRequest)
}

/** The project's [ReviewActions]: progress in the IDE's status bar, outcomes not shown in a view as notifications. */
internal class ProjectReviewActions(project: Project, scope: CoroutineScope) :
    ReviewActions by ReviewActionsCore(
        scope = scope,
        sessions = { project.service<PullRequestSessions>() },
        reporter = NotificationReporter(project),
        progress = { title, body -> withBackgroundProgress(project, title, cancellable = false) { body() } },
        closed = { PullRequestListUi.getInstance(project).refresh(RefreshTrigger.MANUAL) },
        changed = { key, pullRequest -> showOwnChange(key, pullRequest, project.service<PullRequestListService>(), service<LocalStateStore>()) },
        runner = { PullRequestActionRunner.getInstanceOrNull(project) },
    )

/** Reports outcomes as notifications in the actions' group; every text is plain, escaped for the notification. */
internal class NotificationReporter(private val project: Project) : ActionOutcomeReporter {
    override fun done(key: ReviewKey, request: ReviewActionRequest) {
        group().createNotification(
            UiActionsBundle.message("notification.done.title", key.pr.number),
            StringUtil.escapeXmlEntities(UiActionsBundle.message("notification.done", request.text)),
            NotificationType.INFORMATION,
        ).notify(project)
    }

    override fun sourceBranchKept(key: ReviewKey, reason: BitbucketError) {
        group().createNotification(
            UiActionsBundle.message("notification.done.title", key.pr.number),
            StringUtil.escapeXmlEntities(UiActionsBundle.message("notification.branch.kept", ErrorText.message(reason))),
            NotificationType.INFORMATION,
        ).notify(project)
    }

    override fun failed(key: ReviewKey, failure: ActionFailure, retry: () -> Unit) {
        val notification = group().createNotification(
            UiActionsBundle.message(if (failure.accepted) "notification.accepted.title" else "notification.failed.title", failure.request.text, key.pr.number),
            StringUtil.escapeXmlEntities(failure.message),
            if (failure.isError) NotificationType.ERROR else NotificationType.WARNING,
        )
        // A merge or decline whose result is not known is read again, never sent again, from here; a settled one
        // offers nothing.
        val label = when (failure.next) {
            FailureNext.RETRY -> "action.retry"
            FailureNext.READ_AGAIN -> "action.read.again"
            FailureNext.DISMISS -> null
        }
        if (label != null) notification.addAction(NotificationAction.createSimpleExpiring(UiActionsBundle.message(label)) { retry() })
        notification.notify(project)
    }

    private fun group() = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)

    companion object {
        const val NOTIFICATION_GROUP: String = "BitBrains Actions"
    }
}
