package org.willcodes.bitbrains.core.links.impl

import com.intellij.openapi.components.service
import org.jetbrains.ide.BuiltInServerManager
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.LinkForm
import org.willcodes.bitbrains.core.links.LinkFormatter
import org.willcodes.bitbrains.core.links.LinkText
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.settings.BitBrainsSettings
import java.net.URLEncoder

/**
 * The [LinkFormatter]: HTTP links name the port this IDE's built-in server is bound to, read only once the server has
 * started; `jetbrains://` links name this IDE's product as the platform does in its own links.
 *
 * [port] is the bound port or null while the server is not running; [product] the product token; [preferred] the
 * form chosen in the settings. A link the parser would refuse (a path too long once encoded, or unsafe) is never written:
 * [format] with a form gives null for it. [format] without a form then writes the shorter `jetbrains://` form when that
 * one can be read back though the preferred form cannot, and the pull request's link when neither can.
 */
internal class BuiltInServerLinkFormatter(
    private val port: () -> Int? = ::builtInServerPort,
    private val product: () -> String = ::platformProduct,
    private val preferred: () -> LinkForm = { service<BitBrainsSettings>().current.linkForm },
) : LinkFormatter {
    override fun format(link: BitBrainsLink, form: LinkForm, server: ServerAddress): String? = when (form) {
        LinkForm.HTTP_LOCALHOST -> port()?.let { httpLink(link, it, server) }
        LinkForm.JETBRAINS_PROTOCOL -> protocolLink(link, product(), server)
    }?.takeIf { readable(link, it) }

    override fun format(link: BitBrainsLink, server: ServerAddress): String {
        format(link, preferred(), server)?.let { return it }
        protocolLink(link, product(), server).takeIf { readable(link, it) }?.let { return it }
        // A file whose path no link can carry (too long once encoded, or not a safe path) is linked by its pull request.
        val pullRequest = BitBrainsLink.PullRequest(link.pr)
        return format(pullRequest, preferred(), server) ?: protocolLink(pullRequest, product(), server)
    }

    /** Whether [text], written for [link], is a link the parser accepts: never write one it would refuse. */
    private fun readable(link: BitBrainsLink, text: String): Boolean =
        text.length <= LinkText.MAX_LINK_LENGTH && (link !is BitBrainsLink.FilePosition || StrictLinkParser.isSafePath(link.path)) &&
            (link !is BitBrainsLink.FilePosition || link.line == null || link.line <= LinkText.MAX_LINE)

    companion object {
        /** The HTTP form of [link] on the built-in server at [port]. */
        fun httpLink(link: BitBrainsLink, port: Int, server: ServerAddress = ServerAddress.Cloud): String =
            "http://localhost:$port/${LinkText.HTTP_PREFIX}/${LinkText.ACTION_OPEN}?${query(link, server)}"

        /** The `jetbrains://` form of [link] for the IDE [product]. */
        fun protocolLink(link: BitBrainsLink, product: String, server: ServerAddress = ServerAddress.Cloud): String =
            "${LinkText.PROTOCOL_SCHEME}://$product/${LinkText.PROTOCOL_COMMAND}/${LinkText.ACTION_OPEN}?${query(link, server)}"

        /** The query naming [link]'s place, in the order the parser documents. */
        fun query(link: BitBrainsLink, server: ServerAddress = ServerAddress.Cloud): String {
            val parameters = buildList {
                if (server is ServerAddress.DataCenter) add(LinkText.SERVER to server.baseUrl)
                add(LinkText.REPO to link.pr.repo.fullName)
                add(LinkText.PR to link.pr.number.toString())
                when (link) {
                    is BitBrainsLink.PullRequest -> Unit
                    is BitBrainsLink.FilePosition -> {
                        add(LinkText.FILE to link.path)
                        link.line?.let { add(LinkText.LINE to it.toString()) }
                        if (link.side == DiffSide.OLD) add(LinkText.SIDE to "old")
                    }
                    is BitBrainsLink.Item -> when (val id = link.id) {
                        is EntityId.PullRequest -> Unit
                        is EntityId.Comment -> add(LinkText.COMMENT to id.commentId.toString())
                        is EntityId.Task -> add(LinkText.TASK to id.taskId.toString())
                        is EntityId.Draft -> add(LinkText.DRAFT to id.draftId.value)
                    }
                }
            }
            return parameters.joinToString("&") { (name, value) -> "$name=${encode(value)}" }
        }

        /** Percent-encodes [value] for a query, spaces as `%20` and `/` left readable. */
        private fun encode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20").replace("%2F", "/")

        /** The built-in server's bound port, or null while it has not started (before that it reports a default port only). */
        private fun builtInServerPort(): Int? {
            val server = BuiltInServerManager.getInstance()
            return if (server.serverDisposable != null) server.port else null
        }

        /** The product token the platform uses in its own `jetbrains://` links: its platform prefix, `idea` when none is set. */
        private fun platformProduct(): String =
            System.getProperty("idea.platform.prefix")?.takeIf { PRODUCT.matches(it) } ?: "idea"

        private val PRODUCT = Regex("""[A-Za-z][A-Za-z0-9.-]{0,63}""")
    }
}
