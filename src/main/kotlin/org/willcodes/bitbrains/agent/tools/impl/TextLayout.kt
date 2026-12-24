package org.willcodes.bitbrains.agent.tools.impl

/**
 * The layout of a text an agent sends: blank lines at its start and end are left out and every run of blank lines is
 * made one empty line, so no part of it hides below blank lines in the prompt that shows it. A blank line holds
 * nothing but whitespace, no-break spaces included. Lines inside a fenced code block that is closed again (``` or ~~~)
 * are kept as written, as code and logs may need their blank lines; a fence that is never closed fences nothing.
 */
internal object TextLayout {
    fun tidy(text: String): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val fenced = fencedLines(lines)
        val out = ArrayList<String>(lines.size)
        var lastBlank = true
        lines.forEachIndexed { index, line ->
            when {
                index in fenced -> {
                    out += line
                    lastBlank = false
                }
                isBlank(line) -> {
                    if (!lastBlank) out += ""
                    lastBlank = true
                }
                else -> {
                    out += line
                    lastBlank = false
                }
            }
        }
        while (out.isNotEmpty() && isBlank(out.last())) out.removeAt(out.lastIndex)
        return out.joinToString("\n")
    }

    fun isBlank(line: String): Boolean = line.all { it.isWhitespace() || it == '\u00A0' || it == '\u2007' || it == '\u202F' }

    /** The indices of lines inside closed fenced code blocks, their fences included. */
    private fun fencedLines(lines: List<String>): Set<Int> {
        val fenced = HashSet<Int>()
        var index = 0
        while (index < lines.size) {
            val opening = fenceOf(lines[index])
            if (opening == null) {
                index++
                continue
            }
            val closing = (index + 1 until lines.size).firstOrNull { closes(lines[it], opening) }
            if (closing == null) {
                index++
                continue
            }
            for (i in index..closing) fenced += i
            index = closing + 1
        }
        return fenced
    }

    private fun fenceOf(line: String): String? {
        val trimmed = line.trimStart()
        val mark = trimmed.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
        val run = trimmed.takeWhile { it == mark }
        return run.takeIf { it.length >= MIN_FENCE }
    }

    private fun closes(line: String, opening: String): Boolean {
        val trimmed = line.trim()
        return trimmed.length >= opening.length && trimmed.all { it == opening.first() }
    }

    private const val MIN_FENCE = 3
}
