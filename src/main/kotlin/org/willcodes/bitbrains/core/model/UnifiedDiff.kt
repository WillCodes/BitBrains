package org.willcodes.bitbrains.core.model

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * One line of a hunk: its [kind] and its [text] without the leading marker and the line terminator.
 *
 * [noNewlineAfter] is true when a `\ No newline at end of file` marker follows the line. [carriageReturn] is true
 * when the line ended in `\r\n` in the diff. Equality ignores [carriageReturn]: the same line read from a diff with
 * `\r\n` endings equals its reading from one with `\n` endings.
 */
internal class HunkLine(
    val kind: Kind,
    val text: String,
    val noNewlineAfter: Boolean = false,
    val carriageReturn: Boolean = false,
) {
    /** What a line of a hunk does: it exists on both sides, only on the old side, or only on the new side. */
    enum class Kind { CONTEXT, REMOVED, ADDED }

    override fun equals(other: Any?): Boolean =
        other is HunkLine && other.kind == kind && other.text == text && other.noNewlineAfter == noNewlineAfter

    override fun hashCode(): Int = (kind.hashCode() * 31 + text.hashCode()) * 31 + noNewlineAfter.hashCode()

    override fun toString(): String = "HunkLine($kind, $text${if (noNewlineAfter) ", no newline" else ""})"
}

/**
 * One `@@ -oldStart,oldCount +newStart,newCount @@` block with its [lines]. A count omitted in the header is 1.
 * For a side with a count of 0 the start names the line before the change (0 at the top of the file).
 *
 * [complete] is false when the diff ended, or held a line that cannot belong to the hunk, before the lines the header
 * counts were read; [lines] then holds the lines read up to that point.
 */
internal data class Hunk(
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
    val lines: List<HunkLine>,
    val complete: Boolean = true,
)

/**
 * The part of a unified diff that concerns one file.
 *
 * [oldPath] is null for an added file and [newPath] is null for a deleted file; both are repository-relative with
 * the `a/` and `b/` prefixes removed. [binary] is true when the file changed as binary content, in which case
 * [hunks] is empty. [text] is the exact section text, from its `diff --git` line up to, not including, the next
 * one, so it can be handed on alone. [broken] is true when a hunk header could not be read or a hunk is not
 * [Hunk.complete]: the file's text cannot be rebuilt from its hunks then.
 */
internal data class FileDiff(
    val oldPath: String?,
    val newPath: String?,
    val hunks: List<Hunk>,
    val binary: Boolean,
    val text: String,
    val broken: Boolean = false,
) {
    val isAdded: Boolean get() = oldPath == null
    val isDeleted: Boolean get() = newPath == null
    val isRenamed: Boolean get() = oldPath != null && newPath != null && oldPath != newPath
}

/**
 * The reading of a whole unified diff: its [files] in order, and whether the text was [wellFormed]. A diff that is not
 * well formed still gives every file section whose paths could be told, with what could be read of it.
 */
internal data class ParsedDiff(val files: List<FileDiff>, val wellFormed: Boolean)

/**
 * Reads git-style unified diffs, the form `git diff` prints and Bitbucket Cloud returns.
 *
 * - Understands `diff --git` sections with their extended headers (renames, new and deleted files, modes, index
 *   lines), `---` and `+++` lines, binary markers, hunks and `\ No newline at end of file` markers.
 * - Lines may end in `\n` or `\r\n`. Paths that git quoted (C-style escapes, octal bytes read as UTF-8) are decoded.
 * - Paths come from `rename from` / `rename to` and from the `---` / `+++` lines in preference to the
 *   `diff --git` line, which is ambiguous for paths with spaces; that line is used only when it is unambiguous.
 * - Hunks are read by their header counts, so removed lines that look like headers do not confuse the reader.
 *
 * [read] never gives up: text it cannot place is skipped and the result marked not well formed. [parse] is the strict
 * reading, which gives nothing for such text.
 */
