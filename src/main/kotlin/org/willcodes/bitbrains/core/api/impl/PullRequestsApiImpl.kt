package org.willcodes.bitbrains.core.api.impl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.willcodes.bitbrains.core.api.MergeRequest
import org.willcodes.bitbrains.core.api.MergeStatus
import org.willcodes.bitbrains.core.api.MergeTask
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.PullRequestQuery
import org.willcodes.bitbrains.core.api.PullRequestUpdate
import org.willcodes.bitbrains.core.api.PullRequestsApi
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.unsupportedOperation
import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.MergeCheck
import org.willcodes.bitbrains.core.model.MergeConflict
import org.willcodes.bitbrains.core.model.NewPullRequest
import org.willcodes.bitbrains.core.model.Participant
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.map
import java.net.URI
import java.util.UUID

/** Page length maximums Bitbucket enforces per endpoint (a larger value is answered with 400). */
internal object PageLimits {
    const val PULL_REQUESTS = 50
    const val COMMENTS = 100
    const val TASKS = 1000
    const val ACTIVITY = 50
    const val COMMITS = 100
    const val DIFFSTAT = 5000
    const val STATUSES = 100
    const val CONFLICTS = 500
    const val BRANCHES = 100
    const val REPOSITORIES = 100
    const val MEMBERS = 100
    const val WORKSPACES = 100
    const val REVIEWERS = 100
    const val PIPELINE_STEPS = 100
    const val TEST_CASES = 100
}

/** Path segments shared by the endpoint implementations. */
internal fun repoSegments(repo: RepoRef): Array<String> = arrayOf("repositories", repo.workspace, repo.slug)

internal fun prSegments(id: PrId, vararg rest: String): Array<String> =
    arrayOf(*repoSegments(id.repo), "pullrequests", id.number.toString(), *rest)

internal fun pageLength(length: Int?): Pair<String, String?> = "pagelen" to length?.toString()

/** Quotes [value] as a string literal of Bitbucket's query language. */
internal fun bbqlString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

internal class PullRequestsApiImpl(private val client: RestClient) : PullRequestsApi {
    override suspend fun list(repo: RepoRef, query: PullRequestQuery, page: PageRequest, options: ReadOptions): BitbucketResult<Page<PullRequest>> =
        client.readPage(page, PageLimits.PULL_REQUESTS, "GET /repositories/{repo}/pullrequests", options, first = { length ->
            val parameters = mutableListOf<Pair<String, String?>>()
            statesOf(query).forEach { parameters += "state" to it.name }
            parameters += "q" to queryText(query)
            if (query.newestUpdatedFirst) parameters += "sort" to "-updated_on"
            parameters += "fields" to "+values.reviewers,+values.participants"
            parameters += pageLength(length)
            ApiHost.url(*repoSegments(repo), "pullrequests", query = parameters)
        }) { Mappers.pullRequest(it, repo) }

    private fun queryText(query: PullRequestQuery): String? {
        val terms = buildList {
            query.authorUuid?.let { add("author.uuid=${bbqlString(it)}") }
            query.reviewerUuid?.let { add("reviewers.uuid=${bbqlString(it)}") }
            query.involvesUuid?.let { uuid ->
                val user = bbqlString(uuid)
                add("(author.uuid=$user OR reviewers.uuid=$user OR participants.user.uuid=$user)")
            }
            query.sourceBranch?.let { add("source.branch.name=${bbqlString(it)}") }
            query.destinationBranch?.let { add("destination.branch.name=${bbqlString(it)}") }
            query.titleContains?.takeIf { it.isNotBlank() }?.let { add("title~${bbqlString(it)}") }
            query.draft?.let { add("draft=$it") }
        }
        if (terms.isEmpty()) return null
        // With a query, Bitbucket ignores the `state` parameters, so the states are repeated inside the query.
        val states = statesOf(query)
        val stateText = states.joinToString(" OR ") { "state=${bbqlString(it.name)}" }
        val stateTerm = if (states.size == 1) stateText else "($stateText)"
        return (listOf(stateTerm) + terms).joinToString(" AND ")
    }

    /** The states to ask for: an empty set filters nothing, and Bitbucket would otherwise list only open ones. */
    private fun statesOf(query: PullRequestQuery): List<PullRequestState> =
        query.states.ifEmpty { PullRequestState.entries.toSet() }.sortedBy { it.ordinal }

    override suspend fun get(id: PrId, options: ReadOptions): BitbucketResult<PullRequest> =
        client.readJson(ApiHost.url(*prSegments(id), query = DETAIL_FIELDS), "GET /repositories/{repo}/pullrequests/{id}", options) { Mappers.pullRequest(it, id.repo) }

