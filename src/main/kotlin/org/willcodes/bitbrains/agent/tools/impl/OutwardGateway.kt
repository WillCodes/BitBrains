package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.willcodes.bitbrains.agent.links.ServerOffers
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle.message
import org.willcodes.bitbrains.core.agent.AgentMadeItems
import org.willcodes.bitbrains.core.agent.AgentToolCaller
import org.willcodes.bitbrains.core.data.ActionHolder
import org.willcodes.bitbrains.core.data.AgentActionEnd
import org.willcodes.bitbrains.core.data.AgentOutcome
import org.willcodes.bitbrains.core.data.ClosingOutcome
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.MERGE_OUTCOME_UNKNOWN_STATUS
import org.willcodes.bitbrains.core.data.MergeBlocker
import org.willcodes.bitbrains.core.data.MergeReadiness
import org.willcodes.bitbrains.core.data.MergeRules
import org.willcodes.bitbrains.core.data.PullRequestActionKind
import org.willcodes.bitbrains.core.data.PullRequestActionRunner
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.isAcceptedMerge
import org.willcodes.bitbrains.core.data.loaded
import org.willcodes.bitbrains.core.data.settleClosing
import org.willcodes.bitbrains.core.data.stateOf
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.DraftPublisher
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.core.drafts.PublishFailure
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.TaskState
import org.willcodes.bitbrains.core.settings.AgentPermissionState
import org.willcodes.bitbrains.core.settings.ConfirmationMode
import org.willcodes.bitbrains.core.settings.OutwardTool

/** An action on Bitbucket an agent asks for, with its arguments already checked against the pull request. */
internal sealed interface OutwardAction {
    val tool: OutwardTool

    /** Publishes these drafts: each written by an agent and accepted by the user in draft triage. */
    data class PublishDrafts(val draftIds: List<DraftId>) : OutwardAction {
        override val tool: OutwardTool get() = OutwardTool.PUBLISH_DRAFTS
    }

    /** Posts [text] as a general comment, an inline one at [anchor] (on [baseCommit]), or a reply to [replyTo]. */
    data class PostComment(val text: String, val anchor: CommentAnchor? = null, val baseCommit: String? = null, val replyTo: Long? = null) : OutwardAction {
        override val tool: OutwardTool get() = OutwardTool.POST_COMMENT
    }

    data class SetThreadResolved(val commentId: Long, val resolved: Boolean) : OutwardAction {
        override val tool: OutwardTool get() = OutwardTool.RESOLVE_THREAD
    }

    data class SetTaskResolved(val taskId: Long, val resolved: Boolean) : OutwardAction {
        override val tool: OutwardTool get() = OutwardTool.RESOLVE_TASK
    }

    data object Approve : OutwardAction {
        override val tool: OutwardTool get() = OutwardTool.APPROVE
    }

    data object RequestChanges : OutwardAction {
        override val tool: OutwardTool get() = OutwardTool.REQUEST_CHANGES
    }

    /** Merges with [strategy] (the destination's default when null), [message] and [closeSourceBranch] (as the pull request says when null). */
    data class Merge(val strategy: MergeStrategy?, val message: String?, val closeSourceBranch: Boolean?) : OutwardAction {
        override val tool: OutwardTool get() = OutwardTool.MERGE
    }

    data class Decline(val reason: String?) : OutwardAction {
        override val tool: OutwardTool get() = OutwardTool.DECLINE
    }
}

/** One line of the prompt: what it is about in the plugin's own words, and what holds for that, which may come from outside. */
internal data class PromptFact(val label: String, val value: String)

/**
 * One text the prompt shows in full under [heading], which is in the plugin's own words: one that would be sent
 * ([sent]), or one already on Bitbucket, written by other people, shown for context and labelled as not sent. [place]
 * says where it goes when the heading does not, and may hold text from outside, such as a path.
 */
internal data class PromptSection(val heading: String, val text: String, val sent: Boolean, val place: String? = null) {
    /** The line above the text: the heading, then the place and the text's size, so a long text or one mostly out of view is noticed. */
    fun title(): PromptFact = PromptFact(
        heading,
        listOfNotNull(place?.let { PromptModel.oneLine(it, PromptModel.MAX_VALUE) }, message("prompt.section.size", text.length, text.lines().size)).joinToString(" "),
    )
}

/**
 * What the prompt shows: who asks, as which account, on which pull request (its title on one cleaned line), for what,
 * with every argument and each text in full, all plain. [asks] says what is asked as the rest of a sentence that starts
 * with the agent's name: "wants to ...".
 */
