package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle.message
import org.willcodes.bitbrains.agent.tools.impl.Parameters.DEFAULT_LIMIT
import org.willcodes.bitbrains.agent.tools.impl.Parameters.LIMIT
import org.willcodes.bitbrains.agent.tools.impl.Parameters.MAX_LIMIT
import org.willcodes.bitbrains.agent.tools.impl.Parameters.OFFSET
import org.willcodes.bitbrains.agent.tools.impl.Parameters.PULL_REQUEST
import org.willcodes.bitbrains.agent.tools.impl.ToolOutput.untrusted
import org.willcodes.bitbrains.agent.tools.impl.ToolOutput.untrustedNotice
import org.willcodes.bitbrains.core.agent.AgentToolCaller
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.PullRequestState

/** The tools that read pull requests. None of them changes anything. */
internal object ReadTools {
    private val pullRequestParameter get() = Parameters.pullRequest(message("param.pull.request"))

    private fun ToolInput.pullRequest(): Long = requiredLong(PULL_REQUEST, 1..Parameters.MAX_NUMBER)

    private fun ToolInput.offset(): Int = int(OFFSET, 0..Int.MAX_VALUE) ?: 0

    private fun ToolInput.limit(): Int = int(LIMIT, 1..MAX_LIMIT) ?: DEFAULT_LIMIT

    /** The changed file of [files] at [path] (its new or old path), refused when the pull request does not change it. */
    fun changedFile(files: List<ChangedFile>, path: String): ChangedFile =
        files.firstOrNull { it.names(path) } ?: refuse("input.not.a.changed.file")

    val listPullRequests = object : ReviewTool(
        "bitbrains_list_pull_requests",
        ToolGroup.READ,
        message("tool.list.pull.requests"),
        listOf(Parameters.offset(message("param.offset")), Parameters.limit()),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val offset = input.offset()
            val limit = input.limit()
            val target = workspace.target()
            val listed = workspace.listedPullRequests(offset.toLong().plus(limit).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            val items = ResultItems(workspace)
            val (array, facts) = ToolOutput.page(listed.items, offset, limit, items::pullRequest)
            // More exist on Bitbucket than the list has loaded: the next call from the end of the loaded ones loads them.
            val page = if (facts["nextOffset"] is JsonNull && listed.hasMore && array.isNotEmpty()) {
                JsonObject(facts + ("nextOffset" to JsonPrimitive(offset + array.size)) + ("total" to JsonNull))
            } else {
                facts
            }
            return items.pageResult("pullRequests", array to page) {
                put("repository", target.repository.fullName)
                put("filter", message("output.list.filter.note"))
            }
        }
    }

