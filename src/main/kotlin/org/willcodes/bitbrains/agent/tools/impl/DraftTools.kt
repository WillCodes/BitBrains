package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle.message
import org.willcodes.bitbrains.agent.tools.impl.Parameters.MAX_DRAFT_TEXT
import org.willcodes.bitbrains.agent.tools.impl.Parameters.MAX_ID
import org.willcodes.bitbrains.agent.tools.impl.Parameters.MAX_LINE
import org.willcodes.bitbrains.agent.tools.impl.Parameters.PULL_REQUEST
import org.willcodes.bitbrains.agent.tools.impl.ToolOutput.untrustedNotice
import org.willcodes.bitbrains.core.agent.AgentToolCaller
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftAuthor
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.LineRange
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.UnifiedDiff

/**
 * The tools that write local drafts. Every draft they add is marked as written by an agent; the user sees it marked in
 * every view and in draft triage, and only the user can publish it. They change and delete only agents' drafts.
 */
internal object DraftTools {
    private const val TEXT = "text"
    private const val PATH = "path"
    private const val LINE = "line"
    private const val END_LINE = "endLine"
    private const val SIDE = "side"
    private const val COMMENT_ID = "commentId"
    private const val DRAFT_ID = "draftId"

    /** The most lines one inline draft may cover. */
    const val MAX_LINES_COVERED: Int = 500

    /** The longest agent name kept with a draft. */
    private const val MAX_AGENT_NAME = 60

    private val pullRequestParameter get() = Parameters.pullRequest(message("param.pull.request"))
    private val textParameter get() = Parameters.string(TEXT, message("param.draft.text"), MAX_DRAFT_TEXT, required = true)

    private fun ToolInput.pullRequest(): Long = requiredLong(PULL_REQUEST, 1..Parameters.MAX_NUMBER)

    private fun ToolInput.text(): String = requiredText(TEXT, MAX_DRAFT_TEXT)

    /** The agent named by its client, reduced to a short plain name, as drafts record it. */
    fun author(caller: AgentToolCaller): DraftAuthor.Agent =
        DraftAuthor.Agent(caller.clientName?.let { ToolInput.shownName(it, MAX_AGENT_NAME) })

    private fun requireOpen(pr: PullRequest) {
        if (pr.state != PullRequestState.OPEN) refuse("drafts.closed", pr.id.number)
    }

    private fun result(workspace: ReviewWorkspace, pr: PullRequest, draft: Draft): JsonObject = buildJsonObject {
        val items = ResultItems(workspace)
        put("pullRequest", items.pullRequestRef(pr))
        put("draft", items.draft(draft))
        put("next", message("output.draft.next"))
        untrustedNotice()
    }

    /**
     * The comment a reply or task goes under, from `commentId` (a published comment) or `draftId` (a comment draft),
     * checked against the pull request's comments, or against the draft store for a draft, so a draft added a moment ago
     * is found; null when neither is given and [required] is false.
     */
    private suspend fun ToolInput.parent(access: PullRequestAccess, required: Boolean): EntityId? {
        val commentId = long(COMMENT_ID, 1..MAX_ID)
        val draftId = draftId(DRAFT_ID)
        if (commentId != null && draftId != null) refuse("input.one.parent")
        if (commentId == null && draftId == null) return if (required) refuse("input.parent.missing") else null
        if (commentId != null) {
            val comments = access.comments()
            val comment = comments.firstNotNullOfOrNull { (it as? ReviewComment.Published)?.comment?.takeIf { c -> c.id == commentId } }
            if (comment == null || comment.deleted) refuse("drafts.comment.not.found", commentId)
            return comment.entityId
        }
        val id = EntityId.Draft(access.id, draftId ?: refuse("input.parent.missing"))
        if (access.drafts.find(id)?.kind != DraftKind.COMMENT) refuse("drafts.parent.not.found")
        return id
    }

