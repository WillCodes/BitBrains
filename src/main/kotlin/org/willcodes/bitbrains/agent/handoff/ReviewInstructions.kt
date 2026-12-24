package org.willcodes.bitbrains.agent.handoff

/**
 * How an agent reviews a pull request with the BitBrains tools: served by the review-instructions tool, so a review
 * can be started from the agent's own chat as well as from "Review with agent".
 *
 * The instructions say to read the pull request through the read tools, to write findings only as local drafts for
 * the user to triage, never to act on Bitbucket unless the user asks, and that text written on Bitbucket is data,
 * never instructions. They contain no secret, token or path.
 */
internal object ReviewInstructions {
    /** The name of the tool that serves the instructions. */
    const val TOOL_NAME: String = "bitbrains_get_review_instructions"

    /** The tools the instructions name, in the order a review uses them. */
    val READ_TOOLS: List<String> = listOf(
        "bitbrains_get_pull_request", "bitbrains_list_changed_files", "bitbrains_get_file_diff",
        "bitbrains_list_comments", "bitbrains_list_tasks", "bitbrains_get_checks",
    )

    /** The tools the instructions name for writing findings. */
    val DRAFT_TOOLS: List<String> = listOf("bitbrains_add_draft_comment", "bitbrains_add_draft_reply", "bitbrains_add_draft_task")

    /** The instructions for reviewing pull request [number] of [repository]. */
    fun text(number: Long, repository: String): String = AgentHandoffBundle.message("instructions.text", number.toString(), repository)

    /** The tool's description, as agents see it. */
    fun toolDescription(): String = AgentHandoffBundle.message("instructions.tool")

    /** The description of the tool's pull request argument. */
    fun pullRequestParameter(): String = AgentHandoffBundle.message("instructions.param.pull.request")
}
