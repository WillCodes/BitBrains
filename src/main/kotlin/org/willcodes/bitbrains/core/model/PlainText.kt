package org.willcodes.bitbrains.core.model

/** The name [action] of an action as a button has it: without the ellipsis a menu shows for one that asks for more first. */
internal fun buttonName(action: String): String = action.replace(TRAILING_ELLIPSIS, "")

/** One or more ellipses, as one character or as dots, with the spaces around them, or spaces alone, at the end of a text. */
private val TRAILING_ELLIPSIS = Regex("(?:[\\s\\u00A0]|\u2026|\\.{3,})+$")

/** The longest text [plainText] returns by default. */
internal const val PLAIN_TEXT_MAX_LENGTH: Int = 200

/**
 * [text] reduced to plain text that cannot be read as markup wherever it is shown, for text that comes from outside
 * the plugin (Bitbucket, the network stack): the characters `<`, `>`, `&`, `"` and `'` are dropped, control
 * characters such as line breaks become spaces, characters that do not show or change the direction text is read in are
 * dropped, runs of spaces collapse, and the result is at most [maxLength] characters.
 */
internal fun plainText(text: String?, maxLength: Int = PLAIN_TEXT_MAX_LENGTH): String =
    text.orEmpty()
        .filterNot { it in "<>&\"'" }
        .shownCharacters()
        .replace(SPACES, " ")
        .trim()
        .take(maxLength)
        .let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
        .trimEnd()

/** This text with a space for each control character and line separator, and without format characters (Unicode Cf) and halves of a character. */
private fun String.shownCharacters(): String = buildString(length) {
    this@shownCharacters.codePoints().forEach { c ->
        when (Character.getType(c).toByte()) {
            Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> append(' ')
            Character.FORMAT, Character.SURROGATE -> Unit
            else -> appendCodePoint(c)
        }
    }
}

private val SPACES = Regex(" {2,}")
