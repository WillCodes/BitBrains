package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle.message
import org.willcodes.bitbrains.agent.tools.impl.Parameters.MAX_DRAFT_TEXT
import org.willcodes.bitbrains.agent.tools.impl.Parameters.MAX_ID
import org.willcodes.bitbrains.agent.tools.impl.Parameters.MAX_LINE
import org.willcodes.bitbrains.agent.tools.impl.Parameters.PULL_REQUEST
import org.willcodes.bitbrains.core.agent.AgentToolCaller
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.MergeStrategy
import org.willcodes.bitbrains.core.settings.OutwardTool

/**
 * The tools that act on Bitbucket. Each is off until the user enables it, and each goes through the outward gateway,
 * which checks its setting again, asks the user unless they chose not to be asked, and tells them what was done.
 * These tools only read and check their arguments; the action itself is the gateway's.
 */
internal object OutwardTools {
    private const val TEXT = "text"
    private const val PATH = "path"
    private const val LINE = "line"
    private const val END_LINE = "endLine"
    private const val SIDE = "side"
    private const val REPLY_TO = "replyTo"
    private const val COMMENT_ID = "commentId"
    private const val TASK_ID = "taskId"
    private const val DRAFT_IDS = "draftIds"
    private const val STRATEGY = "strategy"
    private const val MESSAGE = "message"
    private const val CLOSE_SOURCE_BRANCH = "closeSourceBranch"
    private const val REASON = "reason"

    /** The most drafts one call publishes. */
    const val MAX_DRAFTS: Int = 50

    /** The longest merge message or decline reason. */
    const val MAX_MESSAGE: Int = 2_000

    private val pullRequestParameter get() = Parameters.pullRequest(message("param.pull.request"))

    private fun ToolInput.pullRequest(): Long = requiredLong(PULL_REQUEST, 1..Parameters.MAX_NUMBER)

    private abstract class Outward(name: String, tool: OutwardTool, description: String, parameters: List<ToolParameter>) :
        ReviewTool(name, ToolGroup.OUTWARD, description, listOf(pullRequestParameter) + parameters, tool) {
        abstract suspend fun action(access: PullRequestAccess, input: ToolInput): OutwardAction

        /** Outward tools run only with the outward workspace. */
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject = refuse("outward.unavailable")

        override suspend fun runIn(workspace: OutwardWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.pullRequest()
            val tool = requireNotNull(outwardTool)
            return workspace.withOutwardPullRequest(number) { access ->
                val done = access.act(tool, action(access, input), caller)
                buildJsonObject {
                    // Not read again: a read that fails now would hide what was done.
                    put("pullRequest", ResultItems(workspace).pullRequestRef(access.id))
                    put("done", done.summary)
                    put("link", workspace.link(done.link))
                    done.details.forEach { (key, value) -> put(key, value) }
                }
            }
        }
    }

    val publishDrafts: ReviewTool = object : Outward(
        "bitbrains_publish_drafts",
        OutwardTool.PUBLISH_DRAFTS,
        message("tool.publish.drafts"),
        listOf(Parameters.strings(DRAFT_IDS, message("param.publish.drafts"), MAX_DRAFTS, 36, required = true)),
    ) {
        override suspend fun action(access: PullRequestAccess, input: ToolInput): OutwardAction =
            OutwardAction.PublishDrafts(input.draftIds(DRAFT_IDS, MAX_DRAFTS) ?: refuse("input.missing", DRAFT_IDS))
    }

    val postComment: ReviewTool = object : Outward(
        "bitbrains_post_comment",
        OutwardTool.POST_COMMENT,
        message("tool.post.comment"),
        listOf(
            Parameters.string(TEXT, message("param.post.text"), MAX_DRAFT_TEXT, required = true),
            Parameters.string(PATH, message("param.draft.path"), ToolInput.MAX_PATH_LENGTH),
            Parameters.integer(LINE, message("param.draft.line"), 1, MAX_LINE.toLong()),
            Parameters.integer(END_LINE, message("param.draft.end.line"), 1, MAX_LINE.toLong()),
            Parameters.side(SIDE, message("param.draft.side")),
            Parameters.integer(REPLY_TO, message("param.post.reply.to"), 1, MAX_ID),
        ),
    ) {
        override suspend fun action(access: PullRequestAccess, input: ToolInput): OutwardAction {
            val text = input.requiredText(TEXT, MAX_DRAFT_TEXT)
            val path = input.path(PATH)
            val line = input.int(LINE, 1..MAX_LINE)
            val endLine = input.int(END_LINE, 1..MAX_LINE)
            val side = input.side(SIDE)
            val replyTo = input.long(REPLY_TO, 1..MAX_ID)
            if (path == null && (line != null || endLine != null || side != null)) refuse("input.position.without.path")
            if (path != null && line == null) refuse("input.missing", LINE)
            if (path != null && replyTo != null) refuse("input.reply.has.position")
            if (replyTo != null) {
                val parent = access.comments().firstNotNullOfOrNull { (it as? ReviewComment.Published)?.comment?.takeIf { c -> c.id == replyTo } }
                if (parent == null || parent.deleted) refuse("drafts.comment.not.found", replyTo)
                return OutwardAction.PostComment(text, replyTo = replyTo)
            }
            if (path == null || line == null) return OutwardAction.PostComment(text)
            val anchor = DraftTools.checkedAnchor(access, path, line, endLine ?: line, side ?: DiffSide.NEW)
            val base = access.details().source.commitHash ?: refuse("drafts.no.source.commit")
            return OutwardAction.PostComment(text, anchor, base)
        }
    }

