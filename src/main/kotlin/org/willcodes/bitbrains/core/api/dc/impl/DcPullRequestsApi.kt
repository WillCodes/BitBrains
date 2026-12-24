package org.willcodes.bitbrains.core.api.dc.impl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.willcodes.bitbrains.core.api.CoreApiBundle
import org.willcodes.bitbrains.core.api.MergeRequest
import org.willcodes.bitbrains.core.api.MergeStatus
import org.willcodes.bitbrains.core.api.MergeTask
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.PullRequestQuery
import org.willcodes.bitbrains.core.api.PullRequestUpdate
import org.willcodes.bitbrains.core.api.PullRequestsApi
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.UNSUPPORTED_FIELD
import org.willcodes.bitbrains.core.api.dc.impl.DcActivityFeed.Companion.changesReviewers
import org.willcodes.bitbrains.core.api.dc.impl.DcActivityFeed.Companion.isAction
import org.willcodes.bitbrains.core.api.unsupportedOperation
import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.BranchRef
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.MergeCheck
import org.willcodes.bitbrains.core.model.MergeCheckKind
import org.willcodes.bitbrains.core.model.MergeConflict
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.model.NewPullRequest
import org.willcodes.bitbrains.core.model.Participant
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.RefusedAction
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.map
import java.net.URI
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

/** The longest pages asked for per endpoint. */
internal object DcPageLimits {
    const val PULL_REQUESTS = 50
    const val ACTIVITY = 100
    const val COMMITS = 100
    const val CHANGES = 1000
    const val STATUSES = 100
    const val COMMENTS = 100
    const val TASKS = 100
    const val BRANCHES = 100
    const val REPOSITORIES = 100
    const val PROJECTS = 100
    const val USERS = 100
}

/** Writes the request shapes and reads the answers of the pull request endpoints of Bitbucket Data Center. */
internal class DcPullRequestsApi(private val client: DcRestClient, private val users: DcUsersApi) : PullRequestsApi {
    private val host get() = client.host
    private val mappers = DcMappers(client.host, client.state.userNames)

    override suspend fun list(repo: RepoRef, query: PullRequestQuery, page: PageRequest, options: ReadOptions): BitbucketResult<Page<PullRequest>> {
        val states = query.states.ifEmpty { PullRequestState.entries.toSet() }
        return client.readPage(page, DcPageLimits.PULL_REQUESTS, "GET /projects/{key}/repos/{repo}/pull-requests", options, first = { length ->
            host.api(*host.repo(repo), "pull-requests", query = listQuery(query, states) + ("limit" to length?.toString()))
        }) { element ->
            val dto = mappers.decode(DcPullRequestDto.serializer(), element)
            // A pull request from this repository into another one (listed by source branch) is not one of this repository's.
            val target = mappers.repoRef(dto.toRef?.repository)
            if (target != null && !target.sameAs(repo)) return@readPage null
            // Filters the server cannot apply exactly are applied here: several states, a second branch, title only.
            mappers.pullRequest(dto, repo).takeIf { pr -> matches(pr, query, states) }
        }
    }

    private fun listQuery(query: PullRequestQuery, states: Set<PullRequestState>): List<Pair<String, String?>> = buildList {
        add("state" to (states.singleOrNull()?.takeIf { it != PullRequestState.SUPERSEDED }?.name ?: "ALL"))
        when {
            query.sourceBranch != null -> {
                add("direction" to "OUTGOING")
                add("at" to ServerHost.branchRef(query.sourceBranch))
            }
            query.destinationBranch != null -> {
                add("direction" to "INCOMING")
                add("at" to ServerHost.branchRef(query.destinationBranch))
            }
        }
        var n = 0
        fun participant(user: String, role: String?) {
            n++
            add("username.$n" to participantName(user))
            role?.let { add("role.$n" to it) }
        }
        query.authorUuid?.let { participant(it, "AUTHOR") }
        query.reviewerUuid?.let { participant(it, "REVIEWER") }
        query.involvesUuid?.let { participant(it, null) }
        query.titleContains?.takeIf { it.isNotBlank() }?.let { add("filterText" to it) }
        query.draft?.let { add("draft" to it.toString()) }
        if (query.newestUpdatedFirst) add("order" to "NEWEST")
    }

