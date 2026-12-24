package org.willcodes.bitbrains.agent.links.impl

import com.intellij.openapi.application.JBProtocolCommand
import org.willcodes.bitbrains.agent.links.AgentLinksBundle
import org.willcodes.bitbrains.agent.links.LinkOpener
import org.willcodes.bitbrains.core.links.LinkParseResult
import org.willcodes.bitbrains.core.links.LinkParser
import org.willcodes.bitbrains.core.links.LinkRejection
import org.willcodes.bitbrains.core.links.LinkText

/**
 * Handles `jetbrains://<product>/bitbrains/open?...`.
 *
 * The platform passes only the first path segment after the command as [execute]'s target and keeps the last value of a
 * repeated parameter, so neither extra segments nor repeated parameters can be refused here. A fragment is refused. A
 * refused link returns a sentence saying why, which the platform shows; it never repeats the link's values.
 */
public class LinkProtocolCommand : JBProtocolCommand(LinkText.PROTOCOL_COMMAND) {
    override suspend fun execute(target: String?, parameters: Map<String, String>, fragment: String?): String? {
        if (fragment != null) return rejected(LinkRejection.NOT_A_LINK)
        val result = try {
            LinkParser.getInstance().parse(target, parameters.mapValues { listOf(it.value) })
        } catch (_: RuntimeException) {
            LinkParseResult.Rejected(LinkRejection.NOT_A_LINK)
        }
        return when (result) {
            is LinkParseResult.Rejected -> rejected(result.reason)
            is LinkParseResult.Parsed -> {
                LinkOpener.getInstance().open(result.link, result.server)
                null
            }
        }
    }

    private fun rejected(reason: LinkRejection): String = AgentLinksBundle.message("link.rejected", reason.message())
}
