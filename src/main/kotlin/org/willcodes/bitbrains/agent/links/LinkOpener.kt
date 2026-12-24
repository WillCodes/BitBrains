package org.willcodes.bitbrains.agent.links

import com.intellij.openapi.components.service
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.model.ServerAddress

/**
 * Follows links that arrive from outside the IDE (a browser, an agent's chat, the operating system). An application
 * service.
 *
 * The link is taken to the open project that shows its repository; when none does, the user is told. Following a
 * link only navigates: it never changes review state, sends nothing to Bitbucket and never opens or clones a project.
 */
internal interface LinkOpener {
    /**
     * Starts following [link], to a place on [server], and returns at once; safe to call from any thread, including
     * the built-in server's.
     */
    fun open(link: BitBrainsLink, server: ServerAddress = ServerAddress.Cloud)

    companion object {
        fun getInstance(): LinkOpener = service()
    }
}
