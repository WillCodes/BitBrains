package org.willcodes.bitbrains.core.jira

/**
 * A Jira issue key such as `SAMP-123`: a project key (an upper-case ASCII letter, then upper-case ASCII letters, digits
 * or underscores, [IssueKeyDetector.MIN_PROJECT_LENGTH] to [IssueKeyDetector.MAX_PROJECT_LENGTH] characters), a hyphen
 * and the issue's number (no leading zero).
 */
internal data class IssueKey(val project: String, val number: Long) {
    init {
        require(IssueKeyDetector.isProjectKey(project)) { "Not a project key" }
        require(number >= 1) { "Issue numbers start at 1" }
    }

    /** The key as Jira writes it, `PROJECT-NUMBER`. */
    val value: String get() = "$project-$number"

    override fun toString(): String = value

    companion object {
        /** [text] as an issue key when it is exactly one (no white space, upper case); null otherwise. */
        fun parse(text: String): IssueKey? = IssueKeyDetector.ANY.keyAt(text, 0)?.takeIf { it.range.last == text.length - 1 }?.key
    }
}

/** An issue key found in a text, at [range] (indices of the text's characters, inclusive). */
internal data class IssueKeyMatch(val key: IssueKey, val range: IntRange)

/**
 * Finds Jira issue keys in text written by people: pull request titles, branch names, descriptions and comments.
 *
 * The pattern is strict, so ordinary words and numbers are not taken for keys:
 * - Only upper-case ASCII letters, digits and underscores make a project key, starting with a letter; lower-case text
 *   (`samp-123`) and look-alike letters from other scripts are never keys. The number has no leading zero.
 * - A key stands on its own: not preceded by a letter, digit, underscore (in any script) or `@`, nor by a hyphen that
 *   follows an upper-case letter or digit (`ABC-SAMP-1`), and not followed by a letter or digit (an underscore may
 *   follow, as in the branch name `SAMP-123_login`), nor by a hyphen, dot or comma followed by a digit (`SHA-256-1`,
 *   `ISO-8859.1`, `CVE-2024-1234`, version numbers).
 * - Some well-known names that have the shape of a key (character sets, hash names, standards, processor and product
 *   names) are never keys unless
 *   they are among [projectKeys].
 * - When [projectKeys] is not empty, only keys of those projects are found.
 *
 * [findIn] reads plain text and skips anything inside a web address or between backticks; markdown is read by the
 * comment renderer, which asks [keyAt] only for ordinary text (never inside code, links or addresses).
 */
internal class IssueKeyDetector(projectKeys: Collection<String> = emptyList()) {
    /** The projects whose keys are found, upper case; empty for every project. */
    val projectKeys: Set<String> = projectKeys.map { it.trim() }.filter(::isProjectKey).toSet()

    /** The key starting exactly at [start] in [text], or null when none starts there. Never throws for any index. */
    fun keyAt(text: String, start: Int): IssueKeyMatch? {
        if (!mayStartAt(text, start)) return null
        var i = start + 1
        while (i < text.length && i - start <= MAX_PROJECT_LENGTH && isProjectChar(text[i])) i++
        val projectLength = i - start
        if (projectLength < MIN_PROJECT_LENGTH || projectLength > MAX_PROJECT_LENGTH) return null
        if (text.getOrNull(i) != '-') return null
        val numberStart = i + 1
        if (text.getOrNull(numberStart) !in '1'..'9') return null
        var end = numberStart
        while (end < text.length && text[end] in '0'..'9') end++
        if (end - numberStart > MAX_NUMBER_DIGITS) return null
        if (!endsWord(text, end)) return null
        val project = text.substring(start, i)
        if (projectKeys.isNotEmpty()) {
            if (project !in projectKeys) return null
        } else if (project in LOOK_ALIKES) {
            return null
        }
        val number = text.substring(numberStart, end).toLongOrNull() ?: return null
        return IssueKeyMatch(IssueKey(project, number), start until end)
    }

    /**
     * Every key in the plain text [text], in order, skipping web addresses (`scheme://…` up to the next white space)
     * and text between backticks. At most [limit] keys are returned.
     */
    fun findIn(text: String, limit: Int = DEFAULT_LIMIT): List<IssueKeyMatch> {
        val out = ArrayList<IssueKeyMatch>()
        val skipped = skippedRanges(text)
        var skipIndex = 0
        var i = 0
        while (i < text.length && out.size < limit) {
            while (skipIndex < skipped.size && skipped[skipIndex].last < i) skipIndex++
            val skip = skipped.getOrNull(skipIndex)
            if (skip != null && i in skip) {
                i = skip.last + 1
                continue
            }
            val match = keyAt(text, i)
            if (match != null) {
                out += match
                i = match.range.last + 1
            } else {
                i++
            }
        }
        return out
    }

    private fun endsWord(text: String, end: Int): Boolean {
        val after = text.getOrNull(end) ?: return true
        // Branch names often join the key and a description with an underscore: SAMP-123_login.
        if (after == '_') return true
        if (isWordChar(after)) return false
        if (after == '-' || after == '.' || after == ',') {
            val next = text.getOrNull(end + 1)
            if (next != null && next.isDigit()) return false
        }
        return true
    }

    private fun skippedRanges(text: String): List<IntRange> {
        val ranges = ArrayList<IntRange>()
        ADDRESS.findAll(text).forEach { ranges += it.range }
        CODE.findAll(text).forEach { ranges += it.range }
        return ranges.sortedBy { it.first }
    }

    companion object {
        const val MIN_PROJECT_LENGTH: Int = 2
        const val MAX_PROJECT_LENGTH: Int = 10
        private const val MAX_NUMBER_DIGITS = 9
        private const val DEFAULT_LIMIT = 50

        /** Finds keys of every project. */
        val ANY: IssueKeyDetector = IssueKeyDetector()

        /** Names with the shape of a key that are almost never one. */
        private val LOOK_ALIKES = setOf(
            "UTF", "UCS", "ISO", "IEC", "SHA", "MD", "RFC", "CVE", "CWE", "AES", "RSA", "TLS", "SSL", "HTTP", "ECMA",
            "ES", "EN", "DIN", "ANSI", "IEEE", "PEP", "JSR", "JEP", "COVID", "GPT", "WIN", "MS", "IE", "X86", "ARM", "AMD", "PS", "MP",
        )

        private val ADDRESS = Regex("""[A-Za-z][A-Za-z0-9+.\-]{0,31}://\S*""")
        private val CODE = Regex("""`[^`\n]*`""")

        /**
         * Whether a key may start at [start] in [text]: an upper-case ASCII letter that starts a word (see the class
         * comment). A quick check, with no other state, that callers can make before anything costlier.
         */
        fun mayStartAt(text: String, start: Int): Boolean {
            if (start < 0 || start >= text.length || text[start] !in 'A'..'Z') return false
            val before = text.getOrNull(start - 1) ?: return true
            if (isWordChar(before) || before == '@') return false
            if (before == '-') {
                val beforeHyphen = text.getOrNull(start - 2) ?: return true
                if (beforeHyphen in 'A'..'Z' || beforeHyphen.isDigit()) return false
            }
            return true
        }

        /** Whether [text] is a valid project key on its own. */
        fun isProjectKey(text: String): Boolean =
            text.length in MIN_PROJECT_LENGTH..MAX_PROJECT_LENGTH && text[0] in 'A'..'Z' && text.all(::isProjectChar)

        private fun isProjectChar(c: Char): Boolean = c in 'A'..'Z' || c in '0'..'9' || c == '_'

        private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || Character.getType(c) == Character.NON_SPACING_MARK.toInt()
    }
}
