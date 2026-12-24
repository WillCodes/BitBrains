package org.willcodes.bitbrains.ui.comment.impl

import org.willcodes.bitbrains.ui.comment.MarkdownOptions
import org.willcodes.bitbrains.ui.comment.RenderedMarkdown
import org.willcodes.bitbrains.ui.comment.Suggestions
import org.willcodes.bitbrains.ui.comment.UiCommentBundle
import org.willcodes.bitbrains.ui.text.OutsideText

/**
 * Block structure of a comment body, in the spirit of CommonMark with the GitHub-style table and strike-through
 * extensions. Lines are split into blocks first, then the inline content of each block is rendered once every link
 * reference definition is known.
 */
internal sealed interface MdBlock {
    data class Paragraph(val text: String) : MdBlock
    data class Heading(val level: Int, val text: String) : MdBlock
    /** A code block; [suggestion] when it is a closed `suggestion` block at the top level of the text. */
    data class Code(val language: String?, val code: String, val suggestion: Boolean = false, val sourceLines: IntRange? = null) : MdBlock
    data class Quote(val children: List<MdBlock>) : MdBlock
    data class ListBlock(val ordered: Boolean, val start: Int, val tight: Boolean, val items: List<List<MdBlock>>) : MdBlock
    data class Table(val alignments: List<String?>, val header: List<String>, val rows: List<List<String>>) : MdBlock
    data object Rule : MdBlock
}

/** Renders one comment body; see [org.willcodes.bitbrains.ui.comment.CommentMarkdown] for the guarantees. */
/**
 * [hardLimit] is the most source ever rendered; it is [MarkdownOptions.MAX_SOURCE_LIMIT] except where a test measures
 * the renderer on larger input.
 */
internal class MarkdownRenderer(private val options: MarkdownOptions, private val hardLimit: Int = MarkdownOptions.MAX_SOURCE_LIMIT) {
    private val references = HashMap<String, LinkReference>()
    private val images = LinkedHashSet<String>()
    private var withLanguageLabels = true

    fun render(markdown: String): RenderedMarkdown {
        val (source, truncated) = cut(markdown, options.sourceLimit.coerceAtMost(hardLimit))
        val blocks = parseBlocks(lines(source), 0)
        val html = StringBuilder(source.length + 64)
        writeBlocks(blocks, html, tight = false)
        return RenderedMarkdown(html.toString().trim(), images.toList(), truncated, suggestions = Suggestions.fromBlocks(source, blocks, truncated))
    }

    fun plainText(markdown: String, maxLength: Int): String {
        withLanguageLabels = false
        val html = render(markdown).html
        val text = Html.unescape(TAG.replace(SEPARATING_TAG.replace(html, " "), "")).map { if (it.isWhitespace()) ' ' else it }.joinToString("")
        return text.replace(SPACES, " ").trim().take(maxLength).trimEnd()
    }

    // --- Lines and limits -----------------------------------------------------------------------------------------

    private fun cut(markdown: String, limit: Int): Pair<String, Boolean> {
        if (markdown.length <= limit) return markdown to false
        val lineBreak = markdown.lastIndexOf('\n', limit)
        val end = if (lineBreak >= 0 && lineBreak >= limit - LINE_SEARCH) lineBreak else limit
        // Never split a surrogate pair.
        val safeEnd = if (end > 0 && markdown[end - 1].isHighSurrogate()) end - 1 else end
        return markdown.substring(0, safeEnd) to true
    }

    // Direction controls are removed from the whole body here, and again from text decoded from entities.
    private fun lines(source: String): List<String> =
        OutsideText.withoutDirectionControls(source).replace("\r\n", "\n").replace('\r', '\n').replace('\u0000', '�')
            .split('\n')
            .map(::expandTabs)

    private fun expandTabs(line: String): String {
        if ('\t' !in line) return line
        val out = StringBuilder(line.length + 8)
        for (c in line) {
            if (c == '\t') {
                val spaces = TAB_WIDTH - out.length % TAB_WIDTH
                repeat(spaces) { out.append(' ') }
            } else {
                out.append(c)
            }
        }
        return out.toString()
    }

    // --- Block parsing --------------------------------------------------------------------------------------------

