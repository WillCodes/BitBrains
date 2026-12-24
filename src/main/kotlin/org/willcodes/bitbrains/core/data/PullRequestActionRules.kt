package org.willcodes.bitbrains.core.data

import com.intellij.openapi.components.serviceOrNull
import com.intellij.openapi.project.Project
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.MergeCheck
import org.willcodes.bitbrains.core.model.MergeCheckKind
import org.willcodes.bitbrains.core.model.MergeCheckStatus
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.ParticipantRole
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.User

/** The first thing that keeps a pull request from being merged. */
internal sealed interface MergeBlocker {
    data object NotOpen : MergeBlocker

    data object ChangesRequested : MergeBlocker

    /** It has reviewers and none approved. */
    data object NotApproved : MergeBlocker

    /** Bitbucket's permission check says the user may not merge. */
    data object NoPermission : MergeBlocker

    /** A blocking check of Bitbucket's failed. */
    data class CheckFails(val check: MergeCheck) : MergeBlocker
}

/**
 * The rules of a merge. Agents always follow [blocker]. The review views follow it only where the plugin's own rules
 * count (see `ServerCapabilities.ownMergeRules`), and [serverBlocker] elsewhere.
 */
internal object MergeRules {
    /**
     * What keeps [pr] from being merged, in this order: it is not open, somebody requested changes, it has reviewers
     * and none approved (one without reviewers needs no approval: nobody could approve it, as authors cannot approve
     * their own), and, once [readiness] is read, the user may not merge or a blocking check fails. Null when nothing
     * does.
     */
    fun blocker(pr: PullRequest, readiness: MergeReadiness?): MergeBlocker? {
        if (pr.state != PullRequestState.OPEN) return MergeBlocker.NotOpen
        if (changesRequested(pr)) return MergeBlocker.ChangesRequested
        if (lacksApproval(pr)) return MergeBlocker.NotApproved
        if (readiness == null) return null
        if (mayWrite(readiness) == false) return MergeBlocker.NoPermission
        return readiness.checks.firstOrNull { it.blocking && !it.passed }?.let(MergeBlocker::CheckFails)
    }

    /** Whether somebody requested changes to [pr]. */
    fun changesRequested(pr: PullRequest): Boolean = pr.participants.any { it.verdict == ReviewVerdict.CHANGES_REQUESTED }

    /** Whether [pr] has reviewers and nobody approved it. */
    fun lacksApproval(pr: PullRequest): Boolean {
        val hasReviewers = pr.reviewers.isNotEmpty() || pr.participants.any { it.role == ParticipantRole.REVIEWER }
        return hasReviewers && pr.participants.none { it.verdict == ReviewVerdict.APPROVED }
    }

    /**
     * What the server itself says keeps [pr] from being merged: it is not open, or a check marked blocking, whatever
     * its status, unless it only runs with the merge; one that failed comes before one not decided yet. Null when nothing does or [readiness] is not read.
     */
    fun serverBlocker(pr: PullRequest, readiness: MergeReadiness?): MergeBlocker? {
        if (pr.state != PullRequestState.OPEN) return MergeBlocker.NotOpen
        val blocking = readiness?.checks.orEmpty().filter { it.blocking && !it.runsWithMerge }
        val check = blocking.firstOrNull { it.status == MergeCheckStatus.FAILED } ?: blocking.firstOrNull() ?: return null
        val refused = check.kind == MergeCheckKind.USER_PERMISSION && check.status == MergeCheckStatus.FAILED
        return if (refused) MergeBlocker.NoPermission else MergeBlocker.CheckFails(check)
    }

    /**
     * [readiness] with conflicting files counted as a blocking conflict where the server's own conflict check gives no
     * verdict; a check that passed or failed stands as it is.
     */
    fun withConflictsCounted(readiness: MergeReadiness): MergeReadiness {
        val git = readiness.checks.firstOrNull { it.kind == MergeCheckKind.GIT_MERGEABILITY }
        if (readiness.conflicts.isEmpty() || git?.status?.decided == true) return readiness
        val conflicts = MergeCheck(MergeCheckKind.GIT_MERGEABILITY, MergeCheckKind.GIT_MERGEABILITY.apiType, passed = false, required = true, blocking = true, reason = "conflicts")
        return readiness.copy(checks = if (git == null) readiness.checks + conflicts else readiness.checks.map { if (it === git) conflicts else it })
    }

    /** Bitbucket's permission check: whether the user may write to the repository; null while not known. */
    fun mayWrite(readiness: MergeReadiness?): Boolean? = readiness?.checks?.firstOrNull { it.kind == MergeCheckKind.USER_PERMISSION }?.passed

    /** Whether [me] may decline [pr]: its author always, anyone else unless Bitbucket says they may not write. */
    fun mayDecline(pr: PullRequest, me: User?, readiness: MergeReadiness?): Boolean =
        pr.state == PullRequestState.OPEN && ((me != null && me.uuid == pr.author.uuid) || mayWrite(readiness) != false)

    /** The strategies the destination branch allows; every Cloud one when Bitbucket did not say. */
    fun strategiesOf(pr: PullRequest?): List<MergeStrategy> = pr?.mergeStrategies?.takeIf { it.isNotEmpty() } ?: MergeStrategy.CLOUD

    /** [chosen] when allowed, else the destination branch's default, else a merge commit when allowed, else the first allowed. */
    fun strategyOf(pr: PullRequest?, chosen: MergeStrategy?): MergeStrategy {
        val allowed = strategiesOf(pr)
        return chosen?.takeIf { it in allowed }
            ?: pr?.defaultMergeStrategy?.takeIf { it in allowed }
            ?: MergeStrategy.MERGE_COMMIT.takeIf { it in allowed }
            ?: allowed.first()
    }

