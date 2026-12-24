package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.willcodes.bitbrains.agent.links.ServerOffers
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.MergeReadiness
import org.willcodes.bitbrains.core.data.PullRequestChanges
import org.willcodes.bitbrains.core.data.PullRequestListService
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.isTooLargeRead
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftAddResult
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.drafts.DraftEditResult
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.drafts.NewDraft
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.LinkFormatter
import org.willcodes.bitbrains.core.links.NavigationOutcome
import org.willcodes.bitbrains.core.links.ReviewNavigator
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ServerAddress

/**
 * The [ReviewWorkspace] over the project's pull request list and sessions, the draft store and the link services:
 * the one place agent tools reach review state.
 *
 * It calls only the sessions' reads and the draft store's add, edit, discard and lookups; it never calls a session
 * write, a publish, a triage decision or anything on the account or settings services itself: actions on Bitbucket go
 * to the outward gateway. Services are given as lookups and read when a call needs them. Each read waits at most
 * [waitMillis] for Bitbucket.
 */
internal class SessionReviewWorkspace(
    private val listService: () -> PullRequestListService,
    private val sessions: () -> PullRequestSessions,
    private val draftStore: () -> DraftStore,
    private val linkFormatter: () -> LinkFormatter,
    private val navigator: () -> ReviewNavigator?,
    private val waitMillis: Long = WAIT_MILLIS,
    private val gateway: () -> OutwardGateway? = { null },
    private val serverOf: (AccountId) -> ServerAddress = { ServerAddress.Cloud },
    private val stillAllowed: () -> Unit = {},
) : OutwardWorkspace {
    override fun guardedBy(stillAllowed: () -> Unit): OutwardWorkspace =
        SessionReviewWorkspace(listService, sessions, draftStore, linkFormatter, navigator, waitMillis, gateway, serverOf, stillAllowed)

    override fun target(): ReviewTarget {
        val target = listService().target.value ?: refuse("workspace.no.repository")
        return ReviewTarget(target.account, target.repository)
    }

    override suspend fun listedPullRequests(wanted: Int): ListedPullRequests {
        target()
        val service = listService()
        var state = settledList(service)
        if (state.lastValue == null) {
            service.refresh(bypassCache = false)
            state = settledList(service)
        }
        var rounds = 0
        while (true) {
            val list = state.lastValue ?: failed(state, null)
            if (list.items.size >= wanted || !list.hasMore || rounds >= MAX_EXTRA_PAGES) {
                return ListedPullRequests(list.items, list.hasMore)
            }
            service.loadMore()
            state = settledList(service)
            rounds++
        }
    }

    private suspend fun settledList(service: PullRequestListService) =
        withTimeoutOrNull(waitMillis) { service.list.first { it !is LoadingState.Loading } } ?: service.list.value

    override suspend fun <T> withPullRequest(number: Long, block: suspend (PullRequestAccess) -> T): T {
        val target = target()
        val key = ReviewKey(target.account, PrId(target.repository, number))
        return sessions().withSession(key) { session -> block(SessionAccess(SessionReads.of(session))) }
    }

    override suspend fun <T> withOutwardPullRequest(number: Long, block: suspend (OutwardAccess) -> T): T {
        val target = target()
        val key = ReviewKey(target.account, PrId(target.repository, number))
        return sessions().withSession(key) { session -> block(OutwardSessionAccess(session)) }
    }

    override fun link(link: BitBrainsLink): String = linkFormatter().format(link, serverOf(target().account))

    override suspend fun open(link: BitBrainsLink): NavigationOutcome {
        val navigator = navigator() ?: refuse("workspace.cannot.open")
        stillAllowed()
        return navigator.navigate(link)
    }

    /** Reads of one session, through [SessionReads], which has no write. */
    private open inner class SessionAccess(private val session: SessionReads) : PullRequestAccess {
        override val id: PrId get() = session.key.pr

        private suspend fun <T> part(part: SessionPart, value: (LoadingState<*>) -> T?): T {
            withTimeoutOrNull(waitMillis) { session.loaded(part) }
            val state = session.state(part)
            if (state is LoadingState.Loaded) return value(state) ?: failed(state, id)
            if (state is LoadingState.Failed) failed(state, id)
            refuse("workspace.timeout")
        }

        override suspend fun details(): PullRequest = part(SessionPart.DETAILS) { (it as LoadingState.Loaded).value as? PullRequest }

        @Suppress("UNCHECKED_CAST")
        private fun <T> valueOf(part: SessionPart): T? = session.state(part).lastValue as T?

        override suspend fun comments(): List<ReviewComment> {
            details()
            return part(SessionPart.COMMENTS) { valueOf<List<ReviewComment>>(SessionPart.COMMENTS) }
        }

        override suspend fun tasks(): List<ReviewTask> {
            details()
            return part(SessionPart.TASKS) { valueOf<List<ReviewTask>>(SessionPart.TASKS) }
        }

        override val showsBuilds: Boolean get() = ServerOffers.of(serverOf(session.key.account)).builds

        override suspend fun statuses(): List<BuildStatus> {
            details()
            return part(SessionPart.STATUSES) { valueOf<List<BuildStatus>>(SessionPart.STATUSES) }
        }

        override suspend fun mergeReadiness(): MergeReadiness {
            details()
            return part(SessionPart.MERGE_READINESS) { valueOf<MergeReadiness>(SessionPart.MERGE_READINESS) }
        }

        override suspend fun changes(): PullRequestChanges {
            details()
            return part(SessionPart.CHANGES) { valueOf<PullRequestChanges>(SessionPart.CHANGES) }
        }

        override suspend fun fileDiff(file: ChangedFile): String {
            val paths = listOfNotNull(file.oldPath, file.newPath).distinct()
            val result = withTimeoutOrNull(waitMillis) { session.diff(paths) } ?: refuse("workspace.timeout")
            return when (result) {
                is BitbucketResult.Success -> result.value
                is BitbucketResult.Failure ->
                    if (result.error.isTooLargeRead) refuse("workspace.diff.too.large") else failedWith(result.error, id)
            }
        }


        override val drafts: AgentDrafts = object : AgentDrafts {
            private val key: ReviewKey get() = session.key

            override suspend fun add(request: AgentDraftRequest, author: DraftAuthor.Agent): Draft {
                // Laid out as anything an agent sends is, so the draft is published as the prompt shows it.
                val text = TextLayout.tidy(request.text).ifEmpty { refuse("outward.text.layout") }
                val draft = try {
                    NewDraft(key, request.kind, text, author, request.anchor, request.parent, request.baseCommit)
                } catch (_: IllegalArgumentException) {
                    refuse("drafts.not.allowed")
                }
                stillAllowed()
                return when (val result = draftStore().add(draft)) {
                    is DraftAddResult.Added -> result.draft
                    DraftAddResult.ParentNotFound -> refuse("drafts.parent.not.found")
                    DraftAddResult.ParentNotAComment -> refuse("drafts.parent.not.comment")
                    is DraftAddResult.LimitReached -> throw ToolRefusal(result.reason)
                    is DraftAddResult.StorageUnavailable -> throw ToolRefusal(result.reason)
                    is DraftAddResult.OpenElsewhere -> throw ToolRefusal(result.reason)
                }
            }

            override suspend fun find(id: EntityId.Draft): Draft? =
                draftStore().find(key.account, id)?.takeIf { it.pullRequest == key.pr }

            /** The unpublished draft [id] of this pull request, refused unless an agent wrote it. */
            private suspend fun agentDraft(id: EntityId.Draft): Draft {
                val draft = find(id) ?: refuse("drafts.not.found")
                if (draft.author !is DraftAuthor.Agent) refuse("drafts.not.agents")
                return draft
            }

            override suspend fun edit(id: EntityId.Draft, text: String): Draft {
                agentDraft(id)
                val tidy = TextLayout.tidy(text).ifEmpty { refuse("outward.text.layout") }
                stillAllowed()
                return when (val result = draftStore().editDraft(key.account, id, tidy)) {
                    is DraftEditResult.Edited -> result.draft
                    is DraftEditResult.Refused -> throw ToolRefusal(result.reason)
                }
            }

            override suspend fun discard(id: EntityId.Draft) {
                agentDraft(id)
                stillAllowed()
                if (!draftStore().discard(key.account, id)) refuse("drafts.not.discarded")
            }
        }
    }

    /** A pull request for a tool that acts on Bitbucket: the reads above, and the gateway with the session to act on. */
    private inner class OutwardSessionAccess(private val session: PullRequestSession) : SessionAccess(SessionReads.of(session)), OutwardAccess {
        override suspend fun act(tool: org.willcodes.bitbrains.core.settings.OutwardTool, action: OutwardAction, caller: org.willcodes.bitbrains.core.agent.AgentToolCaller): OutwardDone {
            val gateway = gateway() ?: refuse("outward.unavailable")
            return gateway.recallingEarlierPublish(session.key, action) { gateway.perform(session, details(), tool, action, caller) }
        }
    }

    private fun failed(state: LoadingState<*>, pr: PrId?): Nothing =
        if (state is LoadingState.Failed) failedWith(state.error, pr) else refuse("workspace.timeout")

    private fun failedWith(error: BitbucketError, pr: PrId?): Nothing = when {
        error is BitbucketError.NotFound && pr != null -> refuse("workspace.pull.request.not.found", pr.number, pr.repo.fullName)
        else -> refuse("workspace.bitbucket.failed", ToolOutput.bitbucketSaid(error))
    }

    companion object {
        /** How long one read waits for Bitbucket. */
        const val WAIT_MILLIS: Long = 30_000

        /** How many further pages of the list are read for one call at most. */
        private const val MAX_EXTRA_PAGES = 4
    }
}