    override suspend fun create(repo: RepoRef, request: NewPullRequest): BitbucketResult<PullRequest> {
        val body = buildJsonObject {
            put("title", request.title)
            put("description", request.description)
            putJsonObject("source") {
                putJsonObject("branch") { put("name", request.sourceBranch) }
                request.sourceRepo?.takeIf { it != repo }?.let { putJsonObject("repository") { put("full_name", it.fullName) } }
            }
            putJsonObject("destination") { putJsonObject("branch") { put("name", request.destinationBranch) } }
            putJsonArray("reviewers") { request.reviewerUuids.forEach { add(buildJsonObject { put("uuid", it) }) } }
            put("close_source_branch", request.closeSourceBranch)
            put("draft", request.draft)
        }
        return client.writeJson("POST", ApiHost.url(*repoSegments(repo), "pullrequests"), "POST /repositories/{repo}/pullrequests", body) {
            Mappers.pullRequest(it, repo)
        }
    }

    override suspend fun update(id: PrId, update: PullRequestUpdate): BitbucketResult<PullRequest> {
        val body = buildJsonObject {
            update.title?.let { put("title", it) }
            update.description?.let { put("description", it) }
            update.reviewerUuids?.let { uuids -> putJsonArray("reviewers") { uuids.forEach { add(buildJsonObject { put("uuid", it) }) } } }
            update.draft?.let { put("draft", it) }
            update.destinationBranch?.let { branch -> putJsonObject("destination") { putJsonObject("branch") { put("name", branch) } } }
        }
        return client.writeJson("PUT", ApiHost.url(*prSegments(id)), "PUT /repositories/{repo}/pullrequests/{id}", body) {
            Mappers.pullRequest(it, id.repo)
        }
    }

    override suspend fun approve(id: PrId): BitbucketResult<Participant> = participantAction(id, "approve")

    override suspend fun removeApproval(id: PrId): BitbucketResult<Unit> =
        client.writeUnit("DELETE", ApiHost.url(*prSegments(id, "approve")), "DELETE /repositories/{repo}/pullrequests/{id}/approve")

    override suspend fun requestChanges(id: PrId): BitbucketResult<Participant> = participantAction(id, "request-changes")

    override suspend fun removeChangeRequest(id: PrId): BitbucketResult<Unit> =
        client.writeUnit("DELETE", ApiHost.url(*prSegments(id, "request-changes")), "DELETE /repositories/{repo}/pullrequests/{id}/request-changes")

    private suspend fun participantAction(id: PrId, action: String): BitbucketResult<Participant> =
        client.writeJson("POST", ApiHost.url(*prSegments(id, action)), "POST /repositories/{repo}/pullrequests/{id}/$action", null) {
            Mappers.participant(it) ?: throw UnreadableResponse("participant without user")
        }

    // Bitbucket Cloud does not number pull request versions, so the revision is not sent.
    override suspend fun decline(id: PrId, reason: String?, revision: Int?): BitbucketResult<PullRequest> {
        val body = reason?.takeIf { it.isNotBlank() }?.let { buildJsonObject { put("reason", it) } }
        return client.writeJson("POST", ApiHost.url(*prSegments(id, "decline")), "POST /repositories/{repo}/pullrequests/{id}/decline", body) {
            Mappers.pullRequest(it, id.repo)
        }
    }

    override suspend fun merge(id: PrId, request: MergeRequest): BitbucketResult<MergeTask> {
        if (!request.strategy.onCloud) return BitbucketResult.failure(unsupportedOperation())
        val body = buildJsonObject {
            put("type", "pullrequest")
            put("merge_strategy", request.strategy.apiValue)
            request.message?.let { put("message", it) }
            put("close_source_branch", request.closeSourceBranch)
        }
        val url = ApiHost.url(*prSegments(id, "merge"), query = listOf("async" to "true"))
        val reply = when (val result = client.write("POST", url, "POST /repositories/{repo}/pullrequests/{id}/merge", body)) {
            is BitbucketResult.Success -> result.value
            is BitbucketResult.Failure -> return result
        }
        if (reply.status == 200) {
            // Bitbucket finished the merge at once and answered with the merged pull request.
            return client.decodeReply(reply) { Mappers.pullRequest(it, id.repo) }.map { merged ->
                val taskId = "$COMPLETED_PREFIX${UUID.randomUUID()}"
                client.completedMerges.put(taskId, merged)
                MergeTask(id, taskId)
            }
        }
        val taskId = reply.header("Location")?.let(ApiHost::parse)?.takeIf(ApiHost::isApiUrl)
            ?.let { taskIdIn(it, id) }
            ?: return BitbucketResult.failure(BitbucketError.Unexpected(reply.status))
        return BitbucketResult.success(MergeTask(id, taskId))
    }

    /**
     * The task id from a task-status URL of the pull request [id]: any API path ending in
     * `/pullrequests/{number}/merge/task-status/{task}`, since Bitbucket may name the repository differently.
     */
    private fun taskIdIn(location: URI, id: PrId): String? {
        val segments = (location.path ?: return null).split('/')
        val n = segments.size
        if (n < 5) return null
        val matches = segments[n - 5] == "pullrequests" && segments[n - 4] == id.number.toString() &&
            segments[n - 3] == "merge" && segments[n - 2] == "task-status"
        return segments[n - 1].takeIf { matches && TASK_ID.matches(it) }
    }

