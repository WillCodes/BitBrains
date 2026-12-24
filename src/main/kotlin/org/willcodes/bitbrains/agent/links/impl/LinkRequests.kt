package org.willcodes.bitbrains.agent.links.impl

import io.netty.handler.codec.http.HttpResponseStatus
import org.willcodes.bitbrains.agent.links.AgentLinksBundle
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.LinkParseResult
import org.willcodes.bitbrains.core.links.LinkParser
import org.willcodes.bitbrains.core.links.LinkRejection
import org.willcodes.bitbrains.core.links.LinkText
import org.willcodes.bitbrains.core.model.ServerAddress

/** What the built-in server answers to a link request, and the link to follow when it is one. */
internal data class LinkResponse(val status: HttpResponseStatus, val contentType: String, val body: String, val link: BitBrainsLink? = null, val server: ServerAddress = ServerAddress.Cloud)

/**
 * Answers requests under the links path of the built-in server. Only `GET` of a valid link is followed. The answer
 * never contains a value of the request and is the same whichever project (if any) the link is for, so a web page
 * cannot learn which repositories are open.
 */
internal object LinkRequests {
    private const val TEXT = "text/plain; charset=utf-8"
    private const val HTML = "text/html; charset=utf-8"

    /**
     * The answer to a request with [method] for [uri] as sent (path and query, still encoded). The request is read with
     * the same grammar as a link given as text ([LinkParser.parseUrl]); nothing in it can make this throw, and a request
     * that cannot be decoded is refused as not a link. [opened] says whether a person opened the address; a request a
     * page made on its own ([isOpened]) is refused.
     */
    fun respond(parser: LinkParser, method: String, uri: String, opened: Boolean = true): LinkResponse {
        if (method != "GET") return text(HttpResponseStatus.METHOD_NOT_ALLOWED, AgentLinksBundle.message("http.method.not.allowed"))
        if (!opened) return text(HttpResponseStatus.FORBIDDEN, AgentLinksBundle.message("http.not.opened"))
        if (uri.length > LinkText.MAX_LINK_LENGTH) return text(HttpResponseStatus.REQUEST_URI_TOO_LONG, AgentLinksBundle.message("http.too.long"))
        if (!uri.startsWith("/${LinkText.HTTP_PREFIX}/")) return text(HttpResponseStatus.NOT_FOUND, AgentLinksBundle.message("http.not.found"))
        val result = try {
            parser.parseUrl("http://localhost$uri")
        } catch (_: RuntimeException) {
            LinkParseResult.Rejected(LinkRejection.NOT_A_LINK)
        }
        return when (result) {
            is LinkParseResult.Rejected -> text(HttpResponseStatus.BAD_REQUEST, AgentLinksBundle.message("link.rejected", result.reason.message()))
            is LinkParseResult.Parsed -> LinkResponse(HttpResponseStatus.OK, HTML, openedPage(), result.link, result.server)
        }
    }

    /**
     * Whether a request is a page being opened in a tab, by the `Sec-Fetch-Dest` and `Sec-Fetch-Mode` values it came
     * with. Browsers send both and no page can change them, so an image, a frame or a script a web page loads by itself
     * is told apart from a link that was clicked. Anything that sends neither, such as a terminal, is taken as opened.
     * A page loaded ahead of time, in case it is opened, is not opened yet: its `Sec-Purpose` ([purposes]) says prefetch.
     */
    fun isOpened(destinations: List<String>, modes: List<String>, purposes: List<String> = emptyList()): Boolean =
        purposes.none { it.contains("prefetch", ignoreCase = true) } &&
            destinations.all { it.trim().equals("document", ignoreCase = true) } && modes.all { it.trim().equals("navigate", ignoreCase = true) }

    private fun text(status: HttpResponseStatus, body: String) = LinkResponse(status, TEXT, body)

    /** A static page saying the link went to the IDE; its only text comes from the bundle, escaped. */
    private fun openedPage(): String {
        val title = escape(AgentLinksBundle.message("http.opened.title"))
        val text = escape(AgentLinksBundle.message("http.opened.text"))
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>$title</title></head>" +
            "<body style=\"font-family: sans-serif\"><p>$text</p></body></html>"
    }

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
