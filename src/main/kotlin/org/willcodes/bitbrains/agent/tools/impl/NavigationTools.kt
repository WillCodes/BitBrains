package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle.message
import org.willcodes.bitbrains.agent.tools.impl.Parameters.MAX_ID
import org.willcodes.bitbrains.agent.tools.impl.Parameters.MAX_LINE
import org.willcodes.bitbrains.agent.tools.impl.Parameters.PULL_REQUEST
import org.willcodes.bitbrains.core.agent.AgentToolCaller
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.NavigationOutcome
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId

/** The tool that opens a place of a review in the IDE. It only navigates; nothing changes. */
internal object NavigationTools {
    private const val PATH = "path"
    private const val LINE = "line"
    private const val SIDE = "side"
    private const val COMMENT_ID = "commentId"
    private const val TASK_ID = "taskId"
    private const val DRAFT_ID = "draftId"

    val open = object : ReviewTool(
        "bitbrains_open_in_ide",
        ToolGroup.NAVIGATION,
        message("tool.open.in.ide"),
        listOf(
            Parameters.pullRequest(message("param.pull.request")),
            Parameters.string(PATH, message("param.open.path"), ToolInput.MAX_PATH_LENGTH),
            Parameters.integer(LINE, message("param.open.line"), 1, MAX_LINE.toLong()),
            Parameters.side(SIDE, message("param.draft.side")),
            Parameters.integer(COMMENT_ID, message("param.open.comment"), 1, MAX_ID),
            Parameters.integer(TASK_ID, message("param.open.task"), 1, MAX_ID),
            Parameters.string(DRAFT_ID, message("param.open.draft"), 36),
        ),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.requiredLong(PULL_REQUEST, 1..Parameters.MAX_NUMBER)
            val path = input.path(PATH)
            val line = input.int(LINE, 1..MAX_LINE)
            val side = input.side(SIDE)
            val commentId = input.long(COMMENT_ID, 1..MAX_ID)
            val taskId = input.long(TASK_ID, 1..MAX_ID)
            val draftId = input.draftId(DRAFT_ID)
            if (listOf(path, commentId, taskId, draftId).count { it != null } > 1) refuse("input.one.place")
            if (path == null && (line != null || side != null)) refuse("input.position.without.path")
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                val pr = details.id
                val link = when {
                    path != null -> {
                        ReadTools.changedFile(access.changes().files, path)
                        BitBrainsLink.FilePosition(pr, path, line, side ?: DiffSide.NEW)
                    }
                    commentId != null -> BitBrainsLink.Item(EntityId.Comment(pr, commentId))
                    taskId != null -> BitBrainsLink.Item(EntityId.Task(pr, taskId))
                    draftId != null -> BitBrainsLink.Item(EntityId.Draft(pr, draftId))
                    else -> BitBrainsLink.PullRequest(pr)
                }
                val outcome = workspace.open(link)
                buildJsonObject {
                    put("pullRequest", ResultItems(workspace).pullRequestRef(details))
                    put("outcome", outcome.name)
                    put("message", outcomeMessage(outcome))
                    put("link", workspace.link(link))
                }
            }
        }
    }

    private fun outcomeMessage(outcome: NavigationOutcome): String = when (outcome) {
        NavigationOutcome.OPENED -> message("output.open.opened")
        NavigationOutcome.OPENED_ITEM_MISSING -> message("output.open.missing")
        NavigationOutcome.SIGN_IN_NEEDED -> message("output.open.sign.in")
        NavigationOutcome.NOT_THIS_PROJECT -> message("output.open.not.this.project")
    }

    val all: List<ReviewTool> get() = listOf(open)
}
