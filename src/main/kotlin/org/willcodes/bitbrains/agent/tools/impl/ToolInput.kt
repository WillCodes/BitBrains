package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.DraftId

/**
 * A refusal of a tool call: [agentMessage] says what was wrong and what the agent can do next. It never holds anything
 * internal (no exception text, request, header or token) and never repeats the agent's own input back. With [saysOutcome]
 * it already tells that what was asked for may have reached Bitbucket.
 */
internal class ToolRefusal(val agentMessage: String, val saysOutcome: Boolean = false) : Exception(null, null, false, false)

/**
 * The arguments of one tool call, read strictly: every argument has a declared type and bounds, unknown arguments are
 * refused, and text is refused when it holds control characters. Arguments are untrusted input from the agent.
 */
internal class ToolInput(private val arguments: JsonObject, allowed: Set<String>) {
    init {
        val unknown = arguments.keys - allowed
        if (unknown.isNotEmpty()) {
            refuse("input.unknown.argument", unknown.sorted().joinToString(", ") { nameForMessage(it) }, allowed.sorted().joinToString(", "))
        }
    }

    private fun present(name: String): JsonElement? = arguments[name]?.takeUnless { it is JsonNull }

    private fun primitive(name: String, type: String): JsonPrimitive? {
        val value = present(name) ?: return null
        return value as? JsonPrimitive ?: refuse("input.wrong.type", name, type)
    }

    /** A whole number in [range]; null when absent. */
    fun long(name: String, range: LongRange): Long? {
        val value = primitive(name, "integer") ?: return null
        if (value.isString) refuse("input.wrong.type", name, "integer")
        val number = value.longOrNull ?: refuse("input.wrong.type", name, "integer")
        if (number !in range) refuse("input.out.of.range", name, range.first, range.last)
        return number
    }

    fun requiredLong(name: String, range: LongRange): Long = long(name, range) ?: refuse("input.missing", name)

    /** An integer in [range]; null when absent. */
    fun int(name: String, range: IntRange): Int? = long(name, range.first.toLong()..range.last.toLong())?.toInt()

    fun boolean(name: String): Boolean? {
        val value = primitive(name, "boolean") ?: return null
        if (value.isString) refuse("input.wrong.type", name, "boolean")
        return value.booleanOrNull ?: refuse("input.wrong.type", name, "boolean")
    }

    private fun string(name: String): String? {
        val value = primitive(name, "string") ?: return null
        if (!value.isString) refuse("input.wrong.type", name, "string")
        return value.content
    }

    /**
     * Free text such as a comment: not blank, at most [maxLength] characters, line breaks and tabs allowed but no other
     * control character and no character that reorders displayed text; null when absent.
     */
    fun text(name: String, maxLength: Int): String? {
        val value = string(name) ?: return null
        if (value.length > maxLength) refuse("input.too.long", name, maxLength)
        if (value.any { !isAllowedInText(it) } || hasHiddenCharacters(value)) refuse("input.control.characters", name)
        if (value.isBlank()) refuse("input.blank", name)
        return value
    }

    fun requiredText(name: String, maxLength: Int): String = text(name, maxLength) ?: refuse("input.missing", name)

    /**
     * A repository-relative file path, as the pull request's changed files list it; null when absent. Refused when it
     * could point outside the repository (absolute, a drive, `..` or `.` segments, backslashes) or holds control
     * characters. Callers also check it names one of the pull request's files.
     */
    fun path(name: String): String? {
        val value = string(name) ?: return null
        if (!isSafePath(value)) refuse("input.bad.path", name)
        return value
    }

    /** A draft id as tools return it (a lower-case UUID); null when absent. */
    fun draftId(name: String): DraftId? {
        val value = string(name) ?: return null
        if (value.length > DRAFT_ID_LENGTH) refuse("input.bad.draft.id", name)
        return DraftId.parse(value) ?: refuse("input.bad.draft.id", name)
    }

    fun requiredDraftId(name: String): DraftId = draftId(name) ?: refuse("input.missing", name)

    /** One to [maxItems] different draft ids, in the order given; null when absent. */
    fun draftIds(name: String, maxItems: Int): List<DraftId>? {
        val value = present(name) ?: return null
        val array = value as? kotlinx.serialization.json.JsonArray ?: refuse("input.wrong.type", name, "array")
        if (array.isEmpty() || array.size > maxItems) refuse("input.out.of.range", name, 1, maxItems)
        val ids = array.map { element ->
            val text = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: refuse("input.bad.draft.id", name)
            if (text.length > DRAFT_ID_LENGTH) refuse("input.bad.draft.id", name)
            DraftId.parse(text) ?: refuse("input.bad.draft.id", name)
        }
        if (ids.toSet().size != ids.size) refuse("input.repeated", name)
        return ids
    }

    /** One of [values] (compared exactly); null when absent. */
    fun choice(name: String, values: Collection<String>): String? {
        val value = string(name) ?: return null
        if (value !in values) refuse("input.bad.choice", name, values.joinToString(", "))
        return value
    }

    /** `old` or `new`; null when absent. */
    fun side(name: String): DiffSide? = when (string(name)) {
        null -> null
        "new" -> DiffSide.NEW
        "old" -> DiffSide.OLD
        else -> refuse("input.bad.side", name)
    }

