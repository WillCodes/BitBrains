package org.willcodes.bitbrains.agent.links.impl

import org.willcodes.bitbrains.agent.links.LinkOpener
import org.willcodes.bitbrains.core.links.InIdeLinks
import org.willcodes.bitbrains.core.links.LinkParseResult
import org.willcodes.bitbrains.core.links.LinkParser

/** Follows a link the parser accepts through the [LinkOpener], as links from outside the IDE are followed. */
internal class OpenerInIdeLinks : InIdeLinks {
    override fun follow(address: String): Boolean {
        val parsed = LinkParser.getInstance().parseUrl(address) as? LinkParseResult.Parsed ?: return false
        LinkOpener.getInstance().open(parsed.link, parsed.server)
        return true
    }
}