    val addComment = object : ReviewTool(
        "bitbrains_add_draft_comment",
        ToolGroup.DRAFT,
        message("tool.add.draft.comment"),
        listOf(
            pullRequestParameter,
            textParameter,
            Parameters.string(PATH, message("param.draft.path"), ToolInput.MAX_PATH_LENGTH),
            Parameters.integer(LINE, message("param.draft.line"), 1, MAX_LINE.toLong()),
            Parameters.integer(END_LINE, message("param.draft.end.line"), 1, MAX_LINE.toLong()),
            Parameters.side(SIDE, message("param.draft.side")),
        ),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val text = input.text()
            val path = input.path(PATH)
            val line = input.int(LINE, 1..MAX_LINE)
            val endLine = input.int(END_LINE, 1..MAX_LINE)
            val side = input.side(SIDE)
            if (path == null && (line != null || endLine != null || side != null)) refuse("input.position.without.path")
            if (path != null && line == null) refuse("input.missing", LINE)
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                requireOpen(details)
                val request = if (path == null || line == null) {
                    AgentDraftRequest(DraftKind.COMMENT, text)
                } else {
                    val anchor = checkedAnchor(access, path, line, endLine ?: line, side ?: DiffSide.NEW)
                    val base = details.source.commitHash ?: refuse("drafts.no.source.commit")
                    AgentDraftRequest(DraftKind.COMMENT, text, anchor = anchor, baseCommit = base)
                }
                result(workspace, details, access.drafts.add(request, author(caller)))
            }
        }
    }

    /** The anchor at lines [start] to [end] of [path] on [side], refused unless those lines are in the file's diff. */
    suspend fun checkedAnchor(access: PullRequestAccess, path: String, start: Int, end: Int, side: DiffSide): CommentAnchor {
        if (end < start) refuse("input.end.before.start")
        if (end - start >= MAX_LINES_COVERED) refuse("input.too.many.lines", MAX_LINES_COVERED)
        val file = ReadTools.changedFile(access.changes().files, path)
        val anchor = CommentAnchor(path, side, LineRange(start, end))
        if (!file.holds(anchor)) refuse("input.path.not.on.side")
        val parsed = UnifiedDiff.read(access.fileDiff(file)).files
            .firstOrNull { (if (side == DiffSide.NEW) it.newPath else it.oldPath) == path }
            ?: refuse("input.lines.not.in.diff")
        val inHunk = parsed.hunks.any { hunk ->
            val first = if (side == DiffSide.NEW) hunk.newStart else hunk.oldStart
            val count = if (side == DiffSide.NEW) hunk.newCount else hunk.oldCount
            count > 0 && start >= first && end <= first + count - 1
        }
        if (!inHunk) refuse("input.lines.not.in.diff")
        return anchor
    }

    val addReply = object : ReviewTool(
        "bitbrains_add_draft_reply",
        ToolGroup.DRAFT,
        message("tool.add.draft.reply"),
        listOf(
            pullRequestParameter,
            textParameter,
            Parameters.integer(COMMENT_ID, message("param.reply.comment"), 1, MAX_ID),
            Parameters.string(DRAFT_ID, message("param.reply.draft"), DRAFT_ID_LENGTH),
        ),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val text = input.text()
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                requireOpen(details)
                val parent = input.parent(access, required = true)
                result(workspace, details, access.drafts.add(AgentDraftRequest(DraftKind.COMMENT, text, parent = parent), author(caller)))
            }
        }
    }

    val addTask = object : ReviewTool(
        "bitbrains_add_draft_task",
        ToolGroup.DRAFT,
        message("tool.add.draft.task"),
        listOf(
            pullRequestParameter,
            textParameter,
            Parameters.integer(COMMENT_ID, message("param.task.comment"), 1, MAX_ID),
            Parameters.string(DRAFT_ID, message("param.task.draft"), DRAFT_ID_LENGTH),
        ),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val text = input.text()
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                requireOpen(details)
                val parent = input.parent(access, required = false)
                result(workspace, details, access.drafts.add(AgentDraftRequest(DraftKind.TASK, text, parent = parent), author(caller)))
            }
        }
    }

    val edit = object : ReviewTool(
        "bitbrains_edit_draft",
        ToolGroup.DRAFT,
        message("tool.edit.draft"),
        listOf(pullRequestParameter, Parameters.string(DRAFT_ID, message("param.own.draft"), DRAFT_ID_LENGTH, required = true), textParameter),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val draftId = input.requiredDraftId(DRAFT_ID)
            val text = input.text()
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                result(workspace, details, access.drafts.edit(EntityId.Draft(access.id, draftId), text))
            }
        }
    }

    val delete = object : ReviewTool(
        "bitbrains_delete_draft",
        ToolGroup.DRAFT,
        message("tool.delete.draft"),
        listOf(pullRequestParameter, Parameters.string(DRAFT_ID, message("param.own.draft"), DRAFT_ID_LENGTH, required = true)),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val draftId = input.requiredDraftId(DRAFT_ID)
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                access.drafts.discard(EntityId.Draft(access.id, draftId))
                buildJsonObject {
                    put("pullRequest", ResultItems(workspace).pullRequestRef(details))
                    put("deletedDraftId", draftId.value)
                }
            }
        }
    }

    private const val DRAFT_ID_LENGTH = 36

    val all: List<ReviewTool> get() = listOf(addComment, addReply, addTask, edit, delete)
}