    /** True when [name] was given (and not null). */
    fun has(name: String): Boolean = present(name) != null

    companion object {
        /** The longest arguments object accepted, in characters of its JSON form. */
        const val MAX_ARGUMENTS_LENGTH: Int = 64 * 1024

        const val MAX_PATH_LENGTH: Int = 1024
        private const val DRAFT_ID_LENGTH = 36
        private const val MAX_NAME_IN_MESSAGE = 40

        /** Reads [arguments] for a tool that takes [allowed]; refuses arguments too large to read at all. */
        fun read(arguments: JsonObject, allowed: Set<String>): ToolInput {
            if (arguments.toString().length > MAX_ARGUMENTS_LENGTH) refuse("input.too.large", MAX_ARGUMENTS_LENGTH)
            return ToolInput(arguments, allowed)
        }

        /** Line breaks and tabs are allowed in text; other control and direction-changing characters are not. */
        fun isAllowedInText(c: Char): Boolean = c == '\n' || c == '\t' || c == '\r' || !(c.isISOControl() || isDirectionControl(c))

        fun isDirectionControl(c: Char): Boolean = c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' || c == '\u200E' || c == '\u200F' || c == '\u061C'

        /**
         * Characters a reader does not see but a language model reads, or that look like a line break without being
         * one: Unicode tag characters, zero-width characters, the line and paragraph separators and the interlinear
         * annotation marks. Checked by code point, so characters outside the basic plane are seen whole.
         */
        fun isHiddenCodePoint(codePoint: Int): Boolean =
            codePoint in 0xE0000..0xE007F ||
                codePoint in 0x200B..0x200D || codePoint == 0x2060 || codePoint == 0xFEFF ||
                codePoint == 0x2028 || codePoint == 0x2029 ||
                codePoint in 0xFFF9..0xFFFB

        fun hasHiddenCharacters(text: String): Boolean = text.codePoints().anyMatch(::isHiddenCodePoint)

        /** [text] without the characters [isHiddenCodePoint] finds. */
        fun withoutHiddenCharacters(text: String): String {
            if (!hasHiddenCharacters(text)) return text
            val kept = StringBuilder(text.length)
            text.codePoints().filter { !isHiddenCodePoint(it) }.forEach { kept.appendCodePoint(it) }
            return kept.toString()
        }

        /**
         * True for a character that takes no ink though it is neither white space nor hidden: soft hyphens, fillers,
         * joiners, invisible operators, variation selectors and the empty Braille pattern. They have uses in texts,
         * so only names are cleaned of them.
         */
        private fun isBlankLooking(codePoint: Int): Boolean =
            codePoint == 0x00AD || codePoint == 0x034F || codePoint == 0x115F || codePoint == 0x1160 ||
                codePoint == 0x17B4 || codePoint == 0x17B5 || codePoint in 0x180B..0x180F ||
                codePoint == 0x2800 || codePoint == 0x3164 || codePoint == 0xFFA0 ||
                codePoint in 0x2060..0x206F || codePoint in 0xFE00..0xFE0F || codePoint in 0xE0100..0xE01EF

        /**
         * The [name] something outside gave itself, as one line of at most [max] characters without any that cannot be
         * seen; null when nothing is left, so a name that would look empty counts as none.
         */
        fun shownName(name: String, max: Int): String? {
            val seen = StringBuilder(name.length)
            withoutHiddenCharacters(name).filter(::isAllowedInText).codePoints().filter { !isBlankLooking(it) }.forEach { seen.appendCodePoint(it) }
            val cut = seen.replace(WHITE_SPACE, " ").trim().take(max)
            return (if (cut.lastOrNull()?.isHighSurrogate() == true) cut.dropLast(1) else cut).trim().ifEmpty { null }
        }

        /** Any white space, also the kinds other than the plain space. */
        private val WHITE_SPACE = Regex("[\\s\\p{Z}]+")

        /** True for a relative path inside the repository, written with forward slashes. */
        fun isSafePath(path: String): Boolean {
            if (path.isEmpty() || path.length > MAX_PATH_LENGTH) return false
            if (path.any { it.isISOControl() || isDirectionControl(it) || it == '\\' } || hasHiddenCharacters(path)) return false
            if (path.startsWith("/") || path.startsWith("~") || (path.length >= 2 && path[1] == ':')) return false
            return path.split('/').none { it.isEmpty() || it == "." || it == ".." }
        }

        /** An argument name for an error message: only safe characters, bounded. */
        private fun nameForMessage(name: String): String =
            name.filter { it.isLetterOrDigit() || it == '_' }.take(MAX_NAME_IN_MESSAGE).ifEmpty { "?" }

        /** Refuses with the bundle message [key]; numbers are written as plain digits, not in the locale's format. */
        fun refuse(key: String, vararg params: Any): Nothing =
            throw ToolRefusal(AgentToolsBundle.message(key, *params.map { it.toString() }.toTypedArray()))
    }
}

/** Shorthand for a refusal worded from the bundle. */
internal fun refuse(key: String, vararg params: Any): Nothing = ToolInput.refuse(key, *params)