    override suspend fun mergeStatus(task: MergeTask): BitbucketResult<MergeStatus> {
        if (task.taskId.startsWith(COMPLETED_PREFIX)) {
            // A merge Bitbucket finished at once: its outcome is read once, from any client of the account.
            val merged = client.completedMerges.take(task.taskId) ?: return BitbucketResult.failure(BitbucketError.NotFound())
            return BitbucketResult.success(MergeStatus.Merged(merged))
        }
        val url = ApiHost.url(*prSegments(task.pullRequest, "merge", "task-status", task.taskId))
        val status = client.readJson(url, "GET /repositories/{repo}/pullrequests/{id}/merge/task-status/{task}", ReadOptions.FRESH) { element ->
            val dto = Mappers.decode(MergeTaskStatusDto.serializer(), element)
            when (dto.taskStatus?.uppercase()) {
                "PENDING", "IN_PROGRESS", "QUEUED" -> MergeStatus.Pending
                "SUCCESS" -> {
                    val result = dto.mergeResult as? JsonObject ?: throw UnreadableResponse("merge result missing")
                    MergeStatus.Merged(Mappers.pullRequest(result, task.pullRequest.repo))
                }
                else -> {
                    val message = dto.error?.let { ErrorBody.fromJson(buildJsonObject { put("error", it) }).message }
                    MergeStatus.Failed(BitbucketError.Rejected(message))
                }
            }
        }
        // A finished merge changes the pull request, its checks and the repository's lists.
        if (status is BitbucketResult.Success && status.value !is MergeStatus.Pending) client.invalidate(ApiHost.url(*prSegments(task.pullRequest)))
        return status
    }

    private companion object {
        const val COMPLETED_PREFIX = "completed-"
        val TASK_ID = Regex("""[A-Za-z0-9{}_-][A-Za-z0-9{}._-]{0,127}""")
    }

    override suspend fun mergeabilityChecks(id: PrId, options: ReadOptions): BitbucketResult<List<MergeCheck>> =
        client.readJson(ApiHost.url(*prSegments(id, "mergeability", "checks")), "GET /repositories/{repo}/pullrequests/{id}/mergeability/checks", options) { element ->
            val values = (element as? JsonObject)?.get("values") as? JsonArray ?: throw UnreadableResponse("checks without values")
            values.map(Mappers::mergeCheck)
        }

    override suspend fun conflicts(id: PrId, options: ReadOptions): BitbucketResult<List<MergeConflict>> =
        client.readAll(PageLimits.CONFLICTS, "GET /repositories/{repo}/pullrequests/{id}/conflicts", options, first = { length ->
            ApiHost.url(*prSegments(id, "conflicts"), query = listOf(pageLength(length)))
        }, item = Mappers::conflict)

    override suspend fun activity(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ActivityEvent>> =
        client.readPage(page, PageLimits.ACTIVITY, "GET /repositories/{repo}/pullrequests/{id}/activity", options, first = { length ->
            ApiHost.url(*prSegments(id, "activity"), query = listOf(pageLength(length)))
        }) { Mappers.activity(it, id) }

    override suspend fun commits(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<Commit>> =
        client.readPage(page, PageLimits.COMMITS, "GET /repositories/{repo}/pullrequests/{id}/commits", options, first = { length ->
            ApiHost.url(*prSegments(id, "commits"), query = listOf(pageLength(length)))
        }, item = Mappers::commit)

    override suspend fun diff(id: PrId, paths: List<String>, options: ReadOptions): BitbucketResult<String> =
        client.readText(ApiHost.url(*prSegments(id, "diff"), query = paths.map { "path" to it }), "GET /repositories/{repo}/pullrequests/{id}/diff", options)

    override suspend fun diffstat(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ChangedFile>> =
        client.readPage(page, PageLimits.DIFFSTAT, "GET /repositories/{repo}/pullrequests/{id}/diffstat", options, first = { length ->
            ApiHost.url(*prSegments(id, "diffstat"), query = listOf(pageLength(length)))
        }, item = Mappers::changedFile)

    override suspend fun statuses(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<BuildStatus>> =
        client.readPage(page, PageLimits.STATUSES, "GET /repositories/{repo}/pullrequests/{id}/statuses", options, first = { length ->
            ApiHost.url(*prSegments(id, "statuses"), query = listOf(pageLength(length)))
        }, item = Mappers::buildStatus)
}

/**
 * Asks for the target branch's merge strategies along with everything a pull request normally carries: Bitbucket
 * leaves them out unless named.
 */
private val DETAIL_FIELDS: List<Pair<String, String?>> =
    listOf("fields" to "+destination.branch.merge_strategies,+destination.branch.default_merge_strategy")
