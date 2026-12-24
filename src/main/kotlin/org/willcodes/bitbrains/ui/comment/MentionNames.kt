package org.willcodes.bitbrains.ui.comment

import org.willcodes.bitbrains.core.model.User

/**
 * Mentions shown by name while a comment is edited: Bitbucket needs `@{account id}` in the text, the editor shows
 * `@Display Name` in its place, and the text is written back exactly on saving. A mention is shown by name only when
 * that can be undone without doubt: the name belongs to one person, `@` and the name are not written anywhere in the
 * text already, the mention is not in code, and no word runs on before or after it. Pure functions.
 */
internal object MentionNames {
    /** A text as the editor shows it, and the mentions it shows by name: `@Name` to the mention as written. */
    data class Shown(val text: String, val names: Map<String, String>)

    private val RAW_MENTION = Regex("""@\{([^{}\s]{1,128})}""")

    /** [raw] with the mentions of people among [people] shown by name, where that can be undone exactly. */
    fun hide(raw: String, people: List<User>): Shown {
        if ('@' !in raw) return Shown(raw, emptyMap())
        val code = CodeRanges.of(raw)
        val byId = HashMap<String, User>()
        people.forEach { user ->
            user.accountId?.let { byId[it] = user }
            byId[key(user.uuid)] = user
        }
        val names = HashMap<String, String>()
        val result = StringBuilder()
        var last = 0
        for (match in RAW_MENTION.findAll(raw)) {
            val start = match.range.first
            val end = match.range.last + 1
            val id = match.groupValues[1]
            val user = byId[id] ?: byId[key(id)]
            val shown = user?.let { shownName(it, people) }?.let { "@$it" }
            val usable = shown != null && !code.contains(start) && !continuesWord(raw.getOrNull(start - 1)) && !continuesWord(raw.getOrNull(end)) &&
                !raw.contains(shown) && (names[shown] == null || names[shown] == match.value)
            if (!usable) continue
            result.append(raw, last, start).append(shown)
            names[requireNotNull(shown)] = match.value
            last = end
        }
        if (names.isEmpty()) return Shown(raw, emptyMap())
        result.append(raw, last, raw.length)
        val text = result.toString()
        // Shown by name only when saving gives back exactly what was written.
        return if (restore(text, names) == raw) Shown(text, names) else Shown(raw, emptyMap())
    }

    /** [text] with each mention shown by name (per [names]) outside code written as Bitbucket needs it. */
    fun restore(text: String, names: Map<String, String>): String {
        if (names.isEmpty() || '@' !in text) return text
        val code = CodeRanges.of(text)
        val longestFirst = names.keys.sortedByDescending { it.length }
        val result = StringBuilder()
        var index = 0
        while (index < text.length) {
            if (text[index] == '@' && !continuesWord(text.getOrNull(index - 1)) && !code.contains(index)) {
                val shown = longestFirst.firstOrNull { text.startsWith(it, index) && !continuesWord(text.getOrNull(index + it.length)) }
                if (shown != null) {
                    result.append(names.getValue(shown))
                    index += shown.length
                    continue
                }
            }
            result.append(text[index])
            index++
        }
        return result.toString()
    }

    /**
     * What completing a mention of [user] writes in [text]: `@Name` with the name now shown for the mention (added to
     * [names]), or the mention as Bitbucket needs it when a name would not be read back without doubt.
     */
    fun insertion(user: User, people: List<User>, text: String, names: MutableMap<String, String>): String {
        val raw = MentionCompletion.markup(user)
        val shown = shownName(user, people + user)?.let { "@$it" } ?: return raw
        val known = names[shown]
        if (known != null) return if (known == raw) shown else raw
        if (text.contains(shown)) return raw
        names[shown] = raw
        return shown
    }

    /** [user]'s name as a mention shows it, or null when it cannot be: empty, with characters of markup, or shared. */
    private fun shownName(user: User, people: List<User>): String? {
        val name = user.displayName.trim()
        if (name.isEmpty() || name.length > MAX_NAME || name.any { it.isISOControl() || it in MARKUP }) return null
        val uuid = key(user.uuid)
        val shared = people.any { other -> key(other.uuid) != uuid && other.displayName.trim().equals(name, ignoreCase = true) }
        return if (shared) null else name
    }

    private fun key(uuid: String) = uuid.trim().removeSurrounding("{", "}").lowercase()

    private fun continuesWord(c: Char?): Boolean = c != null && (c.isLetterOrDigit() || c == '_')

    private const val MAX_NAME = 80
    private const val MARKUP = "@{}[]()`*_~<>\\|#!"
}

/** The parts of a markdown text that are code: fenced blocks and inline code spans, as character ranges. */
internal class CodeRanges private constructor(private val ranges: List<IntRange>) {
    fun contains(index: Int): Boolean = ranges.any { index in it }

    companion object {
        private val FENCE = Regex("""^ {0,3}(`{3,}|~{3,})""")

        fun of(text: String): CodeRanges {
            val ranges = ArrayList<IntRange>()
            var offset = 0
            var fence: String? = null
            var fenceStart = 0
            for (line in text.split('\n')) {
                val opening = FENCE.find(line)?.groupValues?.get(1)
                when {
                    fence != null -> if (opening != null && opening[0] == fence[0] && opening.length >= fence.length && line.trim().all { it == fence[0] }) {
                        ranges += fenceStart until offset + line.length
                        fence = null
                    }
                    opening != null -> {
                        fence = opening
                        fenceStart = offset
                    }
                    else -> inlineCode(line, offset, ranges)
                }
                offset += line.length + 1
            }
            if (fence != null) ranges += fenceStart until text.length
            return CodeRanges(ranges)
        }

        /** Code spans of [line]: a run of backticks up to the next run of the same length. */
        private fun inlineCode(line: String, offset: Int, ranges: MutableList<IntRange>) {
            var i = 0
            while (i < line.length) {
                if (line[i] != '`') {
                    i++
                    continue
                }
                var run = i
                while (run < line.length && line[run] == '`') run++
                val ticks = line.substring(i, run)
                val close = closingRun(line, run, ticks.length)
                if (close < 0) {
                    i = run
                    continue
                }
                ranges += offset + i until offset + close + ticks.length
                i = close + ticks.length
            }
        }

        private fun closingRun(line: String, from: Int, length: Int): Int {
            var i = from
            while (i < line.length) {
                if (line[i] != '`') {
                    i++
                    continue
                }
                var run = i
                while (run < line.length && line[run] == '`') run++
                if (run - i == length) return i
                i = run
            }
            return -1
        }
    }
}