    private fun threadTool(name: String, resolved: Boolean) = object : Outward(
        name,
        OutwardTool.RESOLVE_THREAD,
        message(if (resolved) "tool.resolve.thread" else "tool.reopen.thread"),
        listOf(Parameters.integer(COMMENT_ID, message("param.thread"), 1, MAX_ID, required = true)),
    ) {
        override suspend fun action(access: PullRequestAccess, input: ToolInput): OutwardAction =
            OutwardAction.SetThreadResolved(input.requiredLong(COMMENT_ID, 1..MAX_ID), resolved)
    }

    private fun taskTool(name: String, resolved: Boolean) = object : Outward(
        name,
        OutwardTool.RESOLVE_TASK,
        message(if (resolved) "tool.resolve.task" else "tool.reopen.task"),
        listOf(Parameters.integer(TASK_ID, message("param.task"), 1, MAX_ID, required = true)),
    ) {
        override suspend fun action(access: PullRequestAccess, input: ToolInput): OutwardAction =
            OutwardAction.SetTaskResolved(input.requiredLong(TASK_ID, 1..MAX_ID), resolved)
    }

    val resolveThread: ReviewTool = threadTool("bitbrains_resolve_thread", resolved = true)
    val reopenThread: ReviewTool = threadTool("bitbrains_reopen_thread", resolved = false)
    val resolveTask: ReviewTool = taskTool("bitbrains_resolve_task", resolved = true)
    val reopenTask: ReviewTool = taskTool("bitbrains_reopen_task", resolved = false)

    val approve: ReviewTool = object : Outward("bitbrains_approve", OutwardTool.APPROVE, message("tool.approve"), emptyList()) {
        override suspend fun action(access: PullRequestAccess, input: ToolInput): OutwardAction = OutwardAction.Approve
    }

    val requestChanges: ReviewTool = object : Outward("bitbrains_request_changes", OutwardTool.REQUEST_CHANGES, message("tool.request.changes"), emptyList()) {
        override suspend fun action(access: PullRequestAccess, input: ToolInput): OutwardAction = OutwardAction.RequestChanges
    }

    val merge: ReviewTool = object : Outward(
        "bitbrains_merge",
        OutwardTool.MERGE,
        message("tool.merge"),
        listOf(
            Parameters.choice(STRATEGY, message("param.merge.strategy"), MergeStrategy.entries.map { it.apiValue }),
            Parameters.string(MESSAGE, message("param.merge.message"), MAX_MESSAGE),
            Parameters.boolean(CLOSE_SOURCE_BRANCH, message("param.merge.close.branch")),
        ),
    ) {
        override suspend fun action(access: PullRequestAccess, input: ToolInput): OutwardAction = OutwardAction.Merge(
            input.choice(STRATEGY, MergeStrategy.entries.map { it.apiValue })?.let { name -> MergeStrategy.entries.first { it.apiValue == name } },
            input.text(MESSAGE, MAX_MESSAGE),
            input.boolean(CLOSE_SOURCE_BRANCH),
        )
    }

    val decline: ReviewTool = object : Outward(
        "bitbrains_decline",
        OutwardTool.DECLINE,
        message("tool.decline"),
        listOf(Parameters.string(REASON, message("param.decline.reason"), MAX_MESSAGE)),
    ) {
        override suspend fun action(access: PullRequestAccess, input: ToolInput): OutwardAction = OutwardAction.Decline(input.text(REASON, MAX_MESSAGE))
    }

    val all: List<ReviewTool>
        get() = listOf(publishDrafts, postComment, resolveThread, reopenThread, resolveTask, reopenTask, approve, requestChanges, merge, decline)
}
