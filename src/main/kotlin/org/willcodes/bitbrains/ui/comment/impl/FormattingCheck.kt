package org.willcodes.bitbrains.ui.comment.impl

import org.willcodes.bitbrains.ui.comment.Formatting
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.RenderedMarkdown
import org.willcodes.bitbrains.ui.comment.SafeLinks

/**
 * Compares a Markdown text with its rendering in reading order: every character that is not blank, except the punctuation
 * of ASCII, which marks are made of. It says [Formatting.WHOLE] only when the two agree completely: what it does not know
 * counts as hidden, never as shown.
 *
 * - A link's address counts as shown after its text, since it shows while the mouse is on it. Not so when the text itself
 *   reads as another address or host: that is what the reader takes the link for.
 * - A mention shown by its person's name counts as shown; one of an unknown person does not.
 * - An item of an ordered list counts with the number it is shown with, so a number written otherwise is not shown.
 *
 * No pattern here repeats a group: the texts are long, and matching one goes deeper with each time it repeats.
 */
internal object FormattingCheck {
    fun of(markdown: String, rendered: RenderedMarkdown, mentions: MentionDirectory): Formatting {
        if (rendered.truncated) return Formatting.PARTLY_HIDDEN
        return when {
            read(rendered.html) == markdown.trimEnd() -> Formatting.NONE
            LINK.findAll(rendered.html).any { isDisguised(plain(it.groupValues[2]), plain(it.groupValues[1])) } -> Formatting.PARTLY_HIDDEN
            comparedOf(rendered.html) == compared(withoutKnownMentions(markdown, mentions)) -> Formatting.WHOLE
            else -> Formatting.PARTLY_HIDDEN
        }
    }

    /** What the paragraphs of [html] read as, with their line breaks; the marks of anything else are missing in it. */
    private fun read(html: String): String =
        plain(html.replace(BLANK, " ").replace(LINE_BREAK, "\n").replace("</p> <p>", "\n\n")).replace(BREAK_CHANCE, "").trim()

    private fun compared(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text) if (!c.isWhitespace() && c != BREAK_CHANCE_CHAR && (c.code >= FIRST_AFTER_ASCII || c.isLetterOrDigit())) out.append(c)
        return out.toString().lowercase()
    }

    private fun comparedOf(html: String): String {
        val own = withItemNumbers(html.replace(ADDED, "").replace(SUGGESTION, "suggestion"))
        val withAddresses = LINK.replace(own) { link ->
            val address = link.groupValues[1]
            val text = link.groupValues[2]
            // An address written as such is there once, also when its scheme is left out.
            if (isAddress(compared(plain(text)), compared(plain(address)))) text else "$text $address"
        }
        return compared(plain(withAddresses))
    }

    private fun isAddress(text: String, address: String): Boolean = text.isNotEmpty() && (address == text || SCHEMES.any { address == it + text })

    /** Whether the [shown] text of a link reads as an address or a host, and the link goes to another [address]. */
    private fun isDisguised(shown: String, address: String): Boolean {
        // Characters nobody sees neither make a text an address nor keep it from reading as one.
        val seen = shown.filterNot { it.category == CharCategory.FORMAT }
        val words = seen.split(' ', '\n', '\t', '\u00A0').filter { it.isNotEmpty() }
        val readsAsAddress = words.any { "://" in it || it.startsWith("www.", ignoreCase = true) || it.startsWith("mailto:", ignoreCase = true) } ||
            words.size == 1 && startsWithHost(words.single())
        if (!readsAsAddress) return false
        val text = shown.replace(BREAK_CHANCE, "").trim()
        return text != address && "mailto:$text" != address && listOf(text, "https://$text", "http://$text").none { SafeLinks.httpUrl(it) == address }
    }

    /** Whether [word] is a host, also with a user before it or a port or path after it: names with dots between them, or the numbers of an address. */
    private fun startsWithHost(word: String): Boolean {
        val authority = word.trim { it in "<>()[]\"'" }.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        val port = authority.substringAfterLast(':', "")
        val host = (if (port.isNotEmpty() && port.all(Char::isDigit)) authority.substringBeforeLast(':') else authority).removeSuffix(".")
        val names = host.split('.')
        if (names.any { name -> name.isEmpty() || name.any { !it.isLetterOrDigit() && it != '-' } }) return false
        return host.equals("localhost", ignoreCase = true) ||
            names.size >= 2 && names.last().let { it.length >= 2 && it[0].isLetter() } ||
            names.size == 4 && names.all { it.all(Char::isDigit) }
    }

    /** [html] with the number of each item of an ordered list in front of it, as the list counts them. */
    private fun withItemNumbers(html: String): String {
        val out = StringBuilder(html.length)
        // The number of the next item of each list open here; null for one that is not numbered.
        val next = ArrayDeque<Int?>()
        var from = 0
        for (tag in TAG.findAll(html)) {
            out.append(html, from, tag.range.first)
            from = tag.range.last + 1
            out.append(tag.value)
            when {
                tag.value.startsWith("<ol") -> next.addLast(START.find(tag.value)?.groupValues?.get(1)?.toIntOrNull() ?: 1)
                tag.value == "<ul>" -> next.addLast(null)
                tag.value == "</ol>" || tag.value == "</ul>" -> next.removeLastOrNull()
                tag.value == "<li>" -> next.removeLastOrNull()?.let { number ->
                    out.append(number)
                    next.addLast(number + 1)
                } ?: next.addLast(null)
            }
        }
        return out.append(html, from, html.length).toString()
    }

    private fun plain(html: String): String = Html.unescape(TAG.replace(html, ""))

    private fun withoutKnownMentions(text: String, mentions: MentionDirectory): String {
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            if (text[index] == '@') {
                val id = ID_MENTION.matchAt(text, index)
                if (id != null && (mentions.nameOfUuid(id.groupValues[1]) ?: mentions.displayName(id.groupValues[1])) != null) {
                    index += id.value.length
                    continue
                }
                val nickname = mentions.nicknameAt(text, index + 1)
                if (nickname != null) {
                    index += 1 + nickname.second
                    continue
                }
            }
            out.append(text[index++])
        }
        return out.toString()
    }

    private const val FIRST_AFTER_ASCII = 0x80

    /** Where a long word may be broken; it is never seen. */
    private const val BREAK_CHANCE = "\u200B"
    private const val BREAK_CHANCE_CHAR = '\u200B'
    private val SCHEMES = listOf("https", "http", "mailto")

    private val TAG = Regex("<[^>]*>")
    private val START = Regex(" start=\"(\\d+)\"")
    private val BLANK = Regex("[ \\t\\n]+")
    private val LINE_BREAK = Regex(" ?<br> ?")
    private val LINK = Regex("<a href=\"([^\"]*)\">(.*?)</a>", RegexOption.DOT_MATCHES_ALL)

    /** What the rendering says that the text does not: the host after a link, and a mentioned person's name. */
    private val ADDED = Regex("<span class=\"bb-(?:link-host|mention)\">[^<]*</span>")
    private val SUGGESTION = Regex("<div class=\"bb-suggestion\">[^<]*</div>")
    private val ID_MENTION = Regex("@\\{([^{}\\n]{1,128})\\}")
}