internal object UnifiedDiff {
    private const val GIT_LINE = "diff --git "
    private val HUNK_HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@(?: .*)?$""")

    /**
     * The file sections of [diff] in order; an empty list for blank input; null when the text is malformed
     * (text before the first section, a hunk outside a section, a hunk whose lines do not match its header
     * counts, an unknown header line, or paths that cannot be determined). Never throws.
     */
    fun parse(diff: String): List<FileDiff>? = read(diff).takeIf { it.wellFormed }?.files

    /**
     * Every file section of [diff] that can be read, in order, and whether the whole text was well formed in the
     * sense of [parse]. Text outside a file section and unknown header lines are skipped; a hunk that does not add up
     * to its header is kept as far as it was read and marks its file [FileDiff.broken]; a section whose paths cannot
     * be told is left out. Never throws.
     */
    fun read(diff: String): ParsedDiff {
        if (diff.isBlank()) return ParsedDiff(emptyList(), true)
        val lines = splitLines(diff)
        val files = mutableListOf<FileDiff>()
        var wellFormed = true
        var index = 0
        while (index < lines.size && !lines[index].text.startsWith(GIT_LINE)) {
            wellFormed = false
            index++
        }
        while (index < lines.size) {
            val section = parseSection(lines, index, diff)
            section.file?.let { files += it }
            if (!section.wellFormed) wellFormed = false
            index = section.next
        }
        return ParsedDiff(files, wellFormed)
    }

    private class Line(val text: String, val start: Int, val carriageReturn: Boolean)

    private class Section(val file: FileDiff?, val next: Int, val wellFormed: Boolean)

    private class Quoted(val value: String, val end: Int)

    private class PatchPath(val path: String?)

    private class ReadHunk(val hunk: Hunk?, val next: Int, val wellFormed: Boolean)

    private fun splitLines(diff: String): List<Line> {
        val lines = ArrayList<Line>()
        var start = 0
        while (start < diff.length) {
            val newline = diff.indexOf('\n', start)
            val end = if (newline < 0) diff.length else newline
            val raw = diff.substring(start, end)
            val carriageReturn = raw.endsWith('\r')
            lines += Line(if (carriageReturn) raw.dropLast(1) else raw, start, carriageReturn)
            start = if (newline < 0) diff.length else newline + 1
        }
        return lines
    }

    private fun parseSection(lines: List<Line>, begin: Int, diff: String): Section {
        var wellFormed = true
        var renameFrom: String? = null
        var renameTo: String? = null
        var minus: PatchPath? = null
        var plus: PatchPath? = null
        var markedAdded = false
        var markedDeleted = false
        var binary = false
        var broken = false
        var index = begin + 1

        while (index < lines.size) {
            val text = lines[index].text
            if (text.startsWith("@@") || text.startsWith(GIT_LINE)) break
            when {
                text.startsWith("rename from ") ->
                    unquoteWhole(text.removePrefix("rename from "))?.let { renameFrom = it } ?: run { wellFormed = false }
                text.startsWith("rename to ") ->
                    unquoteWhole(text.removePrefix("rename to "))?.let { renameTo = it } ?: run { wellFormed = false }
                text.startsWith("new file mode ") -> markedAdded = true
                text.startsWith("deleted file mode ") -> markedDeleted = true
                text.startsWith("old mode ") || text.startsWith("new mode ") ||
                    text.startsWith("similarity index ") || text.startsWith("dissimilarity index ") ||
                    text.startsWith("index ") -> Unit
                text.startsWith("--- ") ->
                    patchPath(text.removePrefix("--- "), "a/")?.let { minus = it } ?: run { wellFormed = false }
                text.startsWith("+++ ") ->
                    patchPath(text.removePrefix("+++ "), "b/")?.let { plus = it } ?: run { wellFormed = false }
                text.startsWith("Binary files ") && text.endsWith(" differ") -> binary = true
                text == "GIT binary patch" -> {
                    binary = true
                    index++
                    while (index < lines.size && !lines[index].text.startsWith(GIT_LINE)) index++
                    continue
                }
                else -> wellFormed = false
            }
            index++
        }

        val hunks = mutableListOf<Hunk>()
        while (index < lines.size && !lines[index].text.startsWith(GIT_LINE)) {
            if (!lines[index].text.startsWith("@@")) {
                // Text after a hunk that is neither another hunk nor the next file.
                wellFormed = false
                index = skipToNextHunk(lines, index + 1)
                continue
            }
            val read = parseHunk(lines, index)
            if (!read.wellFormed) wellFormed = false
            val hunk = read.hunk
            if (hunk == null || !hunk.complete) broken = true
            if (hunk != null) hunks += hunk
            index = read.next
        }
        if ((minus == null) != (plus == null)) wellFormed = false
        if (hunks.isNotEmpty() && (minus == null || binary)) wellFormed = false

        val gitPaths = splitGitLine(lines[begin].text.removePrefix(GIT_LINE))
        val added = markedAdded || (minus != null && minus.path == null)
        val deleted = markedDeleted || (plus != null && plus.path == null)
        val oldPath = if (added) null else renameFrom ?: minus?.path ?: gitPaths?.first
        val newPath = if (deleted) null else renameTo ?: plus?.path ?: gitPaths?.second
        val end = if (index < lines.size) lines[index].start else diff.length
        if ((!added && oldPath == null) || (!deleted && newPath == null)) return Section(null, index, false)

        val file = FileDiff(
            oldPath = oldPath,
            newPath = newPath,
            hunks = if (binary) emptyList() else hunks,
            binary = binary,
            text = diff.substring(lines[begin].start, end),
            broken = broken && !binary,
        )
        return Section(file, index, wellFormed)
    }

    /** The index of the next hunk header or file section at or after [from]. */
    private fun skipToNextHunk(lines: List<Line>, from: Int): Int {
        var index = from
        while (index < lines.size && !lines[index].text.startsWith("@@") && !lines[index].text.startsWith(GIT_LINE)) index++
        return index
    }

    private fun parseHunk(lines: List<Line>, header: Int): ReadHunk {
        val match = HUNK_HEADER.matchEntire(lines[header].text)
        val groups = match?.groupValues
        val oldStart = groups?.get(1)?.toIntOrNull()
        val oldCount = groups?.get(2)?.let { if (it.isEmpty()) 1 else it.toIntOrNull() }
        val newStart = groups?.get(3)?.toIntOrNull()
        val newCount = groups?.get(4)?.let { if (it.isEmpty()) 1 else it.toIntOrNull() }
        if (oldStart == null || oldCount == null || newStart == null || newCount == null) {
            return ReadHunk(null, skipToNextHunk(lines, header + 1), false)
        }

        var wellFormed = true
        var oldLeft = oldCount
        var newLeft = newCount
        val body = mutableListOf<HunkLine>()
        var index = header + 1
        while (index < lines.size) {
            val line = lines[index]
            val text = line.text
            if (text.startsWith("\\")) {
                val last = body.lastIndex
                if (last < 0) {
                    wellFormed = false
                } else {
                    val previous = body[last]
                    body[last] = HunkLine(previous.kind, previous.text, noNewlineAfter = true, carriageReturn = previous.carriageReturn)
                }
                index++
                continue
            }
            if (oldLeft == 0 && newLeft == 0) break
            val kind = when {
                text.isEmpty() || text[0] == ' ' -> HunkLine.Kind.CONTEXT
                text[0] == '-' -> HunkLine.Kind.REMOVED
                text[0] == '+' -> HunkLine.Kind.ADDED
                else -> null
            }
            val fits = when (kind) {
                HunkLine.Kind.CONTEXT -> oldLeft > 0 && newLeft > 0
                HunkLine.Kind.REMOVED -> oldLeft > 0
                HunkLine.Kind.ADDED -> newLeft > 0
                null -> false
            }
            if (kind == null || !fits) break
            when (kind) {
                HunkLine.Kind.CONTEXT -> {
                    oldLeft--
                    newLeft--
                }
                HunkLine.Kind.REMOVED -> oldLeft--
                HunkLine.Kind.ADDED -> newLeft--
            }
            body += HunkLine(kind, text.drop(1), carriageReturn = line.carriageReturn)
            index++
        }
        val complete = oldLeft == 0 && newLeft == 0
        val next = if (complete) index else skipToNextHunk(lines, index)
        return ReadHunk(Hunk(oldStart, oldCount, newStart, newCount, body, complete), next, wellFormed && complete)
    }

    /** The path on a `---` or `+++` line ([rest] is what follows the marker); a null path means `/dev/null`. */
    private fun patchPath(rest: String, prefix: String): PatchPath? {
        val raw = if (rest.startsWith("\"")) {
            val quoted = readQuoted(rest, 0) ?: return null
            if (quoted.end < rest.length && rest[quoted.end] != '\t') return null
            quoted.value
        } else {
            rest.substringBefore('\t')
        }
        if (raw == "/dev/null") return PatchPath(null)
        val path = raw.removePrefix(prefix)
        return if (path.isBlank()) null else PatchPath(path)
    }

    private fun unquoteWhole(text: String): String? {
        if (!text.startsWith("\"")) return text.takeIf { it.isNotBlank() }
        val quoted = readQuoted(text, 0) ?: return null
        return quoted.value.takeIf { quoted.end == text.length && it.isNotBlank() }
    }

    /** The two paths of a `diff --git` line (prefixes removed), or null when they cannot be told apart. */
    private fun splitGitLine(rest: String): Pair<String, String>? {
        if (rest.startsWith("\"")) {
            val first = readQuoted(rest, 0) ?: return null
            if (first.end >= rest.length || rest[first.end] != ' ') return null
            val second = unquoteWhole(rest.substring(first.end + 1)) ?: return null
            return first.value.removePrefix("a/") to second.removePrefix("b/")
        }
        val quotedSecond = rest.indexOf(" \"")
        if (quotedSecond > 0 && rest.endsWith("\"")) {
            val second = unquoteWhole(rest.substring(quotedSecond + 1)) ?: return null
            return rest.substring(0, quotedSecond).removePrefix("a/") to second.removePrefix("b/")
        }
        if (!rest.startsWith("a/")) return null
        val half = (rest.length - 5) / 2
        if (rest.length >= 7 && (rest.length - 5) % 2 == 0) {
            val path = rest.substring(2, 2 + half)
            if (rest == "a/$path b/$path") return path to path
        }
        val splits = Regex(" b/").findAll(rest).toList()
        if (splits.size != 1) return null
        val at = splits[0].range.first
        return rest.substring(2, at) to rest.substring(at + 3)
    }

    /** Decodes the quoted path starting at [start] (a `"`); escapes are C-style, octal escapes are UTF-8 bytes. */
    private fun readQuoted(text: String, start: Int): Quoted? {
        val bytes = ByteArrayOutputStream()
        var index = start + 1
        while (index < text.length) {
            val c = text[index]
            when {
                c == '"' -> {
                    val value = decodeUtf8(bytes.toByteArray()) ?: return null
                    return Quoted(value, index + 1)
                }
                c == '\\' -> {
                    index++
                    if (index >= text.length) return null
                    val escaped = text[index]
                    if (escaped in '0'..'7') {
                        var value = 0
                        var digits = 0
                        while (digits < 3 && index < text.length && text[index] in '0'..'7') {
                            value = value * 8 + (text[index] - '0')
                            index++
                            digits++
                        }
                        if (value > 255) return null
                        bytes.write(value)
                    } else {
                        val byte = when (escaped) {
                            'a' -> 7
                            'b' -> 8
                            'f' -> 12
                            'n' -> 10
                            'r' -> 13
                            't' -> 9
                            'v' -> 11
                            '\\' -> '\\'.code
                            '"' -> '"'.code
                            else -> return null
                        }
                        bytes.write(byte)
                        index++
                    }
                }
                else -> {
                    val codePoint = text.codePointAt(index)
                    bytes.write(String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8))
                    index += Character.charCount(codePoint)
                }
            }
        }
        return null
    }

    private fun decodeUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: CharacterCodingException) {
        null
    }
}
