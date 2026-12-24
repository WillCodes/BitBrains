package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.willcodes.bitbrains.agent.tools.impl.ToolOutput.time
import org.willcodes.bitbrains.agent.tools.impl.ToolOutput.untrusted
import org.willcodes.bitbrains.agent.tools.impl.ToolOutput.user
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.ReviewTask
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.PullRequest

/** How each kind of item appears in tool results; every item carries a link the agent can give the user. */
internal class ResultItems(private val workspace: ReviewWorkspace) {
    private fun JsonObjectBuilder.link(link: BitBrainsLink) = put("link", workspace.link(link))

    fun pullRequest(pr: PullRequest): JsonObject = buildJsonObject {
        put("number", pr.id.number)
        put("repository", pr.id.repo.fullName)
        link(BitBrainsLink.PullRequest(pr.id))
        put("title", untrusted(pr.title))
        put("author", user(pr.author))
        put("state", pr.state.name)
        put("draft", pr.draft)
        put("sourceBranch", untrusted(pr.source.branch))
        put("destinationBranch", untrusted(pr.destination.branch))
        put("commentCount", pr.commentCount)
        put("openTaskCount", pr.taskCount)
        put("updatedOn", time(pr.updatedOn))
    }

    fun pullRequestDetails(pr: PullRequest): JsonObject = buildJsonObject {
        pullRequest(pr).forEach { (key, value) -> put(key, value) }
        put("description", untrusted(pr.description, ToolOutput.MAX_DESCRIPTION))
        put("createdOn", time(pr.createdOn))
        // A fork is named by its owner, not by the target repository's people.
        put("sourceRepository", if (pr.source.repository == pr.id.repo) JsonPrimitive(pr.source.repository.fullName) else untrusted(pr.source.repository.fullName, ToolOutput.MAX_PATH))
        put("fromFork", pr.isFromFork)
        put("sourceCommit", pr.source.commitHash?.let(::JsonPrimitive) ?: JsonNull)
        put("destinationCommit", pr.destination.commitHash?.let(::JsonPrimitive) ?: JsonNull)
        putJsonArray("reviewers") {
            pr.reviewers.forEach { reviewer ->
                add(buildJsonObject {
                    put("user", user(reviewer))
                    put("verdict", pr.verdictOf(reviewer).name)
                })
            }
        }
        putJsonArray("participants") {
            pr.participants.forEach { participant ->
                add(buildJsonObject {
                    put("user", user(participant.user))
                    put("role", participant.role.name)
                    put("verdict", participant.verdict.name)
                })
            }
        }
        put("closedBy", user(pr.closedBy))
        pr.reason?.takeIf { it.isNotBlank() }?.let { put("closeReason", untrusted(it)) }
        pr.mergeCommitHash?.let { put("mergeCommit", it) }
    }

    fun changedFile(pr: PullRequest, file: ChangedFile): JsonObject = buildJsonObject {
        put("status", file.status.name)
        put("oldPath", file.oldPath?.let { untrusted(it, ToolOutput.MAX_PATH) } ?: JsonNull)
        put("newPath", file.newPath?.let { untrusted(it, ToolOutput.MAX_PATH) } ?: JsonNull)
        file.linesAdded?.let { put("linesAdded", it) }
        file.linesRemoved?.let { put("linesRemoved", it) }
        if (file.path.isNotBlank()) link(BitBrainsLink.FilePosition(pr.id, file.path, side = if (file.newPath == null) DiffSide.OLD else DiffSide.NEW))
    }

    fun comment(item: ReviewComment): JsonObject = when (item) {
        is ReviewComment.Published -> publishedComment(item.comment)
        is ReviewComment.Drafted -> draft(item.draft)
    }

