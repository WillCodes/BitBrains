package org.willcodes.bitbrains.ui.comment

import org.willcodes.bitbrains.ui.comment.impl.MdBlock

/**
 * A code suggestion in a comment: the text proposed for the lines the comment is on, exactly as written in the comment
 * (indentation and tabs kept; lines separated by `\n`). [index] counts the comment's suggestions from 0.
 */
internal data class Suggestion(
    val index: Int,
    /** The proposed lines; none when the block is empty, which proposes removing the lines. */
    val lines: List<String>,
    /**
     * True when the text holds characters that do not show (direction controls, zero-width and other format characters,
     * NUL and other control characters but the tab): what would be written is not what is shown, so it is never applied.
     */
    val hidesCharacters: Boolean = false,
    /**
     * True when the block is not shown exactly as written: it ends where the shown part of the comment was cut (its
     * closing fence may be only the start of a longer line), or tabs in a block indented by its fence show as other
     * spacing than is written. Never applied.
     */
    val notShownAsWritten: Boolean = false,
) {
    /** The proposed lines separated by `\n`. */
    val text: String get() = lines.joinToString("\n")
}

/**
 * Code suggestions as Bitbucket comments carry them: a fenced code block whose info string is `suggestion`, written in
 * an inline comment whose lines are the ones to replace. Bitbucket itself treats the block as ordinary code; writing,
 * finding and applying it is done here. Pure functions.
 */
internal object Suggestions {
    /** The info string that marks a fenced block as a suggestion. */
    const val INFO: String = "suggestion"

    private const val MIN_FENCE = 3
    private const val MAX_FENCE_INDENT = 3

    /**
     * A suggestion block proposing [lines] (the lines' text, separated by `\n`), ending with a line break. Its fence is
     * longer than any run of backticks in [lines], so a line holding backticks never closes it early.
     */
    fun block(lines: String): String {
        val text = lines.replace("\r\n", "\n").replace('\r', '\n')
        val longestRun = BACKTICKS.findAll(text).maxOfOrNull { it.value.length } ?: 0
        val fence = "`".repeat(maxOf(MIN_FENCE, longestRun + 1))
        return "$fence$INFO\n$text\n$fence\n"
    }

    /**
     * The suggestions shown when [markdown], a comment's raw text, is rendered with [options], in order: exactly the
     * blocks the rendering shows under a "Suggestion" header, so what is applied is what was shown. Those are the
     * fenced blocks at the top level of the text (not inside a quote or a list) whose info string is `suggestion` and
     * that are closed by their fence within the part of the text shown. Their text is taken from the raw text, as
     * written, with the fence's indentation removed.
     */
    fun find(markdown: String, options: MarkdownOptions = MarkdownOptions()): List<Suggestion> =
        if (!markdown.contains(INFO)) emptyList() else CommentMarkdown.render(markdown, options).suggestions

    /**
     * The suggestions among the top-level [blocks] the renderer read from [source] (the part of a comment rendered), with
     * their lines taken from [source] itself rather than from the cleaned-up text the renderer shows.
     */
    internal fun fromBlocks(source: String, blocks: List<MdBlock>, truncated: Boolean = false): List<Suggestion> {
        val code = blocks.filterIsInstance<MdBlock.Code>().filter { it.suggestion && it.sourceLines != null }
        if (code.isEmpty()) return emptyList()
        val raw = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        return code.mapIndexedNotNull { index, block ->
            val range = block.sourceLines ?: return@mapIndexedNotNull null
            if (range.first < 1 || range.last >= raw.size) return@mapIndexedNotNull null
            val indent = raw[range.first - 1].takeWhile { it == ' ' }.length.coerceAtMost(MAX_FENCE_INDENT)
            val lines = range.map { removeIndent(raw[it], indent) }
            // The closing fence on the last line of a cut text may be the start of a line that goes on past the cut.
            val reachesCut = truncated && range.last + 1 >= raw.lastIndex
            // The renderer widens tabs before taking off the fence's indentation, so they would show as other spacing.
            val tabsShift = indent > 0 && range.any { '\t' in raw[it] }
            Suggestion(index, lines, lines.any(::hidesCharacters), reachesCut || tabsShift)
        }
    }

    /** True when [text] holds a character that does not show as itself: format (Cf), line or paragraph separators, controls but the tab. */
    fun hidesCharacters(text: String): Boolean = text.codePoints().anyMatch { c ->
        c != '\t'.code && (Character.isISOControl(c) || Character.getType(c).toByte().let {
            it == Character.FORMAT || it == Character.LINE_SEPARATOR || it == Character.PARAGRAPH_SEPARATOR || it == Character.SURROGATE
        })
    }

    /**
     * Lines [first] to [last] (1-based, inclusive) of [text], separated by `\n` and without the last line's break; null
     * when the text has fewer lines.
     */
    fun linesOf(text: CharSequence, first: Int, last: Int): String? {
        if (first < 1 || last < first) return null
        val lines = text.toString().replace("\r\n", "\n").split('\n')
        // A text ending with a line break has no line after it.
        val count = if (lines.size > 1 && lines.last().isEmpty()) lines.size - 1 else lines.size
        if (last > count) return null
        return lines.subList(first - 1, last).joinToString("\n")
    }

    /** True when [markdown] holds at least one suggestion ([find]). */
    fun hasAny(markdown: String): Boolean = markdown.contains(INFO) && find(markdown).isNotEmpty()

    private fun removeIndent(line: String, count: Int): String {
        var removed = 0
        while (removed < count && removed < line.length && line[removed] == ' ') removed++
        return line.substring(removed)
    }

    private val BACKTICKS = Regex("`+")
}