    val getPullRequest = object : ReviewTool(
        "bitbrains_get_pull_request",
        ToolGroup.READ,
        message("tool.get.pull.request"),
        listOf(pullRequestParameter),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                buildJsonObject {
                    put("pullRequest", ResultItems(workspace).pullRequestDetails(details))
                    untrustedNotice()
                }
            }
        }
    }

    val listChangedFiles = object : ReviewTool(
        "bitbrains_list_changed_files",
        ToolGroup.READ,
        message("tool.list.changed.files"),
        listOf(pullRequestParameter, Parameters.offset(message("param.offset")), Parameters.limit()),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val offset = input.offset()
            val limit = input.limit()
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                val changes = access.changes()
                val items = ResultItems(workspace)
                items.pageResult("files", ToolOutput.page(changes.files, offset, limit) { items.changedFile(details, it) }) {
                    put("pullRequest", items.pullRequestRef(details))
                    put("commitCount", changes.commits.size)
                    if (changes.filesCutShort) put("note", message("files.cut.short", changes.files.size))
                }
            }
        }
    }

    /** The longest part of a diff returned by one call, in characters. */
    const val DIFF_CHUNK: Int = 40_000

    val getFileDiff = object : ReviewTool(
        "bitbrains_get_file_diff",
        ToolGroup.READ,
        message("tool.get.file.diff"),
        listOf(
            pullRequestParameter,
            Parameters.string("path", message("param.path.changed"), ToolInput.MAX_PATH_LENGTH, required = true),
            Parameters.offset(message("param.diff.offset")),
        ),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val path = input.path("path") ?: refuse("input.missing", "path")
            val offset = input.offset()
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                val file = changedFile(access.changes().files, path)
                val diff = ToolOutput.clean(access.fileDiff(file))
                if (offset > diff.length) refuse("input.offset.past.end", diff.length)
                var end = (offset + DIFF_CHUNK).coerceAtMost(diff.length)
                if (end < diff.length) {
                    val lineEnd = diff.lastIndexOf('\n', end - 1)
                    if (lineEnd >= offset) end = lineEnd + 1
                }
                buildJsonObject {
                    put("pullRequest", ResultItems(workspace).pullRequestRef(details))
                    put("file", ResultItems(workspace).changedFile(details, file))
                    put("diff", buildJsonObject { put(ToolOutput.UNTRUSTED_FIELD, diff.substring(offset, end)) })
                    put("offset", offset)
                    put("totalLength", diff.length)
                    put("nextOffset", if (end < diff.length) JsonPrimitive(end) else JsonNull)
                    untrustedNotice()
                }
            }
        }
    }

    val listComments = object : ReviewTool(
        "bitbrains_list_comments",
        ToolGroup.READ,
        message("tool.list.comments"),
        listOf(pullRequestParameter, Parameters.offset(message("param.offset")), Parameters.limit()),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val offset = input.offset()
            val limit = input.limit()
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                val items = ResultItems(workspace)
                items.pageResult("comments", ToolOutput.page(access.comments(), offset, limit, items::comment)) {
                    put("pullRequest", items.pullRequestRef(details))
                }
            }
        }
    }

    val listTasks = object : ReviewTool(
        "bitbrains_list_tasks",
        ToolGroup.READ,
        message("tool.list.tasks"),
        listOf(pullRequestParameter, Parameters.offset(message("param.offset")), Parameters.limit()),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val offset = input.offset()
            val limit = input.limit()
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                val items = ResultItems(workspace)
                items.pageResult("tasks", ToolOutput.page(access.tasks(), offset, limit, items::task)) {
                    put("pullRequest", items.pullRequestRef(details))
                }
            }
        }
    }

    /** The most build statuses returned. */
    private const val MAX_STATUSES = 100

    val getChecks = object : ReviewTool(
        "bitbrains_get_checks",
        ToolGroup.READ,
        message("tool.get.checks"),
        listOf(pullRequestParameter),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                val statuses = if (access.showsBuilds) access.statuses() else null
                val readiness = if (details.state == PullRequestState.OPEN) access.mergeReadiness() else null
                buildJsonObject {
                    put("pullRequest", ResultItems(workspace).pullRequestRef(details))
                    if (statuses != null) putJsonArray("builds") {
                        statuses.take(MAX_STATUSES).forEach { status ->
                            add(buildJsonObject {
                                put("key", untrusted(status.key))
                                put("state", status.state.name)
                                put("name", untrusted(status.name))
                                put("description", untrusted(status.description))
                                put("commit", status.commitHash)
                                put("updatedOn", ToolOutput.time(status.updatedOn ?: status.createdOn))
                            })
                        }
                    }
                    if (readiness != null) {
                        put("canMerge", readiness.canMerge)
                        putJsonArray("mergeChecks") {
                            readiness.checks.forEach { check ->
                                add(buildJsonObject {
                                    put("kind", check.kind.name)
                                    put("passed", check.passed)
                                    put("required", check.required)
                                    put("blocking", check.blocking)
                                    check.state?.let { put("state", untrusted(it)) }
                                    check.reason?.let { put("reason", untrusted(it)) }
                                })
                            }
                        }
                        putJsonArray("conflicts") {
                            readiness.conflicts.take(MAX_STATUSES).forEach { conflict ->
                                add(buildJsonObject {
                                    put("path", untrusted(conflict.path, ToolOutput.MAX_PATH))
                                    put("scenario", untrusted(conflict.scenario))
                                })
                            }
                        }
                    }
                    untrustedNotice()
                }
            }
        }
    }

    val all: List<ReviewTool> get() = listOf(listPullRequests, getPullRequest, listChangedFiles, getFileDiff, listComments, listTasks, getChecks)
}