    private fun publishedComment(comment: Comment): JsonObject = buildJsonObject {
        put("commentId", comment.id)
        put("isDraft", false)
        link(BitBrainsLink.Item(comment.entityId))
        put("author", user(comment.author))
        put("createdOn", time(comment.createdOn))
        comment.updatedOn?.let { put("updatedOn", time(it)) }
        comment.parentId?.let { put("replyTo", buildJsonObject { put("commentId", it) }) }
        comment.anchor?.let { put("position", anchor(it)) }
        comment.filePath?.let { put("file", untrusted(it, ToolOutput.MAX_PATH)) }
        if (comment.outdated) put("outdated", true)
        if (comment.isResolved) put("resolved", true)
        if (comment.pending) put("pendingOnBitbucket", true)
        if (comment.deleted) put("deleted", true) else put("text", untrusted(comment.content.raw, ToolOutput.MAX_ITEM_TEXT))
    }

    fun task(item: ReviewTask): JsonObject = when (item) {
        is ReviewTask.Published -> publishedTask(item.task)
        is ReviewTask.Drafted -> draft(item.draft)
    }

    private fun publishedTask(task: PrTask): JsonObject = buildJsonObject {
        put("taskId", task.id)
        put("isDraft", false)
        link(BitBrainsLink.Item(task.entityId))
        put("state", task.state.name)
        put("creator", user(task.creator))
        put("createdOn", time(task.createdOn))
        task.commentId?.let { put("onComment", buildJsonObject { put("commentId", it) }) }
        if (task.pending) put("pendingOnBitbucket", true)
        put("text", untrusted(task.content.raw, ToolOutput.MAX_ITEM_TEXT))
    }

    /** A local draft, comment or task; [Draft.author] says whether an agent wrote it. */
    fun draft(draft: Draft): JsonObject = buildJsonObject {
        put("draftId", draft.id.value)
        put("isDraft", true)
        put("kind", draft.kind.name)
        // Published, this comment becomes a task itself.
        if (draft.asTask) put("becomesTask", true)
        link(BitBrainsLink.Item(draft.entityId))
        put("writtenBy", if (draft.author is DraftAuthor.Agent) "AGENT" else "USER")
        put("createdOn", time(draft.createdAt))
        draft.parent?.let { put(if (draft.kind == DraftKind.TASK) "onComment" else "replyTo", parent(it)) }
        draft.anchor?.let { put("position", anchor(it)) }
        put("positionStatus", draft.anchorStatus.name)
        put("triage", draft.triage.name)
        put("text", untrusted(draft.text, ToolOutput.MAX_ITEM_TEXT))
    }

    private fun parent(id: EntityId): JsonObject = buildJsonObject {
        when (id) {
            is EntityId.Comment -> put("commentId", id.commentId)
            is EntityId.Draft -> put("draftId", id.draftId.value)
            is EntityId.Task -> put("taskId", id.taskId)
            is EntityId.PullRequest -> put("pullRequest", id.pr.number)
        }
    }

    private fun anchor(anchor: CommentAnchor): JsonObject = buildJsonObject {
        put("path", untrusted(anchor.path, ToolOutput.MAX_PATH))
        put("side", anchor.side.name.lowercase())
        put("line", anchor.lines.start)
        put("endLine", anchor.lines.end)
    }

    /** The parts of a page result: the items under [field], the paging facts and the notice about untrusted text. */
    fun pageResult(field: String, page: Pair<JsonArray, JsonObject>, extra: JsonObjectBuilder.() -> Unit = {}): JsonObject =
        buildJsonObject {
            extra()
            put(field, page.first)
            put("page", page.second)
            with(ToolOutput) { untrustedNotice() }
        }

    /** A short object naming a pull request, for results about one. */
    fun pullRequestRef(pr: PullRequest): JsonObject = pullRequestRef(pr.id)

    /** [pullRequestRef] for one that may not be readable now. */
    fun pullRequestRef(id: PrId): JsonObject = buildJsonObject {
        put("number", id.number)
        put("repository", id.repo.fullName)
        link(BitBrainsLink.PullRequest(id))
    }
}