internal data class PromptModel(
    val clientName: String?,
    val account: String,
    val pullRequestNumber: Long,
    val repository: String,
    val pullRequestTitle: String,
    val action: String,
    val asks: String,
    val parameters: List<Pair<String, String>>,
    val sections: List<PromptSection>,
) {
    /** The name the agent gave itself, on one line; null when it gave none. */
    private val agentName: String? get() = clientName?.let { ToolInput.shownName(it, MAX_TITLE) }

    /**
     * The start of the first line: the name the agent gave itself after an opening quotation mark, or that it gave none.
     * [askedPart] goes on from there. Quotation marks in the name are made single ones, so it cannot seem to end early.
     */
    val namePart: String get() = agentName?.let { "\u201C" + it.replace(DOUBLE_QUOTES, "'") } ?: message("prompt.asks.unnamed")

    /** The rest of the first line: the closing quotation mark, if any, and what is asked. */
    val askedPart: String get() = (if (agentName != null) "\u201D " else " ") + asks

    /** Who asks for what, as one sentence of plain text on one line. */
    fun headline(): String = namePart + askedPart

    /** The one text that would be sent, when there is exactly one. */
    val text: String? get() = sections.filter { it.sent }.singleOrNull()?.text

    /**
     * The facts above the texts. The labels are the plugin's own; what comes from outside is only ever in a value, which
     * is one line of plain text whatever a name or path in it holds.
     */
    fun facts(): List<PromptFact> = listOf(
        PromptFact(message("prompt.agent"), agentName ?: message("prompt.agent.unnamed")),
        PromptFact(message("prompt.account"), oneLine(account)),
        PromptFact(message("prompt.repository"), oneLine(repository, MAX_VALUE)),
        PromptFact(message("prompt.pull.request"), message("prompt.pull.request.value", pullRequestNumber.toString(), oneLine(pullRequestTitle))),
        PromptFact(message("prompt.action"), action),
    ) + parameters.map { (name, value) -> PromptFact(message("prompt.parameter", name), oneLine(value, MAX_VALUE)) }

    companion object {
        const val MAX_TITLE = 200

        /** Long enough for any branch name or file path, which the user must be able to see whole to judge. */
        const val MAX_VALUE = 4_096

        /** [text] as one line: hidden and control characters gone, line breaks and runs of spaces made one space, capped. */
        fun oneLine(text: String, max: Int = MAX_TITLE): String {
            val line = ToolOutput.clean(text).replace(WHITE_SPACE, " ").trim()
            return if (line.length > max) line.take(max - 1) + "\u2026" else line
        }

        /** The straight, curly, low and full-width double quotation marks. */
        private val DOUBLE_QUOTES = Regex("[\"\u201C-\u201F\u2033\u2036\u301D-\u301F\uFF02]")

        /** Any white space, also the kinds other than the plain space. */
        private val WHITE_SPACE = Regex("[\\s\\p{Z}]+")
    }
}

/** The user's answer to a prompt: allow, refuse, or refuse and stop asking for any agent until the IDE restarts. */
internal enum class PromptAnswer { ALLOW, REFUSE, STOP_ASKING }

/**
 * Keeps agents from asking again and again: after [limit] refusals or unanswered prompts within [windowMillis], from
 * one agent or from all of them together (an agent names itself, so it could come back under a new name), actions on
 * Bitbucket are refused without a prompt for [pauseMillis], for that agent or for all; after the user chose to stop
 * being asked, every agent's are, until the IDE restarts. Kept in memory.
 */
internal class PromptFlood(
    private val clock: () -> Long = System::currentTimeMillis,
    private val limit: Int = 3,
    private val windowMillis: Long = 10 * 60_000L,
    private val pauseMillis: Long = 10 * 60_000L,
) {
    private val refusals = HashMap<String, ArrayDeque<Long>>()
    private val pausedUntil = HashMap<String, Long>()
    private var stopped = false

    @Synchronized
    fun paused(client: String): Boolean = stopped || listOf(client, ALL).any { key -> pausedUntil[key]?.let { clock() < it } ?: false }

    @Synchronized
    fun refused(client: String) {
        count(client)
        count(ALL)
    }

    private fun count(key: String) {
        val now = clock()
        val recent = refusals.getOrPut(key) { ArrayDeque() }
        recent.addLast(now)
        while (recent.isNotEmpty() && now - recent.first() > windowMillis) recent.removeFirst()
        if (recent.size >= limit) {
            pausedUntil[key] = now + pauseMillis
            recent.clear()
        }
    }

    /** Stops every agent's prompts until the IDE restarts. */
    @Synchronized
    fun stopAll() {
        stopped = true
    }

    companion object {
        /** The IDE's own, shared by every project. */
        val SHARED: PromptFlood = PromptFlood()

        /** The count of every agent together; no agent name is empty, as unnamed agents count as [UNNAMED]. */
        private const val ALL = ""

        const val UNNAMED: String = "\u0000unnamed"
    }
}

/**
 * Asks the user whether an agent may act. Implementations show an IDE prompt the agent cannot answer. They ask [stillAllowed]
 * immediately before showing it and answer [PromptAnswer.REFUSE] without showing it when it says no; when the call is
 * cancelled, a prompt that is open closes.
 */
internal fun interface OutwardPrompt {
    suspend fun ask(model: PromptModel, timeoutMillis: Long, stillAllowed: () -> Boolean): PromptAnswer
}

/** What the IDE tells the user after an agent acted: plain [title] and [content], and the place it acted on. */
internal data class OutwardNotice(val title: String, val content: String, val link: BitBrainsLink)

internal fun interface OutwardNotifier {
    fun notify(notice: OutwardNotice)
}

/** What an action did, for the agent: [summary] in words, [link] to the place, [details] for the result. */
internal data class OutwardDone(val summary: String, val link: BitBrainsLink, val details: JsonObject = JsonObject(emptyMap()))