    /** True when [strategy] writes a commit whose message can be chosen; fast-forwards write none. */
    fun takesMessage(strategy: MergeStrategy): Boolean =
        strategy != MergeStrategy.FAST_FORWARD && strategy != MergeStrategy.REBASE_FAST_FORWARD
}

/** What a merge or decline that failed turned out to be, once the pull request was read again. */
internal sealed interface ClosingOutcome {
    /** It went through after all. */
    data object WentThrough : ClosingOutcome

    /** Still open and not being merged: Bitbucket refused it or it never arrived, with the merge task's own error if it had one. */
    data class StillOpen(val taskError: BitbucketError?) : ClosingOutcome

    /** Bitbucket is still merging it. */
    data object StillMerging : ClosingOutcome

    /** Still open, but the answer to the merge was lost and it may yet complete: nothing may be sent until it is read again. */
    data object Unanswered : ClosingOutcome

    /** It was closed another way meanwhile. */
    data object ClosedOtherwise : ClosingOutcome

    /** The pull request, or the merge task, could not be read: nothing may be sent until it is. */
    data object Unreadable : ClosingOutcome
}

/**
 * Reads [session]'s pull request again after a merge or decline that failed, and, with [askMergeTask] (a merge whose
 * outcome was unknown), first asks Bitbucket about its merge task; says whether it is now [expected].
 */
internal suspend fun settleClosing(session: PullRequestSession, expected: PullRequestState, askMergeTask: Boolean): ClosingOutcome {
    var task = if (askMergeTask) session.checkUnfinishedMerge() else UnfinishedMerge.None
    session.readAgain(setOf(SessionPart.DETAILS))
    val read = (session.details.value as? LoadingState.Loaded)?.value
    // Merged between the two reads: asked once more, the merge says what became of the source branch.
    if (task == UnfinishedMerge.Unanswered && read?.state == PullRequestState.MERGED) task = session.checkUnfinishedMerge()
    return when {
        task is UnfinishedMerge.Merged || read?.state == expected -> ClosingOutcome.WentThrough
        read == null || task is UnfinishedMerge.Unreadable -> ClosingOutcome.Unreadable
        read.state == PullRequestState.OPEN && task == UnfinishedMerge.Pending -> ClosingOutcome.StillMerging
        read.state == PullRequestState.OPEN && task == UnfinishedMerge.Unanswered -> ClosingOutcome.Unanswered
        read.state == PullRequestState.OPEN -> ClosingOutcome.StillOpen((task as? UnfinishedMerge.Failed)?.error)
        else -> ClosingOutcome.ClosedOtherwise
    }
}

/** The actions that take a pull request's one action slot. */
internal enum class PullRequestActionKind { APPROVE, REQUEST_CHANGES, REMOVE_APPROVAL, REMOVE_CHANGE_REQUEST, MERGE, DECLINE }

/**
 * Who holds a pull request's action slot: the user in the review views ([agent] null) or the agent [agent], running
 * [action]. [settling] is true while a merge or decline whose outcome is unknown waits to be read again, and [reading]
 * while it is being read.
 */
internal data class ActionHolder(val action: PullRequestActionKind, val agent: String?, val settling: Boolean = false, val reading: Boolean = false) {
    val byUser: Boolean get() = agent == null
}

/** How an agent's action ended, as far as is known. */
internal enum class AgentOutcome {
    DONE,

    /** It failed, and nothing happened: [AgentActionEnd.error] says why, when Bitbucket did. */
    FAILED,

    /** A merge or decline found the pull request closed another way. */
    CLOSED_OTHERWISE,

    /** A merge or decline whose outcome was still not known when its slot was given back. */
    UNKNOWN,
}

/** The end of [holder]'s action, kept for the review views to show until they move on. */
internal data class AgentActionEnd(val holder: ActionHolder, val outcome: AgentOutcome, val error: BitbucketError? = null)

/**
 * One action at a time per pull request, whoever sends it: verdicts, merge and decline from the review views and from
 * agents take the same slot, so neither can send one while the other's runs or its outcome is unknown. A project
 * service.
 */
internal interface PullRequestActionRunner {
    /** The pull requests whose slot is taken, and by whom. */
    val running: StateFlow<Map<ReviewKey, ActionHolder>>

    /**
     * Takes [key]'s slot for [holder]; false when somebody else holds it. The review views hold it for as long as their
     * own state is busy or unclear, and may take it again while they hold it.
     */
    fun tryStart(key: ReviewKey, holder: ActionHolder): Boolean

    /** How the last agent action of each pull request ended, until the slot is taken again or [forget] is called. */
    val ended: StateFlow<Map<ReviewKey, AgentActionEnd>>

    /** Gives [key]'s slot back when [holder]'s owner (the user, or that agent) holds it; an agent's [end] is kept in [ended]. */
    fun finish(key: ReviewKey, holder: ActionHolder, end: AgentActionEnd? = null)

    /** Forgets how [key]'s last agent action ended. */
    fun forget(key: ReviewKey)

    /**
     * Reads [key]'s pull request again now, when an agent's merge or decline whose outcome is unknown holds its slot;
     * false when none does.
     */
    fun settleNow(key: ReviewKey): Boolean

    /**
     * Keeps [key]'s slot for [holder], marked settling, while a merge or decline whose outcome is unknown is read
     * again from time to time in the background, or at once on [settleNow]; gives it back once the outcome is known,
     * or after a few minutes.
     */
    fun holdUntilSettled(key: ReviewKey, holder: ActionHolder, expected: PullRequestState, askMergeTask: Boolean)

    companion object {
        fun getInstanceOrNull(project: Project): PullRequestActionRunner? = project.serviceOrNull()
    }
}
