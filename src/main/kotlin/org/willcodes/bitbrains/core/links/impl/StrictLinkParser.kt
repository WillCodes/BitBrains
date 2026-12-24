package org.willcodes.bitbrains.core.links.impl

import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.links.LinkParseResult
import org.willcodes.bitbrains.core.links.LinkParser
import org.willcodes.bitbrains.core.links.LinkRejection
import org.willcodes.bitbrains.core.links.LinkText
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ServerAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/**
 * The strict [LinkParser]: one action, known parameters given once each, values of exactly the form the formatter
 * writes, and bounded lengths. The first problem found is the one reported.
 */
internal class StrictLinkParser : LinkParser {
    override fun parse(action: String?, parameters: Map<String, List<String>>): LinkParseResult {
        if (action != LinkText.ACTION_OPEN) return rejected(LinkRejection.UNKNOWN_ACTION)
        if (parameters.keys.any { it !in LinkText.PARAMETERS }) return rejected(LinkRejection.UNKNOWN_PARAMETER)
        if (parameters.values.any { it.size > 1 }) return rejected(LinkRejection.REPEATED_PARAMETER)
        val values = parameters.mapValues { (_, given) -> given.firstOrNull().orEmpty() }
        if (values.values.any { it.length > LinkText.MAX_LINK_LENGTH }) return rejected(LinkRejection.TOO_LONG)
        val repoText = values[LinkText.REPO]
        val prText = values[LinkText.PR]
        if (repoText == null || prText == null) return rejected(LinkRejection.MISSING_PARAMETER)
        val places = listOf(LinkText.FILE, LinkText.COMMENT, LinkText.TASK, LinkText.DRAFT).filter { it in values }
        if (places.size > 1) return rejected(LinkRejection.CONFLICTING_PARAMETERS)
        if (LinkText.FILE !in values && (LinkText.LINE in values || LinkText.SIDE in values)) return rejected(LinkRejection.CONFLICTING_PARAMETERS)

        val repo = repository(repoText) ?: return rejected(LinkRejection.INVALID_VALUE)
        val pr = number(prText)?.let { PrId(repo, it) } ?: return rejected(LinkRejection.INVALID_VALUE)
        val server = values[LinkText.SERVER]?.let { server(it) ?: return rejected(LinkRejection.INVALID_VALUE) } ?: ServerAddress.Cloud
        // Only a Data Center server has personal projects.
        if (repo.isPersonal && server == ServerAddress.Cloud) return rejected(LinkRejection.INVALID_VALUE)
        val link = when (places.singleOrNull()) {
            null -> BitBrainsLink.PullRequest(pr)
            LinkText.FILE -> {
                val pathText = values.getValue(LinkText.FILE)
                if (pathText.length > LinkText.MAX_PATH_LENGTH) return rejected(LinkRejection.TOO_LONG)
                val path = pathText.takeIf(::isSafePath) ?: return rejected(LinkRejection.INVALID_VALUE)
                val line = values[LinkText.LINE]?.let { lineNumber(it) ?: return rejected(LinkRejection.INVALID_VALUE) }
                val side = values[LinkText.SIDE]?.let { side(it) ?: return rejected(LinkRejection.INVALID_VALUE) } ?: DiffSide.NEW
                BitBrainsLink.FilePosition(pr, path, line, side)
            }
            LinkText.COMMENT -> number(values.getValue(LinkText.COMMENT))?.let { BitBrainsLink.Item(EntityId.Comment(pr, it)) }
            LinkText.TASK -> number(values.getValue(LinkText.TASK))?.let { BitBrainsLink.Item(EntityId.Task(pr, it)) }
            else -> DraftId.parse(values.getValue(LinkText.DRAFT))?.let { BitBrainsLink.Item(EntityId.Draft(pr, it)) }
        } ?: return rejected(LinkRejection.INVALID_VALUE)
        return LinkParseResult.Parsed(link, server)
    }

