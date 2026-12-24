package org.willcodes.bitbrains.ui.text

import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.JBLabel
import javax.swing.JComponent
import javax.swing.plaf.basic.BasicHTML

/**
 * Text from outside the IDE (titles, branch and user names, commit messages, build names, paths, comment text)
 * prepared to be shown literally: never read as markup, never shown in a different order from what it is.
 */
internal object OutsideText {
    /** The longest single line [line] keeps. */
    const val MAX_LINE: Int = 500

    /** The longest multi-line text [block] keeps. */
    const val MAX_BLOCK: Int = 10_000

    /**
     * Whether [c] changes the direction text is shown in: embeddings, overrides, isolates and marks (U+202A to U+202E,
     * U+2066 to U+2069, U+200E, U+200F, U+061C). The bidirectional algorithm applies one to the rest of its paragraph,
     * so a single one could show a link, a host or a name reversed; text shown from outside never keeps them.
     */
    fun isDirectionControl(c: Char): Boolean =
        c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' || c == '\u200E' || c == '\u200F' || c == '\u061C'

    /** [text] without direction controls ([isDirectionControl]). */
    fun withoutDirectionControls(text: String): String =
        if (text.none(::isDirectionControl)) text else text.filterNot(::isDirectionControl)

    /**
     * [text] as one line without direction controls: line breaks (including U+2028 and U+2029) and other control
     * characters become spaces; at most [MAX_LINE] characters, never ending in half a surrogate pair.
     */
    fun line(text: String): String {
        val out = StringBuilder(minOf(text.length, MAX_LINE))
        for (c in text) {
            if (out.length >= MAX_LINE) break
            when {
                isDirectionControl(c) -> Unit
                c.isISOControl() || c == LINE_SEPARATOR || c == PARAGRAPH_SEPARATOR -> out.append(' ')
                else -> out.append(c)
            }
        }
        return out.toString().cutAt(MAX_LINE)
    }

    /**
     * [text] keeping its line breaks (`\r\n`, `\r`, U+2028 and U+2029 become `\n`) without direction controls; other
     * control characters become spaces; at most [MAX_BLOCK] characters, never ending in half a surrogate pair.
     */
    fun block(text: String): String {
        val out = StringBuilder(minOf(text.length, MAX_BLOCK))
        var index = 0
        while (index < text.length && out.length < MAX_BLOCK) {
            val c = text[index]
            when {
                isDirectionControl(c) -> Unit
                c == '\r' -> if (text.getOrNull(index + 1) != '\n') out.append('\n')
                c == '\n' || c == LINE_SEPARATOR || c == PARAGRAPH_SEPARATOR -> out.append('\n')
                c.isISOControl() -> out.append(' ')
                else -> out.append(c)
            }
            index++
        }
        return out.toString().cutAt(MAX_BLOCK)
    }

    /** [text] as an HTML document showing exactly its characters, for components that always render HTML. */
    fun html(text: String): String = HtmlChunk.text(text).wrapWith(HtmlChunk.html()).toString()

    /** [text] escaped as an HTML fragment, for placing into HTML built elsewhere. */
    fun htmlFragment(text: String): String = HtmlChunk.text(text).toString()

    /** Whether a Swing label would render [text] as markup; leading white space and letter case do not matter. */
    fun looksLikeHtml(text: String): Boolean =
        BasicHTML.isHTMLString(text) || text.trimStart().startsWith(HTML_START, ignoreCase = true)

    private fun String.cutAt(max: Int): String {
        val cut = take(max)
        return if (cut.lastOrNull()?.isHighSurrogate() == true) cut.dropLast(1) else cut
    }

    private const val HTML_START = "<html"
    private const val LINE_SEPARATOR = '\u2028'
    private const val PARAGRAPH_SEPARATOR = '\u2029'
}

/**
 * [text] from outside made safe as the whole text of a Swing label, which renders text starting with `<html>` as
 * markup: such text, in any letter case and also after leading white space, is returned as an HTML document that
 * shows the original characters literally. Any other text is returned unchanged, since labels show it as it is.
 */
internal fun labelText(text: String): String = if (OutsideText.looksLikeHtml(text)) OutsideText.html(text) else text

/**
 * [text] from outside made safe for a label that may show it alone or inside a longer text, such as a user name
 * the review framework puts into "by …": text Swing would render as markup gets an invisible zero-width space in
 * front, so it never starts a label's text with `<html>` and reads the same wherever it is placed. Any other text
 * is returned unchanged.
 */
internal fun inlineLabelText(text: String): String = if (OutsideText.looksLikeHtml(text)) ZERO_WIDTH_SPACE + text else text

private const val ZERO_WIDTH_SPACE = "\u200B"

/**
 * A tooltip made of the IDE's own text and the text from outside in [outside], shown literally: the IDE renders every
 * tooltip as HTML, so each outside part becomes one line ([OutsideText.line]), [compose] places the parts into the
 * tooltip's text, and the whole tooltip is returned as an HTML document showing exactly those characters.
 */
internal fun tooltipText(vararg outside: String, compose: (List<String>) -> String): String =
    OutsideText.html(compose(outside.map(OutsideText::line)))

/**
 * As [tooltipText], for a tooltip that something else puts text in front of (as the review framework does with a
 * tab's description): an escaped HTML fragment without an `<html>` wrapper, which the IDE renders as the tooltip's
 * body, so the text before it is kept and the outside parts still show literally.
 */
internal fun tooltipFragment(vararg outside: String, compose: (List<String>) -> String): String =
    OutsideText.htmlFragment(compose(outside.map(OutsideText::line)))

/**
 * [text] from outside made safe as the whole text of a label whose text the IDE may also show as its tooltip (as lists
 * do for a truncated title): text with `<`, which could start markup in the tooltip, becomes an HTML document showing
 * exactly its characters, so it reads the same in the label and in the tooltip. Any other text is returned as
 * [labelText] returns it and stays a plain label (shortened with an ellipsis, read as it is by screen readers).
 */
internal fun labelAndTooltipText(text: String): String =
    if ('<' in text) OutsideText.html(text) else labelText(text)

/** A label that never reads its text as HTML, showing [text] (which may come from outside) exactly. */
internal fun plainLabel(text: String = ""): JBLabel = JBLabel().apply {
    // Set before the text: a label reads its text as HTML when it is set.
    putClientProperty(HTML_DISABLE, true)
    this.text = text
}

/** Makes [component] show any text it is given later literally, never as HTML; set before its text. */
internal fun <T : JComponent> T.withHtmlDisabled(): T = apply { putClientProperty(HTML_DISABLE, true) }

private const val HTML_DISABLE = "html.disable"