    /**
     * The participant name a list filter takes for a user given by [User.uuid] (the slug). The list's `username.N`
     * parameter is documented as a user name; this is the one place to change if the server turns out to want
     * something else.
     */
    private fun participantName(uuid: String): String = users.userName(uuid)

    private fun matches(pr: PullRequest, query: PullRequestQuery, states: Set<PullRequestState>): Boolean {
        if (pr.state !in states) return false
        if (query.sourceBranch != null && pr.source.branch != query.sourceBranch) return false
        if (query.destinationBranch != null && pr.destination.branch != query.destinationBranch) return false
        val title = query.titleContains?.takeIf { it.isNotBlank() }
        if (title != null && !pr.title.contains(title, ignoreCase = true)) return false
        return true
    }

    override suspend fun get(id: PrId, options: ReadOptions): BitbucketResult<PullRequest> {
        val pr = when (val read = readPullRequest(id, options)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val (strategies, default) = when (val read = strategies(id.repo, options)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        return BitbucketResult.success(pr.copy(mergeStrategies = strategies, defaultMergeStrategy = default))
    }

    /** Reads the pull request alone, without the repository's merge settings. */
    suspend fun readPullRequest(id: PrId, options: ReadOptions): BitbucketResult<PullRequest> =
        client.readJson(singleRead(id), "GET /projects/{key}/repos/{repo}/pull-requests/{id}", options) { mappers.pullRequest(it, id.repo) }

    /**
     * The address of one pull request with its `properties` (comment and task counts, merge commit), which the server
     * leaves out of a single read unless asked for them with `withProperties`.
     */
    private fun singleRead(id: PrId): URI = host.api(*host.pr(id), query = listOf("withProperties" to "true"))

    private suspend fun readRaw(id: PrId): BitbucketResult<Pair<PullRequest, JsonObject>> =
        client.readJson(singleRead(id), "GET /projects/{key}/repos/{repo}/pull-requests/{id}", ReadOptions.FRESH) { element ->
            mappers.pullRequest(element, id.repo) to (element as? JsonObject ?: throw org.willcodes.bitbrains.core.api.impl.UnreadableResponse("pull request is not an object"))
        }

    /**
     * The merge strategies the repository's pull request settings enable, and their default. When the server does not
     * give the settings (a user may lack the permission) every strategy it knows is offered, with no default. When the
     * server could not be asked (no connection, too many requests, a server error, a refused token) that is a failure.
     */
    private suspend fun strategies(repo: RepoRef, options: ReadOptions): BitbucketResult<Pair<List<MergeStrategy>, MergeStrategy?>> {
        val read = client.readJson(host.api(*host.repo(repo), "settings", "pull-requests"), "GET /projects/{key}/repos/{repo}/settings/pull-requests", options) {
            mappers.strategies(it)
        }
        val error = (read as? BitbucketResult.Failure)?.error
        if (error is BitbucketError.Network || error is BitbucketError.RateLimited || error is BitbucketError.Server || error is BitbucketError.Unauthorized) {
            return BitbucketResult.failure(error)
        }
        return BitbucketResult.success((read as? BitbucketResult.Success)?.value ?: (MergeStrategy.entries to null))
    }

    override suspend fun create(repo: RepoRef, request: NewPullRequest): BitbucketResult<PullRequest> {
        val source = request.sourceRepo ?: repo
        val body = buildJsonObject {
            put("title", request.title)
            put("description", request.description)
            put("draft", request.draft)
            put("fromRef", refJson(request.sourceBranch, source))
            put("toRef", refJson(request.destinationBranch, repo))
            putJsonArray("reviewers") { request.reviewerUuids.forEach { add(reviewerJson(it)) } }
        }
        // The server has no "close the source branch" setting on a pull request; it is offered at merge instead.
        return client.writeJson("POST", host.api(*host.repo(repo), "pull-requests"), "POST /projects/{key}/repos/{repo}/pull-requests", body) {
            mappers.pullRequest(it, repo)
        }
    }

    private fun refJson(branch: String, repo: RepoRef): JsonObject = buildJsonObject {
        put("id", ServerHost.branchRef(branch))
        putJsonObject("repository") {
            put("slug", repo.slug)
            putJsonObject("project") { put("key", ServerHost.projectKey(repo.workspace)) }
        }
    }

    /**
     * A reviewer as a pull request write names one, for a user given by [User.uuid] (the slug). The server documents
     * reviewers by user name.
     */
    private fun reviewerJson(uuid: String): JsonObject = reviewerNamed(users.userName(uuid))

    private fun reviewerNamed(name: String): JsonObject = buildJsonObject { putJsonObject("user") { put("name", name) } }

    /** The reviewers of the pull request [raw] as a write names them: by exactly the names the server gave. */
    private fun unchangedReviewers(raw: JsonObject): List<JsonObject> =
        mappers.decode(DcPullRequestDto.serializer(), raw).reviewers.mapNotNull { it.user }.mapNotNull { it.name ?: it.slug }.map(::reviewerNamed)

    override suspend fun update(id: PrId, update: PullRequestUpdate): BitbucketResult<PullRequest> {
        // The server replaces the pull request as sent, so unchanged fields are sent as they are now, read afresh.
        val (current, raw) = when (val read = readRaw(id)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val version = update.revision ?: current.revision ?: return BitbucketResult.failure(BitbucketError.Unexpected())
        val body = buildJsonObject {
            put("version", version)
            put("title", update.title ?: current.title)
            put("description", update.description ?: current.description)
            put("draft", update.draft ?: current.draft)
            putJsonArray("reviewers") { (update.reviewerUuids?.map(::reviewerJson) ?: unchangedReviewers(raw)).forEach { add(it) } }
            val destination = update.destinationBranch
            if (destination != null) put("toRef", refJson(destination, id.repo)) else raw["toRef"]?.let { put("toRef", it) }
        }
        return client.writeJson("PUT", host.api(*host.pr(id)), "PUT /projects/{key}/repos/{repo}/pull-requests/{id}", body) { mappers.pullRequest(it, id.repo, known = current) }
    }

    override suspend fun approve(id: PrId): BitbucketResult<Participant> = setStatus(id, "APPROVED")

    override suspend fun requestChanges(id: PrId): BitbucketResult<Participant> = setStatus(id, "NEEDS_WORK")

    override suspend fun removeApproval(id: PrId): BitbucketResult<Unit> = withdraw(id, ReviewVerdict.APPROVED)

    override suspend fun removeChangeRequest(id: PrId): BitbucketResult<Unit> = withdraw(id, ReviewVerdict.CHANGES_REQUESTED)

    /**
     * Withdraws the current user's [verdict]. The server keeps one status per user, so the status is cleared only
     * while it is [verdict]: withdrawing an approval never clears a change request. `NotFound` when there was none.
     */
    private suspend fun withdraw(id: PrId, verdict: ReviewVerdict): BitbucketResult<Unit> {
        val me = when (val slug = users.mySlug()) {
            is BitbucketResult.Success -> slug.value
            is BitbucketResult.Failure -> return slug
        }
        val pr = when (val read = readPullRequest(id, ReadOptions.FRESH)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        if (pr.verdictOf(User(me, me)) != verdict) return BitbucketResult.failure(BitbucketError.NotFound())
        return setStatus(id, "UNAPPROVED", me).map { }
    }

    private suspend fun setStatus(id: PrId, status: String, knownSlug: String? = null): BitbucketResult<Participant> {
        val me = knownSlug ?: when (val slug = users.mySlug()) {
            is BitbucketResult.Success -> slug.value
            is BitbucketResult.Failure -> return slug
        }
        val body = buildJsonObject { put("status", status) }
        return client.writeJson("PUT", host.api(*host.pr(id, "participants", me)), "PUT /projects/{key}/repos/{repo}/pull-requests/{id}/participants/{user}", body) {
            mappers.participant(it)
        }
    }

    override suspend fun decline(id: PrId, reason: String?, revision: Int?): BitbucketResult<PullRequest> {
        val current = if (revision == null) {
            when (val read = readPullRequest(id, ReadOptions.FRESH)) {
                is BitbucketResult.Success -> read.value
                is BitbucketResult.Failure -> return read
            }
        } else {
            null
        }
        val version = revision ?: current?.revision ?: return BitbucketResult.failure(BitbucketError.Unexpected())
        val body = buildJsonObject {
            put("version", version)
            reason?.takeIf { it.isNotBlank() }?.let { put("comment", it) }
        }
        val url = host.api(*host.pr(id, "decline"), query = listOf("version" to version.toString()))
        return client.writeJson("POST", url, "POST /projects/{key}/repos/{repo}/pull-requests/{id}/decline", body) { mappers.pullRequest(it, id.repo, known = current) }
    }

    override suspend fun reopen(id: PrId, revision: Int?): BitbucketResult<PullRequest> {
        val current = when (val read = readPullRequest(id, ReadOptions.FRESH)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val version = revision ?: current.revision ?: return BitbucketResult.failure(BitbucketError.Unexpected())
        val body = buildJsonObject { put("version", version) }
        val url = host.api(*host.pr(id, "reopen"), query = listOf("version" to version.toString()))
        return client.writeJson("POST", url, "POST /projects/{key}/repos/{repo}/pull-requests/{id}/reopen", body) { mappers.pullRequest(it, id.repo, known = current) }
    }

    /**
     * Merges in one request, answered with the pull request. Only one whose state is merged counts as merged: it is
     * kept so that [mergeStatus] reads it once. Any other means the server took the merge and has not done it (it may
     * queue merges), so [mergeStatus] reads the pull request to tell; so it does when the answer is lost, because the
     * server finishes a merge nobody waits for any longer. Merges of large repositories take minutes, so this request
     * alone may take longer than others. Deleting the source branch is a separate request,
     * sent only once the pull request is merged; if it fails the merge still stands, and its status says why the
     * branch is still there.
     */
    override suspend fun merge(id: PrId, request: MergeRequest): BitbucketResult<MergeTask> {
        val current = if (request.revision == null || request.closeSourceBranch) {
            when (val read = readPullRequest(id, ReadOptions.FRESH)) {
                is BitbucketResult.Success -> read.value
                is BitbucketResult.Failure -> return read
            }
        } else {
            null
        }
        val version = request.revision ?: current?.revision ?: return BitbucketResult.failure(BitbucketError.Unexpected())
        val body = buildJsonObject {
            put("version", version)
            put("strategyId", request.strategy.serverId)
            request.message?.let {
                put("message", it)
                // Unless told not to, the server puts a subject line of its own above the message.
                put("autoSubject", false)
            }
        }
        val url = host.api(*host.pr(id, "merge"), query = listOf("version" to version.toString()))
        val merged = when (val result = client.writeJson("POST", url, "POST /projects/{key}/repos/{repo}/pull-requests/{id}/merge", body, timeout = MERGE_TIMEOUT) { mappers.pullRequest(it, id.repo, known = current) }.refusing(RefusedAction.MERGE)) {
            is BitbucketResult.Success -> result.value
            is BitbucketResult.Failure -> {
                if (!mayHaveHappened(result.error)) return mergedBefore(id, request, result.error) ?: result
                client.log.info("the answer to a merge was lost; reading the pull request instead")
                return BitbucketResult.success(unconfirmed(id, request, lostAt = client.nanoTime()))
            }
        }
        if (merged.state != PullRequestState.MERGED) {
            client.log.info("a merge was accepted, but the pull request is not merged yet")
            return BitbucketResult.success(unconfirmed(id, request))
        }
        val kept = if (request.closeSourceBranch && current != null) deleteSourceBranch(id.repo, current.source) else null
        client.state.mergesInDoubt.remove(id)
        return BitbucketResult.success(completed(id, merged, kept))
    }

    /**
     * The task of a merge that ended after its answer was lost, when a later [request] was refused with [error] because
     * of it: the pull request is merged, and its source branch was left alone. Null when there was no such merge or the
     * pull request is not merged.
     */
    private suspend fun mergedBefore(id: PrId, request: MergeRequest, error: BitbucketError): BitbucketResult<MergeTask>? {
        if (error !is BitbucketError.Conflict && error !is BitbucketError.Rejected) return null
        val closing = client.state.mergesInDoubt[id] ?: return null
        val pr = (readPullRequest(id, ReadOptions.FRESH) as? BitbucketResult.Success)?.value?.takeIf { it.state == PullRequestState.MERGED } ?: return null
        client.state.mergesInDoubt.remove(id)
        return BitbucketResult.success(completed(id, pr, if (closing || request.closeSourceBranch) branchLeftAlone() else null))
    }

    /** The task of a finished merge that left [merged], for [mergeStatus] to read once; [kept] says why its source branch is still there. */
    private fun completed(id: PrId, merged: PullRequest, kept: BitbucketError?): MergeTask {
        val taskId = "$COMPLETED_PREFIX${UUID.randomUUID()}"
        client.state.shared.completedMerges.put(taskId, merged)
        kept?.let { client.state.keptBranches[taskId] = it }
        return MergeTask(id, taskId)
    }

    private fun branchLeftAlone(): BitbucketError =
        BitbucketError.Rejected(fieldErrors = mapOf(UNSUPPORTED_FIELD to CoreApiBundle.message("branch.kept.merge.unconfirmed")))

    /** The task of a merge of [id] that the server did not confirm, for [mergeStatus] to follow. */
    private fun unconfirmed(id: PrId, request: MergeRequest, lostAt: Long? = null): MergeTask {
        val taskId = "$UNCONFIRMED_PREFIX${UUID.randomUUID()}"
        client.state.unconfirmedMerges[taskId] = UnconfirmedMerge(request.closeSourceBranch, lostAt)
        client.state.mergesInDoubt[id] = request.closeSourceBranch
        return MergeTask(id, taskId)
    }

    /** Whether a merge that failed with [error] may have been carried out all the same: the server did not refuse it. */
    private fun mayHaveHappened(error: BitbucketError): Boolean = when (error) {
        is BitbucketError.Network -> !error.neverSent
        is BitbucketError.Server -> true
        is BitbucketError.Unexpected -> error.status !in 300..499
        else -> false
    }

    /**
     * How a merge the server did not confirm stands, by the pull request as it is now. When it was merged after all, a
     * source branch that was to be deleted is said to be kept: it may have moved on since, so it is left alone.
     * When the answer was lost, a pull request that is still open a while later was not merged, and the task is forgotten.
     */
    private suspend fun unconfirmedStatus(task: MergeTask, merge: UnconfirmedMerge): BitbucketResult<MergeStatus> {
        val pr = (readPullRequest(task.pullRequest, ReadOptions.FRESH) as? BitbucketResult.Success)?.value
        if (pr == null || pr.state == PullRequestState.OPEN) {
            val lostAt = merge.lostAt ?: return BitbucketResult.success(MergeStatus.Accepted)
            if (pr == null || client.nanoTime() - lostAt < LOST_MERGE_SETTLES.inWholeNanoseconds) return BitbucketResult.success(MergeStatus.Unanswered)
            client.state.unconfirmedMerges.remove(task.taskId)
            return BitbucketResult.failure(BitbucketError.NotFound())
        }
        client.state.unconfirmedMerges.remove(task.taskId)
        client.state.mergesInDoubt.remove(task.pullRequest)
        if (pr.state != PullRequestState.MERGED) return BitbucketResult.success(MergeStatus.Failed(BitbucketError.Rejected()))
        val kept = if (merge.closesSourceBranch) branchLeftAlone() else null
        return BitbucketResult.success(MergeStatus.Merged(pr, kept))
    }

    /**
     * Deletes [source]'s branch of [repo], only while it is still at the commit read before the merge (`endPoint`), so
     * commits pushed since are never lost with it. A branch of another repository (a fork) is left alone, and so is
     * one whose commit is unknown. Returns why the branch is still there, or null when it is gone. The request body's
     * form is documented only loosely; this is the one place that writes it.
     */
    private suspend fun deleteSourceBranch(repo: RepoRef, source: BranchRef): BitbucketError? {
        val head = source.commitHash?.takeIf { it.length == FULL_HASH_LENGTH }
        val error = when {
            !source.repository.sameAs(repo) -> unsupportedOperation()
            head == null -> BitbucketError.Unexpected()
            else -> {
                val body = buildJsonObject {
                    put("name", ServerHost.branchRef(source.branch))
                    put("endPoint", head)
                    put("dryRun", false)
                }
                val sent = client.writeUnit("DELETE", host.group("branch-utils", *host.repo(repo), "branches"), "DELETE /branch-utils/projects/{key}/repos/{repo}/branches", body)
                (sent as? BitbucketResult.Failure)?.error
            }
        }
        if (error != null) client.log.info("the source branch was not deleted after the merge: ${error.javaClass.simpleName}")
        return error
    }

    override suspend fun mergeStatus(task: MergeTask): BitbucketResult<MergeStatus> {
        client.state.unconfirmedMerges[task.taskId]?.let { return unconfirmedStatus(task, it) }
        val merged = client.state.shared.completedMerges.take(task.taskId) ?: return BitbucketResult.failure(BitbucketError.NotFound())
        return BitbucketResult.success(MergeStatus.Merged(merged, client.state.keptBranches.remove(task.taskId)))
    }

    override suspend fun mergeabilityChecks(id: PrId, options: ReadOptions): BitbucketResult<List<MergeCheck>> {
        val result = client.readJson(host.api(*host.pr(id, "merge")), "GET /projects/{key}/repos/{repo}/pull-requests/{id}/merge", options) { mappers.mergeChecks(it) }
        // The server refuses the check for a pull request that is no longer open: that is the failed state check.
        val error = (result as? BitbucketResult.Failure)?.error
        if (error is BitbucketError.Rejected && !error.isLocalRefusal) {
            return BitbucketResult.success(
                listOf(
                    MergeCheck(
                        kind = MergeCheckKind.PULL_REQUEST_STATE,
                        apiType = MergeCheckKind.PULL_REQUEST_STATE.apiType,
                        passed = false,
                        required = true,
                        blocking = true,
                        reason = error.serverMessage,
                    ),
                ),
            )
        }
        return result
    }

    override suspend fun conflicts(id: PrId, options: ReadOptions): BitbucketResult<List<MergeConflict>> =
        readChanged(id, options) { mappers.conflict(it) }.map { it.values }

    /**
     * The whole activity as one page, because what an entry means depends on others: the server names the source head
     * and the reviewers only where they change. Each update gets the source head and destination commit it left the
     * pull request with, and, when the feed has reviewer changes, the reviewers as of then. An update the server gives no detail for is
     * also reported as an [ActivityEvent.Other], so it shows although nothing about it can be compared. A feed longer than
     * is read ends with an [ActivityEvent.EarlierLeftOut] at the time of its oldest entry.
     */
    override suspend fun activity(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ActivityEvent>> {
        if (page.cursor != null) return BitbucketResult.success(Page(emptyList()))
        val feed = when (val read = DcActivityFeed.read(client, mappers, id, options)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val events = feed.entries.map { entry -> entry to mapped { mappers.activity(entry, id) }.let { (it as? BitbucketResult.Success)?.value } }
        val reviewersChange = feed.entries.any { it.changesReviewers }
        val headMissing = events.any { (entry, event) -> event is ActivityEvent.Updated && feed.isAfterLastPush(entry) && feed.headAt(entry) == null }
        val current = if (reviewersChange || headMissing) (readPullRequest(id, options) as? BitbucketResult.Success)?.value else null
        val reviewers = if (reviewersChange && current != null) feed.reviewersFrom(current.reviewers.map { it.uuid }.toSet()) else emptyMap()
        val values = events.flatMap { (entry, event) ->
            if (event !is ActivityEvent.Updated) return@flatMap listOfNotNull(event)
            val head = event.sourceCommit ?: feed.headAt(entry) ?: current?.source?.commitHash?.takeIf { feed.isAfterLastPush(entry) }
            val update = event.copy(sourceCommit = head, destinationCommit = event.destinationCommit ?: feed.targetAt(entry), reviewers = reviewers[entry])
            val shows = !entry.isAction("UPDATED") || (entry.changesReviewers && reviewers[entry] != null)
            if (shows) listOf(update) else listOf(update, ActivityEvent.Other(event.date, "UPDATED"))
        }
        val leftOut = values.takeIf { feed.cutShort }?.minOfOrNull { it.date }?.let(ActivityEvent::EarlierLeftOut)
        return BitbucketResult.success(Page(values + listOfNotNull(leftOut), requests = feed.requests + if (reviewersChange || headMissing) 1 else 0))
    }

    override suspend fun commits(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<Commit>> =
        client.readPage(page, DcPageLimits.COMMITS, "GET /projects/{key}/repos/{repo}/pull-requests/{id}/commits", options, first = { length ->
            host.api(*host.pr(id, "commits"), query = listOf("limit" to length?.toString()))
        }) { mappers.commit(it) }

    /**
     * The whole diff as text, or the diffs of [paths] joined. When a path pair is a renamed file's old and new path,
     * one diff is read for the pair so the rename shows; a path alone shows as it is on its own.
     */
    override suspend fun diff(id: PrId, paths: List<String>, options: ReadOptions): BitbucketResult<String> {
        if (paths.isEmpty()) {
            val url = host.api(*host.repo(id.repo), "pull-requests", "${id.number}.diff")
            return client.readDiff(url, "GET /projects/{key}/repos/{repo}/pull-requests/{id}.diff", options)
        }
        if (paths.size > MAX_JOINED_PATHS) return tooManyPaths(client.log, paths.size)
        val renames = if (paths.size > 1) {
            when (val changes = readChanges(id, options)) {
                is BitbucketResult.Success -> changes.value.filter { it.oldPath != null && it.newPath != null && it.oldPath != it.newPath }
                is BitbucketResult.Failure -> return changes
            }
        } else {
            emptyList()
        }
        val parts = mutableListOf<Pair<String, String?>>()
        val left = paths.toMutableList()
        for (rename in renames) {
            val old = rename.oldPath ?: continue
            val new = rename.newPath ?: continue
            if (old in left && new in left) {
                left -= old
                left -= new
                parts += new to old
            }
        }
        left.forEach { parts += it to null }
        val texts = StringBuilder()
        for ((path, srcPath) in parts) {
            val segments = host.pathSegments(path) ?: return BitbucketResult.failure(BitbucketError.Unexpected())
            val url = host.api(*host.pr(id, "diff", *segments), query = listOf("srcPath" to srcPath))
            when (val text = client.readDiff(url, "GET /projects/{key}/repos/{repo}/pull-requests/{id}/diff/{path}", options)) {
                is BitbucketResult.Success -> texts.append(text.value).also { if (text.value.isNotEmpty() && !text.value.endsWith("\n")) it.append('\n') }
                is BitbucketResult.Failure -> return text
            }
        }
        return BitbucketResult.success(texts.toString())
    }

    override suspend fun diffstat(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ChangedFile>> =
        readChanged(id, options) { mappers.changedFile(it) }

    /** The pull request's changes, which the server gives in one answer only, whatever page is asked for. */
    private suspend fun <T> readChanged(id: PrId, options: ReadOptions, map: (JsonElement) -> T?): BitbucketResult<Page<T>> =
        client.readSinglePage(DcPageLimits.CHANGES, "GET /projects/{key}/repos/{repo}/pull-requests/{id}/changes", options, first = { length ->
            host.api(*host.pr(id, "changes"), query = listOf("limit" to length?.toString()))
        }, item = map)

    /** The changed files of the pull request, up to the server's limit. */
    suspend fun readChanges(id: PrId, options: ReadOptions): BitbucketResult<List<ChangedFile>> =
        readChanged(id, options) { mappers.changedFile(it) }.map { it.values }

    /**
     * The build statuses of the pull request's source head. The server keeps them per commit, so the pull request is
     * read first for its head, which counts as one more request of the page.
     */
    override suspend fun statuses(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<BuildStatus>> {
        val head = when (val read = readPullRequest(id, options)) {
            is BitbucketResult.Success -> read.value.source.commitHash ?: return BitbucketResult.success(Page(emptyList()))
            is BitbucketResult.Failure -> return read
        }
        return client.readPage(page, DcPageLimits.STATUSES, "GET /build-status/commits/{commit}", options, first = { length ->
            host.group("build-status", "commits", head, query = listOf("limit" to length?.toString()))
        }) { mappers.buildStatus(it, head) }.map { it.copy(requests = it.requests + 1) }
    }

    private companion object {
        const val COMPLETED_PREFIX = "completed-"
        const val UNCONFIRMED_PREFIX = "unconfirmed-"

        /** How long the merge request may take; a proxy in front of the server may still cut it off sooner. */
        val MERGE_TIMEOUT = 5.minutes

        /**
         * How long after its answer was lost a merge may still turn an open pull request into a merged one: the time a
         * server gives each step of a merge unless it is set up otherwise.
         */
        val LOST_MERGE_SETTLES = 5.minutes
        const val FULL_HASH_LENGTH = 40
    }
}

/** Whether two references name the same repository, whatever the case of their project key and slug. */
private fun org.willcodes.bitbrains.core.model.RepoRef.sameAs(other: org.willcodes.bitbrains.core.model.RepoRef): Boolean =
    workspace.equals(other.workspace, ignoreCase = true) && slug.equals(other.slug, ignoreCase = true)