    override fun parseUrl(text: String): LinkParseResult {
        if (text.length > LinkText.MAX_LINK_LENGTH) return rejected(LinkRejection.TOO_LONG)
        // A link is printable ASCII: anything else (spaces, controls, other scripts) only appears percent-encoded.
        if (text.isEmpty() || text.any { it < '!' || it > '~' }) return rejected(LinkRejection.NOT_A_LINK)
        val uri = try {
            URI(text)
        } catch (_: URISyntaxException) {
            return rejected(LinkRejection.NOT_A_LINK)
        }
        if (uri.isOpaque || uri.rawFragment != null) return rejected(LinkRejection.NOT_A_LINK)
        val action = when (uri.scheme?.lowercase()) {
            "http" -> {
                if (uri.rawUserInfo != null || uri.host?.lowercase() !in LOCAL_HOSTS) return rejected(LinkRejection.WRONG_HOST)
                actionAfter(uri.rawPath, "/${LinkText.HTTP_PREFIX}/") ?: return rejected(LinkRejection.NOT_A_LINK)
            }
            LinkText.PROTOCOL_SCHEME -> {
                if (uri.rawUserInfo != null || uri.port != -1 || uri.host?.let(PRODUCT::matches) != true) return rejected(LinkRejection.NOT_A_LINK)
                actionAfter(uri.rawPath, "/${LinkText.PROTOCOL_COMMAND}/") ?: return rejected(LinkRejection.NOT_A_LINK)
            }
            else -> return rejected(LinkRejection.NOT_A_LINK)
        }
        val parameters = query(uri.rawQuery) ?: return rejected(LinkRejection.INVALID_VALUE)
        return parse(action, parameters)
    }

    /** The single segment after [prefix] in [rawPath], left encoded (an encoded action is not an action); null when the path is not under it. */
    private fun actionAfter(rawPath: String?, prefix: String): String? =
        rawPath?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)

    /** The decoded parameters of [rawQuery], each name with every value; null when a part cannot be decoded. */
    private fun query(rawQuery: String?): Map<String, List<String>>? {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        val parameters = LinkedHashMap<String, MutableList<String>>()
        for (part in rawQuery.split('&')) {
            val separator = part.indexOf('=')
            val name = decode(if (separator < 0) part else part.substring(0, separator)) ?: return null
            val value = if (separator < 0) "" else decode(part.substring(separator + 1)) ?: return null
            parameters.getOrPut(name) { mutableListOf() } += value
        }
        return parameters
    }

    private fun decode(text: String): String? = try {
        URLDecoder.decode(text, Charsets.UTF_8)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun rejected(reason: LinkRejection) = LinkParseResult.Rejected(reason)

    companion object {
        private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1")
        private val PRODUCT = Regex("""[A-Za-z][A-Za-z0-9.-]{0,63}""")
        private val NUMBER = Regex("""[1-9][0-9]{0,18}""")

        /** What a decoder puts in place of bytes that were not valid text: a path containing it was not encoded as a path. */
        private const val REPLACEMENT = '\uFFFD'

        /** The address of a Data Center server exactly as the formatter writes it, or null. */
        fun server(text: String): ServerAddress.DataCenter? = ServerAddress.dataCenter(text)?.takeIf { it.baseUrl == text }

        /** A canonical `workspace/slug`, the workspace maybe a personal project (`~name`), or null. */
        fun repository(text: String): RepoRef? {
            val parts = text.split('/')
            if (parts.size != 2 || !RepoRef.isValidWorkspace(parts[0]) || !RepoRef.isValidSegment(parts[1])) return null
            return RepoRef(parts[0], parts[1])
        }

        /** A positive id or pull request number without sign, leading zeros or overflow, or null. */
        fun number(text: String): Long? = text.takeIf(NUMBER::matches)?.toLongOrNull()

        private fun lineNumber(text: String): Int? = number(text)?.takeIf { it <= LinkText.MAX_LINE }?.toInt()

        private fun side(text: String): DiffSide? = when (text) {
            "old" -> DiffSide.OLD
            "new" -> DiffSide.NEW
            else -> null
        }

        /**
         * True for a relative path of a file in a repository: segments separated by `/`, none empty, `.` or `..`, and
         * no backslash, control character or invisible formatting character (such as direction overrides).
         */
        fun isSafePath(path: String): Boolean {
            if (path.isEmpty() || path.length > LinkText.MAX_PATH_LENGTH) return false
            if (path.any { it == '\\' || it == REPLACEMENT || Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }) return false
            if (path.any { Character.isSurrogate(it) } && !wellFormedSurrogates(path)) return false
            return path.split('/').none { it.isEmpty() || it == "." || it == ".." || it.isBlank() }
        }

        private fun wellFormedSurrogates(text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (Character.isHighSurrogate(c)) {
                    if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return false
                    i += 2
                } else if (Character.isLowSurrogate(c)) {
                    return false
                } else {
                    i++
                }
            }
            return true
        }
    }
}
