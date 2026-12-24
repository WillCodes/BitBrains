package org.willcodes.bitbrains.agent.handoff

import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.LinkFormatter
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.settings.BitBrainsSettings

/**
 * The request "Review with agent" hands to an agent: the user's own template from the settings, or the built-in
 * one, with its placeholders filled in.
 *
 * Only the pull request's number, repository and link are filled in. Nothing written on Bitbucket (title,
 * description, comments) goes into the request: it would reach the agent as the user's own words. The agent reads
 * those through the tools, where they are marked as written by other people.
 */
internal object ReviewPrompt {
    /** The placeholder for the pull request's number. */
    const val NUMBER: String = "{number}"

    /** The placeholder for the link that opens the pull request in this IDE. */
    const val LINK: String = "{link}"

    /** The placeholder for the repository, as `workspace/repository`. */
    const val REPOSITORY: String = "{repository}"

    private val PLACEHOLDER = Regex("""\{(number|link|repository)}""")

    /** The built-in template. */
    fun defaultTemplate(): String = AgentHandoffBundle.message("prompt.default", NUMBER, LINK, REPOSITORY, ReviewInstructions.TOOL_NAME)

    /** The template in use: the user's own from the settings, or the built-in one. */
    fun template(): String = BitBrainsSettings.getInstance().current.reviewPrompt?.takeIf { it.isNotBlank() } ?: defaultTemplate()

    /** What to store for [text] typed in the settings: null (the built-in template) when it is blank or the same. */
    fun toStored(text: String): String? = text.takeIf { it.isNotBlank() && it.trim() != defaultTemplate().trim() }

    /**
     * [template] with each known placeholder replaced by [pr]'s value and [link]. Placeholders are replaced in one
     * pass, so a value is never read again as a placeholder; any other text in braces is left as it is.
     */
    fun fill(template: String, pr: PrId, link: String): String = PLACEHOLDER.replace(template) { match ->
        when (match.groupValues[1]) {
            "number" -> pr.number.toString()
            "link" -> link
            else -> pr.repo.fullName
        }
    }

    /** The request for [pr] on [server] from the current template, with the link in the form chosen in the settings. */
    fun build(pr: PrId, server: ServerAddress = ServerAddress.Cloud): String = fill(template(), pr, LinkFormatter.getInstance().format(BitBrainsLink.PullRequest(pr), server))
}