    private fun parseBlocks(lines: List<String>, depth: Int): List<MdBlock> {
        val blocks = ArrayList<MdBlock>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line.isBlank() -> i++
                fenceOpening(line) != null -> i = parseFence(lines, i, blocks, depth)
                indentOf(line) >= CODE_INDENT -> i = parseIndentedCode(lines, i, blocks)
                isThematicBreak(line) -> {
                    blocks += MdBlock.Rule
                    i++
                }
                atxHeading(line) != null -> {
                    blocks += atxHeading(line) ?: MdBlock.Paragraph(line)
                    i++
                }
                isQuote(line) && depth < MAX_DEPTH -> i = parseQuote(lines, i, depth, blocks)
                listMarker(line) != null && depth < MAX_DEPTH -> i = parseList(lines, i, depth, blocks)
                tableAt(lines, i) -> i = parseTable(lines, i, blocks)
                else -> i = parseParagraph(lines, i, depth, blocks)
            }
        }
        return blocks
    }

    private data class Fence(val indent: Int, val char: Char, val length: Int, val info: String)

    private fun fenceOpening(line: String): Fence? {
        val indent = indentOf(line)
        if (indent > 3) return null
        val rest = line.substring(indent)
        val char = rest.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
        val length = rest.takeWhile { it == char }.length
        if (length < 3) return null
        val info = rest.substring(length).trim()
        if (char == '`' && '`' in info) return null
        return Fence(indent, char, length, info)
    }

    private fun isFenceClose(line: String, fence: Fence): Boolean {
        val indent = indentOf(line)
        if (indent > 3) return false
        val rest = line.substring(indent)
        val run = rest.takeWhile { it == fence.char }.length
        return run >= fence.length && rest.substring(run).isBlank()
    }

    private fun parseFence(lines: List<String>, start: Int, blocks: MutableList<MdBlock>, depth: Int): Int {
        val fence = fenceOpening(lines[start]) ?: return start + 1
        val body = ArrayList<String>()
        var i = start + 1
        while (i < lines.size && !isFenceClose(lines[i], fence)) {
            body += removeIndent(lines[i], fence.indent)
            i++
        }
        // An unclosed fence runs to the end of the body, as in CommonMark.
        val language = fence.info.split(' ').firstOrNull()?.takeIf { it.isNotEmpty() }
        val suggestion = depth == 0 && i < lines.size && language == Suggestions.INFO
        blocks += MdBlock.Code(language, body.joinToString("\n"), suggestion, if (suggestion) (start + 1) until i else null)
        return if (i < lines.size) i + 1 else i
    }

    private fun parseIndentedCode(lines: List<String>, start: Int, blocks: MutableList<MdBlock>): Int {
        val body = ArrayList<String>()
        var i = start
        while (i < lines.size && (lines[i].isBlank() || indentOf(lines[i]) >= CODE_INDENT)) {
            body += removeIndent(lines[i], CODE_INDENT)
            i++
        }
        while (body.isNotEmpty() && body.last().isBlank()) body.removeAt(body.lastIndex)
        blocks += MdBlock.Code(null, body.joinToString("\n"))
        return i
    }

    private fun isThematicBreak(line: String): Boolean {
        if (indentOf(line) > 3) return false
        val chars = line.filterNot { it == ' ' }
        return chars.length >= 3 && chars.first() in "*-_" && chars.all { it == chars.first() }
    }

    private fun atxHeading(line: String): MdBlock.Heading? {
        val indent = indentOf(line)
        if (indent > 3) return null
        val rest = line.substring(indent)
        val level = rest.takeWhile { it == '#' }.length
        if (level !in 1..6) return null
        if (rest.length > level && rest[level] != ' ') return null
        var text = rest.substring(level).trim()
        // A closing run of '#' preceded by a space is not part of the heading.
        val closing = text.trimEnd('#')
        if (closing.isEmpty() || closing.endsWith(' ')) text = closing.trim()
        return MdBlock.Heading(level, text)
    }

    private fun setextLevel(line: String): Int? {
        if (indentOf(line) > 3) return null
        val text = line.trim()
        if (text.isEmpty()) return null
        return when {
            text.all { it == '=' } -> 1
            text.all { it == '-' } -> 2
            else -> null
        }
    }

    private fun isQuote(line: String): Boolean = indentOf(line) <= 3 && line.trimStart().startsWith(">")

    private fun stripQuote(line: String): String {
        val rest = line.trimStart().removePrefix(">")
        return if (rest.startsWith(" ")) rest.substring(1) else rest
    }

    private fun parseQuote(lines: List<String>, start: Int, depth: Int, blocks: MutableList<MdBlock>): Int {
        val inner = ArrayList<String>()
        var i = start
        while (i < lines.size) {
            val line = lines[i]
            when {
                isQuote(line) -> inner += stripQuote(line)
                // A lazy continuation line: plain text directly after quoted paragraph text.
                line.isNotBlank() && inner.isNotEmpty() && inner.last().isNotBlank() && !startsBlock(line) -> inner += line
                else -> break
            }
            i++
        }
        blocks += MdBlock.Quote(parseBlocks(inner, depth + 1))
        return i
    }

    private data class ListMarker(val ordered: Boolean, val bullet: Char, val number: Int, val contentIndent: Int, val empty: Boolean)

    private fun listMarker(line: String): ListMarker? {
        val indent = indentOf(line)
        if (indent > 3) return null
        val rest = line.substring(indent)
        val first = rest.firstOrNull() ?: return null
        val (ordered, bullet, number, markerWidth) = when {
            first in "-+*" -> Quad(false, first, 0, 1)
            first.isDigit() -> {
                val digits = rest.takeWhile { it.isDigit() }
                if (digits.length > 9) return null
                val delimiter = rest.getOrNull(digits.length) ?: return null
                if (delimiter != '.' && delimiter != ')') return null
                Quad(true, delimiter, digits.toInt(), digits.length + 1)
            }
            else -> return null
        }
        val after = rest.substring(markerWidth)
        if (after.isNotEmpty() && after[0] != ' ') return null
        val empty = after.isBlank()
        val spaces = after.takeWhile { it == ' ' }.length
        val padding = if (empty || spaces > 4) 1 else spaces
        return ListMarker(ordered, bullet, number, indent + markerWidth + padding, empty)
    }

    private data class Quad(val ordered: Boolean, val bullet: Char, val number: Int, val width: Int)

    private fun parseList(lines: List<String>, start: Int, depth: Int, blocks: MutableList<MdBlock>): Int {
        val first = listMarker(lines[start]) ?: return start + 1
        val items = ArrayList<List<MdBlock>>()
        var loose = false
        var i = start
        while (i < lines.size) {
            val marker = listMarker(lines[i])
            if (marker == null || marker.ordered != first.ordered || marker.bullet != first.bullet || isThematicBreak(lines[i])) break
            val content = ArrayList<String>()
            content += if (marker.empty) "" else lines[i].substring(minOf(marker.contentIndent, lines[i].length))
            i++
            var sawBlank = false
            while (i < lines.size) {
                val line = lines[i]
                if (line.isBlank()) {
                    content += ""
                    sawBlank = true
                    i++
                    continue
                }
                if (indentOf(line) >= marker.contentIndent) {
                    content +=removeIndent(line, marker.contentIndent)
                    sawBlank = false
                    i++
                    continue
                }
                if (!sawBlank && !startsBlock(line) && listMarker(line) == null && content.lastOrNull()?.isNotBlank() == true) {
                    content += line
                    i++
                    continue
                }
                break
            }
            // Blank lines at the end of an item separate it from the next one.
            var trailingBlank = false
            while (content.size > 1 && content.last().isBlank()) {
                content.removeAt(content.lastIndex)
                trailingBlank = true
            }
            if (hasBlankBetweenBlocks(content)) loose = true
            items += parseBlocks(content, depth + 1)
            if (trailingBlank) {
                val next = lines.getOrNull(i)?.let(::listMarker)
                if (next != null && next.ordered == first.ordered && next.bullet == first.bullet) loose = true else break
            }
        }
        blocks += MdBlock.ListBlock(first.ordered, first.number, !loose, items)
        return i
    }

    private fun hasBlankBetweenBlocks(content: List<String>): Boolean {
        val firstText = content.indexOfFirst { it.isNotBlank() }
        val lastText = content.indexOfLast { it.isNotBlank() }
        if (firstText < 0) return false
        var inFence: Fence? = null
        for (index in firstText..lastText) {
            val line = content[index]
            val fence = inFence
            if (fence != null) {
                if (isFenceClose(line, fence)) inFence = null
                continue
            }
            inFence = fenceOpening(line)
            if (line.isBlank() && indentOf(content.getOrElse(index + 1) { "" }) < CODE_INDENT) return true
        }
        return false
    }

    private fun splitCells(line: String): List<String> {
        var text = line.trim()
        if (text.startsWith("|")) text = text.substring(1)
        if (text.endsWith("|") && !text.endsWith("\\|")) text = text.substring(0, text.length - 1)
        val cells = ArrayList<String>()
        val cell = StringBuilder()
        var index = 0
        while (index < text.length) {
            val c = text[index]
            if (c == '\\' && text.getOrNull(index + 1) == '|') {
                cell.append('|')
                index += 2
                continue
            }
            if (c == '|') {
                cells += cell.toString().trim()
                cell.clear()
            } else {
                cell.append(c)
            }
            index++
        }
        cells += cell.toString().trim()
        return cells
    }

    private fun delimiterRow(line: String): List<String?>? {
        if ('-' !in line || indentOf(line) > 3) return null
        val cells = splitCells(line)
        if (cells.isEmpty()) return null
        return cells.map { cell ->
            if (!DELIMITER_CELL.matches(cell)) return null
            when {
                cell.startsWith(":") && cell.endsWith(":") -> "center"
                cell.endsWith(":") -> "right"
                cell.startsWith(":") -> "left"
                else -> null
            }
        }
    }

    private fun tableAt(lines: List<String>, index: Int): Boolean {
        val header = lines[index]
        if ('|' !in header || indentOf(header) > 3) return false
        val delimiter = lines.getOrNull(index + 1)?.let(::delimiterRow) ?: return false
        return splitCells(header).size == delimiter.size
    }

    private fun parseTable(lines: List<String>, start: Int, blocks: MutableList<MdBlock>): Int {
        val alignments = delimiterRow(lines[start + 1]).orEmpty().take(MAX_TABLE_COLUMNS)
        val columns = alignments.size
        fun fit(cells: List<String>) = List(columns) { cells.getOrElse(it) { "" } }
        val header = fit(splitCells(lines[start]))
        val rows = ArrayList<List<String>>()
        var i = start + 2
        while (i < lines.size && lines[i].isNotBlank() && '|' in lines[i] && !startsBlock(lines[i])) {
            if (rows.size < MAX_TABLE_ROWS) rows += fit(splitCells(lines[i]))
            i++
        }
        blocks += MdBlock.Table(alignments, header, rows)
        return i
    }

    private fun parseParagraph(lines: List<String>, start: Int, depth: Int, blocks: MutableList<MdBlock>): Int {
        val text = ArrayList<String>()
        var i = start
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) break
            if (text.isNotEmpty()) {
                val level = setextLevel(line)
                if (level != null) {
                    blocks += MdBlock.Heading(level, text.joinToString("\n") { it.trim() })
                    return i + 1
                }
                if (startsBlock(line) || tableAt(lines, i)) break
            }
            text += line
            i++
        }
        val remaining = takeReferenceDefinitions(text)
        if (remaining.isNotEmpty()) blocks += MdBlock.Paragraph(remaining.joinToString("\n") { it.trimStart() })
        return if (i == start) start + 1 else i
    }

    /** Whether [line] starts a block that interrupts a paragraph. */
    private fun startsBlock(line: String): Boolean =
        fenceOpening(line) != null || isThematicBreak(line) || atxHeading(line) != null || isQuote(line) ||
            listMarker(line)?.let { !it.empty && (!it.ordered || it.number == 1) } == true

    private fun takeReferenceDefinitions(text: List<String>): List<String> {
        var index = 0
        while (index < text.size) {
            val match = REFERENCE_DEFINITION.matchEntire(text[index]) ?: break
            val label = normalizeLabel(match.groupValues[1])
            if (label.isNotEmpty() && label !in references && references.size < MAX_REFERENCES) {
                references[label] = LinkReference(match.groupValues[2].removeSurrounding("<", ">"))
            }
            index++
        }
        return text.subList(index, text.size)
    }

    // --- Writing --------------------------------------------------------------------------------------------------

    private fun inline(text: String): String =
        InlineRenderer(options, references, images, depth = 0, inLink = false).render(text)

    private fun writeBlocks(blocks: List<MdBlock>, out: StringBuilder, tight: Boolean) {
        for (block in blocks) {
            when (block) {
                is MdBlock.Paragraph ->
                    if (tight) out.append(inline(block.text)).append('\n') else out.append("<p>").append(inline(block.text)).append("</p>\n")
                is MdBlock.Heading -> out.append("<h").append(block.level).append('>').append(inline(block.text))
                    .append("</h").append(block.level).append(">\n")
                is MdBlock.Code -> {
                    val language = block.language?.let(::languageLabel)
                    if (block.suggestion && withLanguageLabels) {
                        // The text proposed for the commented lines, under a header that says so.
                        out.append("<div class=\"bb-suggestion\">").append(Html.escape(UiCommentBundle.message("suggestion.header"))).append("</div>")
                        // Not a "code" element inside: the pane would replace the two with a block of its own colours.
                        options.replacedLines?.let { out.append("<pre class=\"bb-suggestion-replaced\">").append(Html.escape(it)).append("</pre>") }
                        out.append("<pre class=\"bb-suggestion-code\">").append(Html.escape(block.code)).append("</pre>\n")
                        continue
                    }
                    if (language != null && withLanguageLabels) {
                        out.append("<div class=\"bb-code-language\">").append(Html.escape(language)).append("</div>")
                    }
                    out.append("<pre class=\"bb-code\"><code>").append(Html.escape(block.code)).append("</code></pre>\n")
                }
                is MdBlock.Quote -> {
                    out.append("<blockquote>")
                    writeBlocks(block.children, out, tight = false)
                    out.append("</blockquote>\n")
                }
                is MdBlock.ListBlock -> {
                    if (block.ordered) {
                        out.append("<ol")
                        if (block.start != 1) out.append(" start=\"").append(block.start).append('"')
                        out.append('>')
                    } else {
                        out.append("<ul>")
                    }
                    for (item in block.items) {
                        out.append("<li>")
                        writeBlocks(item, out, tight = block.tight)
                        out.append("</li>")
                    }
                    out.append(if (block.ordered) "</ol>\n" else "</ul>\n")
                }
                is MdBlock.Table -> writeTable(block, out)
                MdBlock.Rule -> out.append("<hr>\n")
            }
        }
    }

    private fun writeTable(table: MdBlock.Table, out: StringBuilder) {
        fun row(cells: List<String>, tag: String) {
            out.append("<tr>")
            cells.forEachIndexed { index, cell ->
                out.append('<').append(tag)
                table.alignments.getOrNull(index)?.let { out.append(" align=\"").append(it).append('"') }
                out.append('>').append(inline(cell)).append("</").append(tag).append('>')
            }
            out.append("</tr>")
        }
        out.append("<table class=\"bb-table\">")
        row(table.header, "th")
        table.rows.forEach { row(it, "td") }
        out.append("</table>\n")
    }

    private fun languageLabel(info: String): String? {
        val label = info.filter { it.isLetterOrDigit() || it in "+#-._" }.take(MAX_LANGUAGE_LENGTH)
        return label.ifEmpty { null }
    }

    companion object {
        private const val TAB_WIDTH = 4
        private const val CODE_INDENT = 4
        private const val LINE_SEARCH = 1_000

        /** Deepest nesting of block quotes and lists; deeper markers are shown as text. */
        const val MAX_DEPTH: Int = 16
        private const val MAX_TABLE_COLUMNS = 32
        private const val MAX_TABLE_ROWS = 1_000
        private const val MAX_REFERENCES = 500
        private const val MAX_LANGUAGE_LENGTH = 32

        private val DELIMITER_CELL = Regex(""":?-+:?""")
        private val REFERENCE_DEFINITION = Regex("""^ {0,3}\[([^\]\[]{1,999})\]:[ ]*(<[^<>\n]*>|\S+)(?:[ ]+(?:"[^"]*"|'[^']*'|\([^()]*\)))?[ ]*$""")
        private val TAG = Regex("<[^>]*>")
        private val SEPARATING_TAG = Regex("</?(?:td|th|tr|li|br|hr|div)\\b[^>]*>")
        private val SPACES = Regex(" {2,}")

        fun indentOf(line: String): Int = line.takeWhile { it == ' ' }.length

        fun removeIndent(line: String, count: Int): String {
            val spaces = minOf(indentOf(line), count)
            return line.substring(spaces)
        }

        fun normalizeLabel(label: String): String = label.trim().lowercase().replace(WHITESPACE, " ")

        private val WHITESPACE = Regex("\\s+")
    }
}

/** A link reference definition's destination, as written. */
internal data class LinkReference(val destination: String)
