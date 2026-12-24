package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.willcodes.bitbrains.agent.handoff.ReviewInstructions
import org.willcodes.bitbrains.agent.tools.impl.ToolOutput.untrustedNotice
import org.willcodes.bitbrains.core.agent.AgentToolCaller

/**
 * The tool an agent calls first when asked to review a pull request: the instructions for the review and the pull
 * request itself, read like the other read tools, with text written on Bitbucket marked as such. Read only.
 */
internal object ReviewInstructionsTool {
    val getReviewInstructions = object : ReviewTool(
        ReviewInstructions.TOOL_NAME,
        ToolGroup.READ,
        ReviewInstructions.toolDescription(),
        listOf(Parameters.pullRequest(ReviewInstructions.pullRequestParameter())),
    ) {
        override suspend fun run(workspace: ReviewWorkspace, input: ToolInput, caller: AgentToolCaller): JsonObject {
            val number = input.requiredLong(Parameters.PULL_REQUEST, 1..Parameters.MAX_NUMBER)
            return workspace.withPullRequest(number) { access ->
                val details = access.details()
                buildJsonObject {
                    put("instructions", ReviewInstructions.text(details.id.number, details.id.repo.fullName))
                    putJsonArray("readTools") { ReviewInstructions.READ_TOOLS.forEach { add(JsonPrimitive(it)) } }
                    putJsonArray("draftTools") { ReviewInstructions.DRAFT_TOOLS.forEach { add(JsonPrimitive(it)) } }
                    put("pullRequest", ResultItems(workspace).pullRequestDetails(details))
                    untrustedNotice()
                }
            }
        }
    }

    val all: List<ReviewTool> get() = listOf(getReviewInstructions)
}
