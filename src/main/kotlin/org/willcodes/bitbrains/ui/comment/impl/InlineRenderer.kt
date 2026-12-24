package org.willcodes.bitbrains.ui.comment.impl

import org.willcodes.bitbrains.ui.comment.CommentMarkdown
import org.willcodes.bitbrains.ui.comment.ImagePlaceholder
import org.willcodes.bitbrains.ui.comment.ImageRefusal
import org.willcodes.bitbrains.ui.comment.MarkdownOptions
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.SafeLinks
import org.willcodes.bitbrains.ui.text.OutsideText

/**
 * Renders the inline content of one block: escapes, code spans, links, images, autolinks, mentions, emphasis and
 * line breaks. Emphasis follows CommonMark's delimiter rules; every other construct becomes finished HTML text as it
 * is read. All text from the body is escaped; the only markup in the output is written here.
 */
internal class InlineRenderer(
    private val options: MarkdownOptions,
    private val references: Map<String, LinkReference>,
    private val images: MutableSet<String>,
    private val depth: Int,
    private val inLink: Boolean,
    /**
     * Inside a link's text: images (address and alt text) whose "show" link is written after the enclosing link, since
     * links cannot nest.
     */
    private val showLinksAfterLink: MutableList<Pair<String, String>>? = null,
) {
    private sealed class Node

    private class TextNode : Node() {
        val html = StringBuilder()
    }

    private class Delimiter(val char: Char, var count: Int, val canOpen: Boolean, val canClose: Boolean) : Node() {
        val original = count

        // Tag names in output order: opening tags follow the run's remaining characters, closing tags precede them.
        val openTags = ArrayDeque<String>(2)
        val closeTags = ArrayList<String>(2)
        var previous: Delimiter? = null
        var next: Delimiter? = null
    }

    private lateinit var text: String
    private lateinit var codeRuns: CodeRuns
    private lateinit var brackets: IntArray
    private val nodes = ArrayList<Node>()
    private var noBareUrlBefore = 0
    private var firstDelimiter: Delimiter? = null
    private var lastDelimiter: Delimiter? = null

    fun render(source: String): String {
        if (depth > MAX_INLINE_DEPTH) return Html.escape(source)
        text = source
        codeRuns = CodeRuns(source)
        brackets = matchBrackets()
        scan()
        processEmphasis()
        val out = StringBuilder(source.length + 32)
        for (node in nodes) {
            when (node) {
                is TextNode -> out.append(node.html)
                is Delimiter -> {
                    node.closeTags.forEach { out.append("</").append(it).append('>') }
                    repeat(node.count) { out.append(node.char) }
                    node.openTags.forEach { out.append('<').append(it).append('>') }
                }
            }
        }
        return out.toString()
    }

    // --- Scanning -------------------------------------------------------------------------------------------------

    private fun current(): StringBuilder {
        val last = nodes.lastOrNull()
        if (last is TextNode) return last.html
        return TextNode().also { nodes += it }.html
    }

    private fun scan() {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            i = when (c) {
                '\\' -> escape(i)
                '`' -> codeSpan(i)
                '*', '_', '~' -> delimiterRun(i)
                '!' -> if (text.getOrNull(i + 1) == '[') image(i) else literal(i)
                '[' -> if (inLink) literal(i) else link(i)
                '<' -> autolink(i)
                '@' -> mention(i)
                '&' -> entity(i)
                '\n' -> lineBreak(i)
                'h', 'H' -> bareUrl(i)
                else -> if (c in 'A'..'Z') textLink(i) else literal(i)
            }
        }
    }

    private fun literal(i: Int): Int {
        Html.escapeTo(text[i].toString(), current())
        return i + 1
    }

    private fun escape(i: Int): Int {
        val next = text.getOrNull(i + 1)
        return when {
            next == '\n' -> {
                current().append("<br>\n")
                i + 2
            }
            next != null && next in ASCII_PUNCTUATION -> {
                Html.escapeTo(next.toString(), current())
                i + 2
            }
            else -> literal(i)
        }
    }

    private fun codeSpan(i: Int): Int {
        val length = runLength(i, '`')
        val close = codeRuns.closing(i + length, length)
        if (close < 0) {
            repeat(length) { current().append('`') }
            return i + length
        }
        var content = text.substring(i + length, close).replace('\n', ' ')
        if (content.length >= 2 && content.startsWith(' ') && content.endsWith(' ') && content.isNotBlank()) {
            content = content.substring(1, content.length - 1)
        }
        current().append("<code>").append(Html.escape(content)).append("</code>")
        return close + length
    }

    private fun delimiterRun(i: Int): Int {
        val c = text[i]
        val length = runLength(i, c)
        if (c == '~' && length > 2) {
            repeat(length) { current().append('~') }
            return i + length
        }
        val before = text.getOrNull(i - 1) ?: ' '
        val after = text.getOrNull(i + length) ?: ' '
        val leftFlanking = !after.isWhitespace() && (!isPunctuation(after) || before.isWhitespace() || isPunctuation(before))
        val rightFlanking = !before.isWhitespace() && (!isPunctuation(before) || after.isWhitespace() || isPunctuation(after))
        val canOpen: Boolean
        val canClose: Boolean
        if (c == '_') {
            canOpen = leftFlanking && (!rightFlanking || isPunctuation(before))
            canClose = rightFlanking && (!leftFlanking || isPunctuation(after))
        } else {
            canOpen = leftFlanking
            canClose = rightFlanking
        }
        val delimiter = Delimiter(c, length, canOpen, canClose)
        nodes += delimiter
        if (canOpen || canClose) push(delimiter)
        return i + length
    }

    /**
     * Whether the line that ends with the line break at [i], or the one after it, holds an image and nothing else: it
     * stays on a line of its own, whether the image shows or its placeholder does.
     */
    private fun isBesideImageLine(i: Int): Boolean {
        if (options.imagesAsAltText) return false
        val next = text.indexOf('\n', i + 1).let { if (it < 0) text.length else it }
        return isImageLine(text.lastIndexOf('\n', i - 1) + 1, i) || isImageLine(i + 1, next)
    }

    private fun isImageLine(from: Int, to: Int): Boolean {
        val line = text.substring(from, maxOf(from, to)).trim()
        return (line.startsWith("![") || line.startsWith("[![")) && line.last() in IMAGE_LINE_ENDS
    }

    private fun lineBreak(i: Int): Int {
        val out = current()
        var spaces = 0
        while (spaces < out.length && out[out.length - 1 - spaces] == ' ') spaces++
        if (spaces >= 2 || isBesideImageLine(i)) {
            out.setLength(out.length - spaces)
            out.append("<br>\n")
        } else {
            out.append('\n')
        }
        // Leading spaces of the next line are not content.
        var next = i + 1
        while (next < text.length && text[next] == ' ') next++
        return next
    }

    private fun entity(i: Int): Int {
        val entity = Html.entityAt(text, i) ?: return literal(i)
        // A decoded entity may be a direction control, which the body may not contain.
        Html.escapeTo(OutsideText.withoutDirectionControls(entity.first), current())
        return i + entity.second
    }

    /**
     * A mention: `@{account id}` or `@{uuid}` shows the person's display name when known and a neutral "@user" when
     * not (an id is never shown); `@nickname` shows the display name of a known person and stays text otherwise.
     */
    private fun mention(i: Int): Int {
        val match = MENTION.matchAt(text, i)
        if (match != null) {
            val id = match.groupValues[1]
            val uuid = MentionDirectory.isUuid(id)
            val name = if (uuid) options.mentions.nameOfUuid(id) else options.mentions.displayName(id)
            if (name.isNullOrBlank()) {
                // An unknown id is shown as a neutral token only when it has the shape of a Bitbucket user id; other
                // text in braces stays as written.
                if (!uuid && !MentionDirectory.isAccountId(id)) return literal(i)
                current().append("<span class=\"bb-mention-unknown\">@").append(Html.escape(options.unknownMentionText)).append("</span>")
            } else {
                writeMention(name)
            }
            return i + match.value.length
        }
        val before = text.getOrNull(i - 1)
        if (before != null && (before.isLetterOrDigit() || before == '_' || before == '.')) return literal(i)
        val (name, length) = options.mentions.nicknameAt(text, i + 1) ?: return literal(i)
        if (name.isBlank()) return literal(i)
        writeMention(name)
        return i + 1 + length
    }

    private fun writeMention(name: String) {
        current().append("<span class=\"bb-mention\">@").append(Html.escape(OutsideText.withoutDirectionControls(name))).append("</span>")
    }

    private fun autolink(i: Int): Int {
        val match = AUTOLINK.matchAt(text, i) ?: return literal(i)
        val address = match.groupValues[1]
        val url = if (inLink) null else SafeLinks.httpUrl(address)
        if (url == null) {
            Html.escapeTo(match.value, current())
        } else {
            writeLink(url, Html.escape(address), textIsAddress = true)
        }
        return i + match.value.length
    }

    private fun bareUrl(i: Int): Int {
        val before = text.getOrNull(i - 1)
        if (inLink || i < noBareUrlBefore || (before != null && (before.isLetterOrDigit() || before in "/:@"))) return if (text[i] == 'H') textLink(i) else literal(i)
        val match = BARE_URL.matchAt(text, i) ?: return if (text[i] == 'H') textLink(i) else literal(i)
        val candidate = trimUrlEnd(match.value)
        val address = Html.decodeEntities(candidate)
        val url = SafeLinks.httpUrl(address)
        if (url == null) {
            // Addresses starting inside a refused one are not tried, so hostile text is read once.
            noBareUrlBefore = i + candidate.length
            return literal(i)
        }
        writeLink(url, Html.escape(address), textIsAddress = true)
        return i + candidate.length
    }

    /**
     * A word another component turns into a link ([MarkdownOptions.textLinks]), such as an issue key: written as a link
     * showing the word itself, without the host, when its address is an `http` or `https` address. Never inside a link's
     * text or inside something written as a web address (a word whose run of text before it has `://` or starts with
     * `www.`).
     */
    private fun textLink(i: Int): Int {
        if (inLink) return literal(i)
        val link = options.textLinks.linkAt(text, i) ?: return literal(i)
        if (link.length <= 0 || link.length > text.length - i || insideAddress(i)) return literal(i)
        val url = SafeLinks.httpUrl(link.address) ?: return literal(i)
        val out = current()
        out.append("<a href=\"").append(Html.escape(url)).append("\">")
        Html.escapeTo(OutsideText.withoutDirectionControls(text.substring(i, i + link.length)), out)
        out.append("</a>")
        return i + link.length
    }

    private fun insideAddress(i: Int): Boolean {
        var start = i
        val limit = maxOf(0, i - MAX_ADDRESS_LOOKBACK)
        while (start > limit && !text[start - 1].isWhitespace()) start--
        val before = text.substring(start, i)
        return before.contains("://") || before.startsWith("www.", ignoreCase = true)
    }

    private fun trimUrlEnd(candidate: String): String {
        val opening = candidate.count { it == '(' }
        var closing = candidate.count { it == ')' }
        var end = candidate.length
        while (end > 0) {
            val c = candidate[end - 1]
            when {
                c in "?!.,:*_~'\";" -> end--
                c == ')' && opening < closing -> {
                    end--
                    closing--
                }
                else -> break
            }
        }
        return candidate.substring(0, end)
    }

    // --- Links and images ------------------------------------------------------------------------------------------

    private data class Destination(val address: String, val end: Int)

    private fun link(i: Int): Int {
        val target = linkTarget(i) ?: return literal(i)
        val label = text.substring(i + 1, brackets[i])
        val url = SafeLinks.httpUrl(target.address)
        val pendingShows = ArrayList<Pair<String, String>>()
        val inner = InlineRenderer(options, references, images, depth + 1, inLink = true, showLinksAfterLink = pendingShows).render(label)
        if (url == null) {
            // Not a link the user may open: show its text only.
            current().append(inner)
        } else {
            writeLink(url, inner)
        }
        // Several images in one link each get a "show" link that says which image it shows.
        val several = pendingShows.size > 1
        pendingShows.forEachIndexed { index, (source, alt) ->
            val label = when {
                !several -> null
                alt.isNotBlank() -> options.placeholderTexts.showNamed(shortAlt(alt))
                else -> options.placeholderTexts.showNumbered(index + 1)
            }
            writeShowLink(source, label)
        }
        return afterAttributeList(target.end)
    }

    /**
     * Where the text continues after a kramdown attribute list (`{: … }`) starting exactly at [end], right after an
     * image or a link: such a list is layout for Bitbucket's website and is not shown. Only a list made of attributes
     * (`key='…'`, `key="…"`, `key=value`, `.class`, `#id`, separated by spaces) counts; other text in braces stays.
     * [end] when there is none.
     */
    private fun afterAttributeList(end: Int): Int {
        if (text.getOrNull(end) != '{' || text.getOrNull(end + 1) != ':') return end
        val region = text.substring(end, minOf(text.length, end + MAX_ATTRIBUTE_LIST_LENGTH))
        val match = ATTRIBUTE_LIST.matchAt(region, 0) ?: return end
        return end + match.value.length
    }

    private fun image(i: Int): Int {
        val open = i + 1
        val target = linkTarget(open) ?: return literal(i)
        val label = text.substring(open + 1, brackets[open])
        // Images inside alt text are never shown, so they are not listed for loading.
        val alt = plainText(InlineRenderer(options, references, HashSet(), depth + 1, inLink = true).render(label))
            .filterNot { OutsideText.isDirectionControl(it) }
        val end = afterAttributeList(target.end)
        if (options.imagesAsAltText) {
            Html.escapeTo(alt.ifBlank { options.imageFallbackText }, current())
            return end
        }
        val source = SafeLinks.httpsUrl(target.address)
        if (source != null && images.size < MAX_IMAGES) images += source
        if (source != null && source in images && source in options.shownImages) {
            current().append("<img src=\"").append(Html.escape(source)).append("\" alt=\"").append(Html.escape(alt)).append("\">")
            return end
        }
        if (source != null && options.ownImages.isOwn(source)) {
            writeBitbucketPlaceholder(source, alt)
            return end
        }
        if (source != null) {
            writePlaceholder(source, alt)
            return end
        }
        val shown = Html.escape(alt.ifBlank { options.imageFallbackText })
        val link = if (inLink) null else SafeLinks.httpUrl(target.address)
        val altHtml = "<span class=\"bb-image-alt\">$shown</span>"
        if (link == null) current().append(altHtml) else writeLink(link, altHtml)
        return end
    }

    /**
     * The placeholder of the image at [source] on Bitbucket's own hosts while it is not shown: "Image on Bitbucket", its
     * [alt] text in quotation marks when it has any, what became of the load when that says more than "not found", and
     * a link that opens the image in the browser (none inside a link's text, since links cannot nest).
     */
    private fun writeBitbucketPlaceholder(source: String, alt: String) {
        val texts = options.placeholderTexts
        val state = options.placeholders[source] ?: ImagePlaceholder.NotLoaded
        val out = current()
        out.append("<span class=\"bb-image-placeholder\">")
        out.append("<span class=\"bb-image-host\">").append(Html.escape(texts.onBitbucket())).append("</span>")
        if (alt.isNotBlank()) {
            out.append(" <span class=\"bb-image-alt\">").append(Html.escape(OutsideText.withoutDirectionControls(texts.alt(alt)))).append("</span>")
        }
        when (state) {
            ImagePlaceholder.Loading -> out.append(" <span class=\"bb-image-status\">").append(Html.escape(texts.loading())).append("</span>")
            is ImagePlaceholder.Refused -> if (state.reason !in UNSAID_BITBUCKET_REFUSALS) {
                out.append(" <span class=\"bb-image-status\">").append(Html.escape(texts.refused(state.reason))).append("</span>")
            }
            ImagePlaceholder.NotLoaded, is ImagePlaceholder.RedirectsElsewhere -> {}
        }
        out.append("</span>")
        if (!inLink) {
            out.append(' ')
            writeLink(source, Html.escape(texts.openInBrowser()))
        }
    }

    /**
     * The placeholder of the image at [source], on a host other than Bitbucket's: the image's real host (and the host
     * it redirects to, when the user has yet to approve that), its [alt] text in quotation marks, and a link that shows
     * it while it has not been asked for, could not be read, or waits for a redirect's approval. Inside a link's text
     * that link is written after the enclosing link; for an image beyond the [MAX_IMAGES] listed for loading,
     * and where images are never loaded ([MarkdownOptions.offersImages]), there is none.
     */
    private fun writePlaceholder(source: String, alt: String) {
        val texts = options.placeholderTexts
        val host = SafeLinks.hostOf(source) ?: source
        val state = options.placeholders[source] ?: ImagePlaceholder.NotLoaded
        val hostLine = if (state is ImagePlaceholder.RedirectsElsewhere) texts.redirects(host, state.toHost) else texts.fromHost(host)
        val out = current()
        out.append("<span class=\"bb-image-placeholder\">")
        out.append("<span class=\"bb-image-host\">").append(Html.escape(OutsideText.withoutDirectionControls(hostLine))).append("</span>")
        if (alt.isNotBlank()) {
            out.append(" <span class=\"bb-image-alt\">").append(Html.escape(OutsideText.withoutDirectionControls(texts.alt(alt)))).append("</span>")
        }
        when (state) {
            ImagePlaceholder.NotLoaded, is ImagePlaceholder.RedirectsElsewhere -> {}
            ImagePlaceholder.Loading -> out.append(" <span class=\"bb-image-status\">").append(Html.escape(texts.loading())).append("</span>")
            is ImagePlaceholder.Refused -> out.append(" <span class=\"bb-image-status\">").append(Html.escape(texts.refused(state.reason))).append("</span>")
        }
        val offered = state == ImagePlaceholder.NotLoaded || state is ImagePlaceholder.RedirectsElsewhere ||
            (state is ImagePlaceholder.Refused && state.reason == ImageRefusal.UNAVAILABLE)
        out.append("</span>")
        if (!offered || !options.offersImages || source !in images) return
        if (inLink) showLinksAfterLink?.add(source to alt) else writeShowLink(source)
    }

    /** [alt] on one line without direction controls, cut to [MAX_SHOW_LABEL_ALT] characters with an ellipsis. */
    private fun shortAlt(alt: String): String {
        val line = OutsideText.line(alt).trim()
        return if (line.length <= MAX_SHOW_LABEL_ALT) line else line.take(MAX_SHOW_LABEL_ALT).trimEnd() + "\u2026"
    }

    /** The link that shows the image at [source] in its placeholder, worded [label] (by default the plain "show"). */
    private fun writeShowLink(source: String, label: String? = null) {
        current().append(" <a href=\"").append(Html.escape(CommentMarkdown.SHOW_IMAGE_LINK_PREFIX + source)).append("\">")
            .append(Html.escape(label ?: options.placeholderTexts.show())).append("</a>")
    }

    /** The destination of a link or image whose text opens at [open], and where it ends; null when it is not one. */
    private fun linkTarget(open: Int): Destination? {
        val close = brackets.getOrElse(open) { -1 }
        if (close < 0) return null
        val after = close + 1
        if (text.getOrNull(after) == '(') {
            inlineDestination(after)?.let { return it }
        }
        if (references.isEmpty()) return null
        if (text.getOrNull(after) == '[') {
            val labelClose = brackets.getOrElse(after) { -1 }
            if (labelClose > after) {
                val label = labelAt(after + 1, labelClose)?.ifEmpty { labelAt(open + 1, close) }
                return label?.let { references[it] }?.let { Destination(it.destination, labelClose + 1) }
            }
        }
        return labelAt(open + 1, close)?.let { references[it] }?.let { Destination(it.destination, after) }
    }

    /** The normalised reference label from [start] until [end]; null when it is longer than a label may be. */
    private fun labelAt(start: Int, end: Int): String? =
        if (end - start > MAX_LABEL_LENGTH) null else MarkdownRenderer.normalizeLabel(text.substring(start, end))

    private fun inlineDestination(paren: Int): Destination? {
        var i = skipSpaces(paren + 1)
        val address: String
        val limit = minOf(text.length, i + SafeLinks.MAX_URL_LENGTH)
        if (text.getOrNull(i) == '<') {
            val end = indexWithin('>', i + 1, limit).takeIf { it >= 0 } ?: return null
            address = text.substring(i + 1, end)
            if ('\n' in address || '<' in address) return null
            i = end + 1
        } else {
            val start = i
            var level = 0
            while (i < limit) {
                val c = text[i]
                when {
                    c == '\\' && i + 1 < limit -> i++
                    c == '(' -> if (++level > MAX_PAREN_DEPTH) return null
                    c == ')' -> if (level == 0) break else level--
                    c.isWhitespace() || c.isISOControl() -> break
                }
                i++
            }
            if (level != 0 || i >= limit) return null
            address = text.substring(start, i)
        }
        i = skipSpaces(i)
        val quote = text.getOrNull(i)
        if (quote == '"' || quote == '\'' || quote == '(') {
            val closing = if (quote == '(') ')' else quote
            val end = indexWithin(closing, i + 1, minOf(text.length, i + MAX_TITLE_LENGTH)).takeIf { it >= 0 } ?: return null
            i = skipSpaces(end + 1)
        }
        if (text.getOrNull(i) != ')') return null
        return Destination(Html.decodeEntities(unescapeBackslashes(address)), i + 1)
    }

    /** The first [c] from [from] until [limit], or -1; it never looks further, so failed searches stay cheap. */
    private fun indexWithin(c: Char, from: Int, limit: Int): Int {
        for (index in from until limit) if (text[index] == c) return index
        return -1
    }

    private fun skipSpaces(from: Int): Int {
        var i = from
        var newlines = 0
        while (i < text.length && (text[i] == ' ' || text[i] == '\n')) {
            if (text[i] == '\n' && ++newlines > 1) break
            i++
        }
        return i
    }

    /**
     * Writes a link to [url] that shows [innerHtml], with direction controls removed so the text reads as stored.
     * The real host follows the link unless the shown text is the address itself ([textIsAddress], or text that
     * normalises to [url]). For loopback, private-network and local hosts it always follows.
     */
    private fun writeLink(url: String, innerHtml: String, textIsAddress: Boolean = false) {
        val shown = innerHtml.filterNot { OutsideText.isDirectionControl(it) }
        val out = current()
        out.append("<a href=\"").append(Html.escape(url)).append("\">").append(shown).append("</a>")
        val host = SafeLinks.hostOf(url) ?: return
        val isAddress = textIsAddress || plainText(shown).let { it == url || SafeLinks.httpUrl(it) == url }
        if (!isAddress || SafeLinks.isLocalHost(host)) {
            out.append(" <span class=\"bb-link-host\">(").append(Html.escape(host)).append(")</span>")
        }
    }

    // --- Emphasis --------------------------------------------------------------------------------------------------

    private fun push(delimiter: Delimiter) {
        delimiter.previous = lastDelimiter
        lastDelimiter?.next = delimiter
        if (firstDelimiter == null) firstDelimiter = delimiter
        lastDelimiter = delimiter
    }

    private fun remove(delimiter: Delimiter) {
        delimiter.previous?.next = delimiter.next
        delimiter.next?.previous = delimiter.previous
        if (firstDelimiter === delimiter) firstDelimiter = delimiter.next
        if (lastDelimiter === delimiter) lastDelimiter = delimiter.previous
    }

    private fun processEmphasis() {
        val bottoms = HashMap<String, Delimiter?>()
        var closer = firstDelimiter
        while (closer != null) {
            if (!closer.canClose) {
                closer = closer.next
                continue
            }
            val key = "${closer.char}${closer.original % 3}${closer.canOpen}"
            val bottom = bottoms[key]
            var opener = closer.previous
            while (opener != null && opener !== bottom && !matches(opener, closer)) opener = opener.previous
            if (opener != null && opener !== bottom) {
                val used = when {
                    closer.char == '~' -> closer.count
                    closer.count >= 2 && opener.count >= 2 -> 2
                    else -> 1
                }
                val tag = when {
                    closer.char == '~' -> "s"
                    used == 2 -> "strong"
                    else -> "em"
                }
                // A later match encloses the earlier ones.
                opener.openTags.addFirst(tag)
                closer.closeTags.add(tag)
                opener.count -= used
                closer.count -= used
                opener.next = closer
                closer.previous = opener
                if (opener.count == 0) remove(opener)
                if (closer.count == 0) {
                    val next = closer.next
                    remove(closer)
                    closer = next
                }
            } else {
                bottoms[key] = closer.previous
                val next = closer.next
                if (!closer.canOpen) remove(closer)
                closer = next
            }
        }
    }

    private fun matches(opener: Delimiter, closer: Delimiter): Boolean {
        if (opener.char != closer.char || !opener.canOpen) return false
        if (closer.char == '~') return opener.count == closer.count
        val bothCanBoth = opener.canClose || closer.canOpen
        return !(bothCanBoth && (opener.original + closer.original) % 3 == 0 && !(opener.original % 3 == 0 && closer.original % 3 == 0))
    }

    // --- Helpers ---------------------------------------------------------------------------------------------------

    private fun runLength(i: Int, c: Char): Int {
        var end = i
        while (end < text.length && text[end] == c) end++
        return end - i
    }

    /** For every `[` outside code spans and escapes, the index of its matching `]`, or -1. */
    private fun matchBrackets(): IntArray {
        val match = IntArray(text.length) { -1 }
        val open = ArrayDeque<Int>()
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i++
                '`' -> {
                    val length = runLength(i, '`')
                    val close = codeRuns.closing(i + length, length)
                    i = if (close >= 0) close + length - 1 else i + length - 1
                }
                '[' -> if (open.size < MAX_OPEN_BRACKETS) open.addLast(i)
                ']' -> open.removeLastOrNull()?.let { match[it] = i }
            }
            i++
        }
        return match
    }

    private fun unescapeBackslashes(value: String): String {
        if ('\\' !in value) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length && value[i + 1] in ASCII_PUNCTUATION) {
                out.append(value[i + 1])
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun plainText(html: String): String = Html.unescape(TAG.replace(html, "")).replace('\n', ' ').trim()

    private fun isPunctuation(c: Char): Boolean = c in ASCII_PUNCTUATION || when (Character.getType(c).toByte()) {
        Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
        Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION,
        Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL,
        -> true
        else -> false
    }

    companion object {
        /** Deepest nesting of link text; deeper content is shown as text. */
        const val MAX_INLINE_DEPTH: Int = 8

        /** Most distinct images in one body; any beyond are shown as their alt text. */
        const val MAX_IMAGES: Int = 50

        /** What an image, or a link around one, ends with, with or without a list of attributes. */
        const val IMAGE_LINE_ENDS = ")]}"

        /** Longest alt text a "show" link names its image by. */
        const val MAX_SHOW_LABEL_ALT: Int = 40
        private const val MAX_PAREN_DEPTH = 32
        private const val MAX_ATTRIBUTE_LIST_LENGTH = 200

        /** A kramdown attribute list: attributes separated by spaces, and nothing else, between `{:` and `}`. */
        private const val ATTRIBUTE = """(?:[A-Za-z_][\w-]*=(?:'[^'\n{}]*'|"[^"\n{}]*"|[^\s'"{}]+)|\.[\w-]+|#[\w-]+)"""
        private val ATTRIBUTE_LIST = Regex("""\{:[ \t]*$ATTRIBUTE(?:[ \t]+$ATTRIBUTE)*[ \t]*}""")

        /**
         * Refusals a Bitbucket image's placeholder does not spell out: Bitbucket answers "not found" to anything but its
         * website's sessions for images in private repositories, so the link to the browser says all there is.
         */
        private val UNSAID_BITBUCKET_REFUSALS = setOf(ImageRefusal.NOT_FOUND, ImageRefusal.UNAVAILABLE, ImageRefusal.HOST_NOT_ALLOWED)
        private const val MAX_TITLE_LENGTH = 1_000
        private const val MAX_OPEN_BRACKETS = 10_000

        /** How far back a word looks for the start of a web address it may be part of. */
        private const val MAX_ADDRESS_LOOKBACK = 4_100

        private const val ASCII_PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"
        private val MENTION = Regex("""@\{([^{}\s]{1,128})\}""")
        private val AUTOLINK = Regex("""<([A-Za-z][A-Za-z0-9+.\-]{1,31}:[^<>\s]{0,4000})>""")
        private val BARE_URL = Regex("""(?i)https?://[^\s<>]{1,4000}""")

        /** The longest reference label, as in CommonMark. */
        private const val MAX_LABEL_LENGTH = 999
        private val TAG = Regex("<[^>]*>")
    }
}

/**
 * The backtick runs of a text, for matching code spans: a run of length n is closed by the next run of exactly
 * length n. Looked up by binary search, so hostile text with many unmatched runs stays fast.
 */
internal class CodeRuns(text: String) {
    private val byLength = HashMap<Int, IntArray>()

    init {
        val positions = HashMap<Int, MutableList<Int>>()
        var i = 0
        while (i < text.length) {
            if (text[i] == '`') {
                var end = i
                while (end < text.length && text[end] == '`') end++
                positions.getOrPut(end - i) { ArrayList() } += i
                i = end
            } else {
                i++
            }
        }
        positions.forEach { (length, list) -> byLength[length] = list.toIntArray() }
    }

    /** The start of the first run of exactly [length] backticks at or after [from], or -1. */
    fun closing(from: Int, length: Int): Int {
        val list = byLength[length] ?: return -1
        var index = list.binarySearch(from)
        if (index < 0) index = -index - 1
        return list.getOrElse(index) { -1 }
    }
}