/**
 * The one way agent tools act on Bitbucket. For every action it:
 *
 * 1. refuses unless that action's own setting is on at the moment of the call;
 * 2. checks the pull request as the review views do before they offer the action (open, merge checks, approvals,
 *    allowed strategies, the thread, task or drafts it names);
 * 3. unless the action is set not to ask, shows [prompt], one at a time across the IDE, and refuses when the user
 *    declines or does not answer within [promptTimeoutMillis]. When the action's setting goes off meanwhile, an open
 *    prompt closes and a waiting one is never shown, and neither counts as the user refusing;
 * 4. carries it out through the services the review views use (the pull request session and the draft publisher),
 *    reading the pull request again after a failed merge or decline in case it went through after all;
 * 5. tells the user what the agent did through [notifier], and records the comments it made in [agentMade] so the views
 *    mark them as the agent's.
 *
 * It acts only on the session it is given, which is the project's own repository and account; nothing in a pull
 * request's text is read to decide what to do.
 */
internal class OutwardGateway(
    private val permissions: StateFlow<AgentPermissionState>,
    private val publisher: () -> DraftPublisher,
    private val drafts: () -> DraftStore,
    private val prompt: OutwardPrompt,
    private val notifier: OutwardNotifier,
    private val promptTimeoutMillis: Long = PROMPT_TIMEOUT_MILLIS,
    private val waitMillis: Long = SessionReviewWorkspace.WAIT_MILLIS,
    private val agentMade: () -> AgentMadeItems? = { null },
    private val runner: () -> PullRequestActionRunner? = { null },
    private val listRefresh: suspend () -> Unit = {},
    private val flood: PromptFlood = PromptFlood.SHARED,
    private val offers: (AccountId) -> ServerOffers = { ServerOffers.of(ServerAddress.Cloud) },
) {
    /**
     * Does [act]. When it is refused, for whatever reason, and an earlier try to publish the same drafts may have posted
     * them, or did post them as comments that are no tasks yet, the refusal says that too: otherwise "nothing was done"
     * reads as if they were not on Bitbucket, and the agent could post them again in another way.
     */
    suspend fun <T> recallingEarlierPublish(key: ReviewKey, action: OutwardAction, act: suspend () -> T): T = try {
        act()
    } catch (e: ToolRefusal) {
        if (e.saysOutcome || action !is OutwardAction.PublishDrafts) throw e
        val asked = action.draftIds.map { EntityId.Draft(key.pr, it) }
        val unknown = drafts().publishOutcomeUnknown(key).value
        when {
            asked.any { it in unknown } -> refuse("outward.publish.earlier.unclear", e.agentMessage)
            asked.any { drafts().find(key.account, it)?.postedComment != null } -> refuse("outward.publish.earlier.posted", e.agentMessage)
            else -> throw e
        }
    }

    suspend fun perform(session: PullRequestSession, pr: PullRequest, tool: OutwardTool, action: OutwardAction, caller: AgentToolCaller): OutwardDone {
        // A tool asks only for its own action, under its own switch.
        if (action.tool != tool) refuse("outward.wrong.tool")
        requireAllowed(action)
        if (pr.state != PullRequestState.OPEN) refuse("outward.closed", pr.id.number)
        val author = DraftTools.author(caller)
        val client = author.clientName ?: PromptFlood.UNNAMED
        if (flood.paused(client)) refuse("outward.prompts.paused")
        val prepared = prepare(session, pr, action, author)
        val confirmation = permissions.value.permissionOf(action.tool).confirmation
        if (confirmation != ConfirmationMode.DONT_ASK) {
            val model = PromptModel(
                clientName = author.clientName,
                account = session.key.account.value,
                pullRequestNumber = pr.id.number,
                repository = pr.id.repo.fullName,
                pullRequestTitle = PromptModel.oneLine(pr.title),
                action = actionName(action),
                asks = asks(action),
                parameters = prepared.parameters + commitsOf(pr),
                sections = prepared.sections,
            )
            val answer = withTimeoutOrNull(promptTimeoutMillis) { PROMPTS.withLock { askWhileAllowed(model, action) } }
            // Turned off while it was asked or waited: not an answer of the user's.
            if (answer != PromptAnswer.STOP_ASKING) requireAllowed(action)
            when (answer) {
                null -> {
                    flood.refused(client)
                    refuse("outward.prompt.timeout")
                }
                PromptAnswer.REFUSE -> {
                    flood.refused(client)
                    refuse("outward.prompt.refused")
                }
                PromptAnswer.STOP_ASKING -> {
                    flood.stopAll()
                    refuse("outward.prompts.stopped")
                }
                PromptAnswer.ALLOW -> Unit
            }
        }
        // What was shown was read before the prompt, which may have been open for minutes: the pull request is read
        // again past the cache and every rule checked again; anything that changed what would be sent refuses it.
        val fresh = readAgain(session, prepared.parts)
        if (fresh.state != PullRequestState.OPEN) refuse("outward.closed", pr.id.number)
        if (prepared.sameCommits && (!sameCommit(fresh.source.commitHash, pr.source.commitHash) || !sameCommit(fresh.destination.commitHash, pr.destination.commitHash))) {
            refuse("outward.commits.moved")
        }
        val again = prepare(session, fresh, action, author)
        if (again.parameters != prepared.parameters || again.sections != prepared.sections) refuse("outward.changed.meanwhile")
        requireAllowed(action)
        val done = again.run()
        notifier.notify(OutwardNotice(message("notice.title", author.clientName ?: message("prompt.agent.unnamed"), pr.id.number), done.summary, done.link))
        return done
    }

    /** Shows the prompt for [action], taking it away and refusing the action as soon as its setting goes off. */
    private suspend fun askWhileAllowed(model: PromptModel, action: OutwardAction): PromptAnswer = coroutineScope {
        requireAllowed(action)
        val asking = async { prompt.ask(model, promptTimeoutMillis) { isAllowed(action) } }
        val turnedOff = launch {
            permissions.first { !it.isEnabled(action.tool) }
            asking.cancel()
        }
        try {
            asking.await()
        } catch (e: CancellationException) {
            // The agent's own call ending goes on as such; only the prompt was cancelled otherwise.
            currentCoroutineContext().ensureActive()
            refuse("outward.off", actionName(action))
        } finally {
            turnedOff.cancel()
        }
    }

    private fun isAllowed(action: OutwardAction): Boolean = permissions.value.isEnabled(action.tool)

    private fun requireAllowed(action: OutwardAction) {
        if (!isAllowed(action)) refuse("outward.off", actionName(action))
    }

    /**
     * An action checked and ready: what the prompt lists, and how to carry it out. [parts] are read again before it is
     * carried out; with [sameCommits] it is refused when the source or destination commit moved since it was shown.
     */
    private class Prepared(
        val parameters: List<Pair<String, String>>,
        val sections: List<PromptSection>,
        val parts: Set<SessionPart> = emptySet(),
        val sameCommits: Boolean = false,
        val run: suspend () -> OutwardDone,
    )

    /** The source and destination commits the prompt shows, short. */
    private fun commitsOf(pr: PullRequest): List<Pair<String, String>> = listOf(
        message("prompt.param.source.commit") to (pr.source.commitHash?.take(SHORT_HASH) ?: message("prompt.commit.unknown")),
        message("prompt.param.destination.commit") to (pr.destination.commitHash?.take(SHORT_HASH) ?: message("prompt.commit.unknown")),
    )

    private fun sameCommit(now: String?, shown: String?): Boolean =
        if (now == null || shown == null) now == shown else CommitHashes.sameCommit(now, shown)

    /**
     * Reads the details and [parts] again past the cache, refusing unless every one of them was read afresh: a part
     * whose read failed keeps its last value, which the rules must not be checked against.
     */
    private suspend fun readAgain(session: PullRequestSession, parts: Set<SessionPart>): PullRequest {
        val all = parts + SessionPart.DETAILS
        val read = try {
            session.readAgain(all)
            val fresh = all.all { session.stateOf(it).value is org.willcodes.bitbrains.core.data.LoadingState.Loaded }
            if (!fresh) null else session.details.value.let { it as? org.willcodes.bitbrains.core.data.LoadingState.Loaded }?.value
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            null
        }
        return read ?: refuse("outward.read.again.failed")
    }

    private suspend fun prepare(session: PullRequestSession, pr: PullRequest, action: OutwardAction, author: DraftAuthor.Agent): Prepared = when (action) {
        is OutwardAction.PublishDrafts -> preparePublish(session, pr, action, author)
        is OutwardAction.PostComment -> preparePost(session, pr, action, author)
        is OutwardAction.SetThreadResolved -> prepareThread(session, pr, action)
        is OutwardAction.SetTaskResolved -> prepareTask(session, pr, action)
        OutwardAction.Approve -> prepareVerdict(session, pr, ReviewVerdict.APPROVED, author)
        OutwardAction.RequestChanges -> prepareVerdict(session, pr, ReviewVerdict.CHANGES_REQUESTED, author)
        is OutwardAction.Merge -> prepareMerge(session, pr, action, author)
        is OutwardAction.Decline -> prepareDecline(session, pr, action, author)
    }

    /** Approve or request changes, offered as the review views offer them: not when the user's verdict is that already. */
    private fun prepareVerdict(session: PullRequestSession, pr: PullRequest, verdict: ReviewVerdict, author: DraftAuthor.Agent): Prepared {
        val me = session.currentUser.value
        if (me != null && pr.verdictOf(me) == verdict) refuse(if (verdict == ReviewVerdict.APPROVED) "outward.approved.already" else "outward.changes.requested.already")
        val approve = verdict == ReviewVerdict.APPROVED
        return Prepared(emptyList(), emptyList(), sameCommits = true) {
            inSlot(session, if (approve) PullRequestActionKind.APPROVE else PullRequestActionKind.REQUEST_CHANGES, author) { slot ->
                settle(if (approve) session.approve() else session.requestChanges(), slot)
            }
            OutwardDone(message(if (approve) "done.approve" else "done.request.changes", pr.id.number), BitBrainsLink.PullRequest(pr.id))
        }
    }

    /** Decline, as the review views offer it: by the author, or by anyone Bitbucket does not say may not write. */
    private suspend fun prepareDecline(session: PullRequestSession, pr: PullRequest, action: OutwardAction.Decline, author: DraftAuthor.Agent): Prepared {
        val readiness = loadedPart(session, SessionPart.MERGE_READINESS) { session.mergeReadiness.value.lastValue }
        if (!MergeRules.mayDecline(pr, session.currentUser.value, readiness)) refuse("outward.decline.not.allowed")
        val reason = action.reason?.let(::tidied)
        return Prepared(emptyList(), listOfNotNull(reason?.let { sent("prompt.section.decline.reason", it) }), parts = setOf(SessionPart.MERGE_READINESS)) {
            inSlot(session, PullRequestActionKind.DECLINE, author) { slot ->
                closing(session, slot, PullRequestState.DECLINED, session.decline(reason))
            }
            OutwardDone(message("done.decline", pr.id.number), BitBrainsLink.PullRequest(pr.id))
        }
    }

    /** What an action holding the pull request's action slot can ask for: to keep it while its outcome is settled. */
    private class Slot(val key: org.willcodes.bitbrains.core.model.ReviewKey, val holder: ActionHolder) {
        var settleLater: Pair<PullRequestState, Boolean>? = null

        /** How the action ended when it did not go through, for the review views. */
        var end: AgentActionEnd? = null

        fun failed(error: BitbucketError?) {
            end = AgentActionEnd(holder, AgentOutcome.FAILED, error)
        }
    }

    /**
     * Runs [block] holding the pull request's action slot, shared with the review views: refused while another
     * verdict, merge or decline of it runs or its outcome is not known yet. Once the slot is taken, [block] and the
     * slot's release run to their end even when the agent's call is cancelled: a merge that was sent cannot be called
     * back, and its slot must stay taken until its outcome is known.
     */
    private suspend fun <T> inSlot(session: PullRequestSession, kind: PullRequestActionKind, author: DraftAuthor.Agent, block: suspend (Slot?) -> T): T {
        val actions = runner() ?: return block(null)
        val slot = Slot(session.key, ActionHolder(kind, author.clientName ?: message("prompt.agent.unnamed")))
        if (!actions.tryStart(slot.key, slot.holder)) refuse("outward.busy")
        return withContext(NonCancellable) {
            var wentThrough = false
            try {
                block(slot).also { wentThrough = true }
            } finally {
                val later = slot.settleLater
                val end = if (wentThrough) AgentActionEnd(slot.holder, AgentOutcome.DONE) else slot.end ?: AgentActionEnd(slot.holder, AgentOutcome.FAILED)
                if (later != null) actions.holdUntilSettled(slot.key, slot.holder, later.first, later.second) else actions.finish(slot.key, slot.holder, end)
            }
        }
    }

    private suspend fun preparePublish(session: PullRequestSession, pr: PullRequest, action: OutwardAction.PublishDrafts, author: DraftAuthor.Agent): Prepared {
        val store = drafts()
        val chosen = action.draftIds.map { id ->
            val draft = store.find(session.key.account, EntityId.Draft(pr.id, id))?.takeIf { it.pullRequest == pr.id && !it.isPublished }
                ?: refuse("outward.draft.not.found", id.value)
            if (draft.author !is DraftAuthor.Agent) refuse("outward.draft.not.agents", id.value)
            if (draft.triage != TriageState.ACCEPTED) refuse("outward.draft.not.accepted", id.value)
            draft
        }
        // Each draft apart, saying what it is and where it goes, so the texts cannot run into one another.
        val sections = chosen.mapIndexed { index, draft ->
            // Exactly what is sent; agents' drafts were laid out when they were written.
            PromptSection(
                message("prompt.section.draft", index + 1, chosen.size),
                draft.text,
                sent = true,
                place = message("prompt.section.draft.place", placeOf(draft), draft.id.value),
            )
        }
        return Prepared(emptyList(), sections, sameCommits = chosen.any { it.anchor != null }) {
            // Only what was shown is sent: a draft changed since, or no longer accepted, is refused when it would be sent.
            // Turned off meanwhile, the drafts not sent yet stay drafts.
            val report = publisher().publishIfUnchanged(session.key, chosen) { isAllowed(action) }
            val results = report.drafts.map { (id, result) ->
                buildJsonObject {
                    put("draftId", id.draftId.value)
                    when (result) {
                        is BitbucketResult.Success -> put("published", true)
                        is BitbucketResult.Failure -> {
                            // Whether it is on Bitbucket is not claimed when it is not known.
                            when (report.failureOf(id)) {
                                PublishFailure.NOT_PUBLISHED -> put("published", false)
                                PublishFailure.UNKNOWN -> put("unclear", message("publish.unclear"))
                                PublishFailure.NOT_A_TASK -> {
                                    put("published", true)
                                    put("notATask", message("publish.not.task"))
                                }
                            }
                            put("reason", ToolOutput.untrusted(ErrorText.message(result.error), ToolOutput.MAX_ERROR_TEXT))
                        }
                    }
                }
            }
            val published = report.drafts.count { it.second is BitbucketResult.Success || it.first in report.notTaskYet }
            val authors = chosen.associate { it.entityId to (it.author as? DraftAuthor.Agent)?.clientName }
            for ((id, result) in report.drafts) {
                val posted = if (result is BitbucketResult.Success) result.value else drafts().find(session.key.account, id)?.postedComment?.takeIf { id in report.notTaskYet }?.let { EntityId.Comment(id.pr, it) }
                if (posted != null) agentMade()?.record(posted, authors[id] ?: author.clientName)
            }
            if (published > 0) showMarks(session)
            // Told first: switched off meanwhile or not, the agent must know that the drafts may be on Bitbucket.
            report.drafts.firstOrNull { it.first in report.unknown }?.let { (_, result) ->
                if (published == 0) throw ToolRefusal(message("outward.publish.unclear", ToolOutput.bitbucketSaid((result as BitbucketResult.Failure).error)), saysOutcome = true)
            }
            if (published == 0) requireAllowed(action)
            if (published == 0) refuse("outward.publish.none", ToolOutput.bitbucketSaid((report.drafts.first().second as BitbucketResult.Failure).error))
            OutwardDone(message("done.publish", published, report.drafts.size, pr.id.number), BitBrainsLink.PullRequest(pr.id), buildJsonObject { put("drafts", JsonArray(results)) })
        }
    }

    /**
     * Posts straight through the session's comment write, with exactly the text that was shown: no draft is made that
     * anything could change before it is sent. The posted comment is recorded as the agent's. A failure after which
     * Bitbucket may still have posted it is reported as unclear, and never sent again from here.
     */
    private suspend fun preparePost(session: PullRequestSession, pr: PullRequest, action: OutwardAction.PostComment, author: DraftAuthor.Agent): Prepared {
        val parameters = buildList {
            action.anchor?.let {
                add(message("prompt.param.file") to it.path)
                add(message("prompt.param.lines") to "${it.lines.start}-${it.lines.end} (${it.side.name.lowercase()})")
            }
            action.replyTo?.let { add(message("prompt.param.reply.to") to it.toString()) }
        }
        // An inline comment goes on the lines as they are at the commit they were chosen on, and nowhere else.
        if (action.anchor != null && !sameCommit(pr.source.commitHash, action.baseCommit)) refuse("outward.head.moved")
        val text = tidied(action.text)
        return Prepared(parameters, listOf(sent("prompt.section.comment", text)), sameCommits = action.anchor != null) { post(session, pr, action, text, author, parameters) }
    }

    private suspend fun post(session: PullRequestSession, pr: PullRequest, action: OutwardAction.PostComment, text: String, author: DraftAuthor.Agent, parameters: List<Pair<String, String>>): OutwardDone {
        val posted = when (val result = session.postComment(text, action.anchor, action.replyTo)) {
            is BitbucketResult.Success -> result.value.entityId
            is BitbucketResult.Failure -> {
                val error = result.error
                val mayHavePosted = error is BitbucketError.Network || error is BitbucketError.Server || error is BitbucketError.Unexpected
                if (mayHavePosted) {
                    runCatching { session.refresh(setOf(SessionPart.COMMENTS), bypassCache = true) }
                    refuse("outward.post.unclear", ToolOutput.bitbucketSaid(error))
                }
                refuse("outward.failed", ToolOutput.bitbucketSaid(error))
            }
        }
        agentMade()?.record(posted, author.clientName)
        showMarks(session)
        return OutwardDone(
            message(if (parameters.isEmpty()) "done.post.general" else if (action.replyTo != null) "done.post.reply" else "done.post.inline", pr.id.number),
            BitBrainsLink.Item(posted),
            buildJsonObject { put("commentId", posted.commentId) },
        )
    }

    private suspend fun prepareThread(session: PullRequestSession, pr: PullRequest, action: OutwardAction.SetThreadResolved): Prepared {
        if (!offers(session.key.account).threadResolve) refuse("outward.thread.not.offered")
        val comment = loadedPart(session, SessionPart.COMMENTS) { session.comments.value.lastValue }
            .firstNotNullOfOrNull { (it as? ReviewComment.Published)?.comment?.takeIf { c -> c.id == action.commentId } }
            ?: refuse("drafts.comment.not.found", action.commentId)
        if (comment.deleted) refuse("drafts.comment.not.found", action.commentId)
        if (comment.parentId != null) refuse("outward.thread.not.root")
        if (comment.isResolved == action.resolved) refuse(if (action.resolved) "outward.thread.resolved.already" else "outward.thread.open.already")
        val shown = PromptSection(message("prompt.section.thread.text"), ToolOutput.clean(comment.content.raw), sent = false)
        return Prepared(listOf(message("prompt.param.thread") to action.commentId.toString()), listOf(shown), parts = setOf(SessionPart.COMMENTS)) {
            settle(if (action.resolved) session.resolveThread(action.commentId) else session.reopenThread(action.commentId))
            OutwardDone(
                message(if (action.resolved) "done.thread.resolved" else "done.thread.reopened", pr.id.number),
                BitBrainsLink.Item(comment.entityId),
            )
        }
    }

    private suspend fun prepareTask(session: PullRequestSession, pr: PullRequest, action: OutwardAction.SetTaskResolved): Prepared {
        val task = loadedPart(session, SessionPart.TASKS) { session.tasks.value.lastValue }
            .firstNotNullOfOrNull { (it as? ReviewTask.Published)?.task?.takeIf { t -> t.id == action.taskId } }
            ?: refuse("outward.task.not.found", action.taskId)
        if ((task.state == TaskState.RESOLVED) == action.resolved) refuse(if (action.resolved) "outward.task.resolved.already" else "outward.task.open.already")
        val shown = PromptSection(message("prompt.section.task.text"), ToolOutput.clean(task.content.raw), sent = false)
        return Prepared(listOf(message("prompt.param.task") to action.taskId.toString()), listOf(shown), parts = setOf(SessionPart.TASKS)) {
            settle(if (action.resolved) session.resolveTask(action.taskId) else session.reopenTask(action.taskId))
            OutwardDone(
                message(if (action.resolved) "done.task.resolved" else "done.task.reopened", pr.id.number),
                BitBrainsLink.Item(task.entityId),
            )
        }
    }

    /** The merge button's rules, from the same place, and the strategy chosen as the merge dialog chooses it. */
    private suspend fun prepareMerge(session: PullRequestSession, pr: PullRequest, action: OutwardAction.Merge, author: DraftAuthor.Agent): Prepared {
        val readiness: MergeReadiness = loadedPart(session, SessionPart.MERGE_READINESS) { session.mergeReadiness.value.lastValue }
        MergeRules.blocker(pr, readiness)?.let(::refuseMerge)
        val allowed = MergeRules.strategiesOf(pr)
        if (action.strategy != null && action.strategy !in allowed) refuse("outward.merge.strategy", allowed.joinToString(", ") { it.apiValue })
        val strategy = MergeRules.strategyOf(pr, action.strategy)
        // As in the merge dialog, a strategy that writes no merge commit sends no message.
        val mergeMessage = action.message?.takeIf { MergeRules.takesMessage(strategy) }?.let(::tidied)
        val close = action.closeSourceBranch ?: pr.closeSourceBranch
        val parameters = buildList {
            add(message("prompt.param.strategy") to strategy.apiValue)
            add(message("prompt.param.close.branch") to message(if (close) "prompt.yes" else "prompt.no"))
            // Each on its own line, so the name of one cannot read as the other.
            add(message("prompt.param.source.branch") to PromptModel.oneLine(pr.source.branch, PromptModel.MAX_VALUE))
            add(message("prompt.param.destination.branch") to PromptModel.oneLine(pr.destination.branch, PromptModel.MAX_VALUE))
            if (action.message != null && mergeMessage == null) add(message("prompt.param.message") to message("prompt.message.unused", strategy.apiValue))
        }
        return Prepared(parameters, listOfNotNull(mergeMessage?.let { sent("prompt.section.merge.message", it) }), parts = setOf(SessionPart.MERGE_READINESS), sameCommits = true) {
            inSlot(session, PullRequestActionKind.MERGE, author) { slot ->
                closing(session, slot, PullRequestState.MERGED, session.merge(strategy, mergeMessage, close))
            }
            val merged = message("done.merge", pr.id.number, strategy.apiValue)
            val kept = session.sourceBranchKept.value?.let { message("done.merge.branch.kept", ErrorText.message(it)) }
            OutwardDone(listOfNotNull(merged, kept).joinToString(" "), BitBrainsLink.PullRequest(pr.id))
        }
    }

    private fun refuseMerge(blocker: MergeBlocker): Nothing = when (blocker) {
        MergeBlocker.NotOpen -> refuse("outward.merge.not.open")
        MergeBlocker.ChangesRequested -> refuse("outward.merge.changes.requested")
        MergeBlocker.NotApproved -> refuse("outward.merge.not.approved")
        MergeBlocker.NoPermission -> refuse("outward.merge.no.permission")
        is MergeBlocker.CheckFails -> refuse("outward.merge.check.fails", blocker.check.kind.name)
    }

    /** Reads the comments again, so views showing them mark what the agent just made. */
    private suspend fun showMarks(session: PullRequestSession) {
        if (agentMade() != null) runCatching { session.refresh(setOf(SessionPart.COMMENTS), bypassCache = false) }
    }

    /** Waits for [part] of [session] and returns its value, refusing when it cannot be read. */
    private suspend fun <T> loadedPart(session: PullRequestSession, part: SessionPart, value: () -> T?): T {
        session.load(setOf(part))
        withTimeoutOrNull(waitMillis) { session.loaded(part) }
        return value() ?: refuse("workspace.timeout")
    }

    private fun settle(result: BitbucketResult<*>, slot: Slot? = null) {
        if (result is BitbucketResult.Failure) slot?.failed(result.error)
        if (result is BitbucketResult.Failure) refuse("outward.failed", ToolOutput.bitbucketSaid(result.error))
    }

    /**
     * Settles a merge or decline as the review views do. When it went through the pull request list is refreshed. When
     * it failed, it may still have gone through: the pull request is read again (and, for a merge whose outcome was not
     * known, Bitbucket is asked about its merge task). Done when it is now [expected]; refused when it is still open or
     * was closed another way; when that cannot be known yet the action slot stays taken, and is read again in the
     * background, so nothing else is sent meanwhile.
     */
    private suspend fun closing(session: PullRequestSession, slot: Slot?, expected: PullRequestState, result: BitbucketResult<*>) {
        if (result !is BitbucketResult.Failure) {
            refreshList()
            return
        }
        val error = result.error
        if (error.isAcceptedMerge) {
            // The server has the merge, and the pull request was read again already: there is nothing to settle.
            slot?.failed(error)
            refreshList()
            refuse("outward.merge.accepted")
        }
        if (error is BitbucketError.Network && error.neverSent) {
            slot?.failed(error)
            refuse("outward.never.sent", ToolOutput.bitbucketSaid(error))
        }
        val outcomeUnknown = error is BitbucketError.Unexpected && error.status == MERGE_OUTCOME_UNKNOWN_STATUS
        val askTask = expected == PullRequestState.MERGED && outcomeUnknown
        val outcome = try {
            settleClosing(session, expected, askTask)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            ClosingOutcome.Unreadable
        }
        when (outcome) {
            ClosingOutcome.WentThrough -> refreshList()
            is ClosingOutcome.StillOpen -> {
                slot?.failed(outcome.taskError ?: error)
                if (outcomeUnknown) refreshList()
                refuse("outward.failed", ToolOutput.bitbucketRefused(outcome.taskError ?: error))
            }
            ClosingOutcome.ClosedOtherwise -> {
                slot?.end = slot?.let { AgentActionEnd(it.holder, AgentOutcome.CLOSED_OTHERWISE) }
                refreshList()
                refuse("outward.closed.otherwise")
            }
            ClosingOutcome.StillMerging, ClosingOutcome.Unanswered, ClosingOutcome.Unreadable -> {
                if (outcome != ClosingOutcome.Unreadable) refreshList()
                slot?.settleLater = expected to askTask
                refuse("outward.failed.unclear", ToolOutput.bitbucketRefused(error))
            }
        }
    }

    private suspend fun refreshList() {
        try {
            listRefresh()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // The list shows the change at its next refresh.
        }
    }

    private fun actionName(action: OutwardAction): String = when (action) {
        is OutwardAction.PublishDrafts -> message("action.publish.drafts")
        is OutwardAction.PostComment -> message(if (action.replyTo != null) "action.post.reply" else if (action.anchor != null) "action.post.inline" else "action.post.comment")
        is OutwardAction.SetThreadResolved -> message(if (action.resolved) "action.resolve.thread" else "action.reopen.thread")
        is OutwardAction.SetTaskResolved -> message(if (action.resolved) "action.resolve.task" else "action.reopen.task")
        OutwardAction.Approve -> message("action.approve")
        OutwardAction.RequestChanges -> message("action.request.changes")
        is OutwardAction.Merge -> message("action.merge")
        is OutwardAction.Decline -> message("action.decline")
    }

    /** What an agent wants when it asks for [action]: "wants to ...". */
    private fun asks(action: OutwardAction): String = when (action) {
        is OutwardAction.PublishDrafts -> message("prompt.asks.publish.drafts", action.draftIds.size)
        is OutwardAction.PostComment -> message(if (action.replyTo != null) "prompt.asks.post.reply" else if (action.anchor != null) "prompt.asks.post.inline" else "prompt.asks.post.comment")
        is OutwardAction.SetThreadResolved -> message(if (action.resolved) "prompt.asks.resolve.thread" else "prompt.asks.reopen.thread")
        is OutwardAction.SetTaskResolved -> message(if (action.resolved) "prompt.asks.resolve.task" else "prompt.asks.reopen.task")
        OutwardAction.Approve -> message("prompt.asks.approve")
        OutwardAction.RequestChanges -> message("prompt.asks.request.changes")
        is OutwardAction.Merge -> message("prompt.asks.merge")
        is OutwardAction.Decline -> message("prompt.asks.decline")
    }

    private fun kindName(kind: DraftKind, asTask: Boolean = false) = message(if (kind == DraftKind.TASK || asTask) "prompt.kind.task" else "prompt.kind.comment")

    /** A text to be sent, shown under the heading [headingKey]: the text shown is the text sent. */
    private fun sent(headingKey: String, text: String) = PromptSection(message(headingKey), text, sent = true)

    /** [text] as [TextLayout] lays it out, which is what is shown and sent; refused when nothing is left. */
    private fun tidied(text: String): String = TextLayout.tidy(text).ifEmpty { refuse("outward.text.layout") }

    /** What a draft is and where it goes: a general comment, one on lines of a file, a reply, or a task. */
    private fun placeOf(draft: org.willcodes.bitbrains.core.drafts.Draft): String {
        val kind = kindName(draft.kind, draft.asTask)
        val anchor = draft.anchor
        val parent = draft.parent
        return when {
            anchor != null -> message("prompt.place.lines", kind, anchor.path, anchor.lines.start, anchor.lines.end, anchor.side.name.lowercase())
            parent is EntityId.Comment -> message("prompt.place.reply", kind, parent.commentId)
            parent is EntityId.Draft -> message("prompt.place.reply.draft", kind, parent.draftId.value)
            else -> message("prompt.place.general", kind)
        }
    }

    companion object {
        /** How long a prompt waits for the user before it counts as refused. */
        const val PROMPT_TIMEOUT_MILLIS: Long = 3 * 60_000L

        private const val SHORT_HASH = 12

        /** One prompt at a time across the IDE, so the user never has two agent prompts open. */
        private val PROMPTS = Mutex()

    }
}
