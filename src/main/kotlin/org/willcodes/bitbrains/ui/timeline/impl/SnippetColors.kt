package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.openapi.diff.DiffColors
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import org.willcodes.bitbrains.ui.timeline.SnippetLine
import java.awt.Color
import kotlin.math.pow

/**
 * The colours of a code thread's snippet: the editor's text colour on line backgrounds taken from the colour scheme's
 * own diff colours (added and deleted lines as the diff viewer shows them), and the colour that marks the lines the
 * thread is about. An outdated thread's snippet is the same, muted.
 */
internal data class SnippetPalette(
    val text: Color,
    val background: Color,
    val added: Color,
    val removed: Color,
    val marker: Color,
) {
    /** The background of a line of [kind]. */
    fun background(kind: SnippetLine.Kind): Color = when (kind) {
        SnippetLine.Kind.CONTEXT -> background
        SnippetLine.Kind.ADDED -> added
        SnippetLine.Kind.REMOVED -> removed
    }
}

internal object SnippetColors {
    /** The least contrast between the text and any line's background. */
    const val MIN_CONTRAST: Double = 4.5

    /** The least contrast in an outdated thread's muted snippet. */
    const val MUTED_MIN_CONTRAST: Double = 3.0

    /** How far an outdated snippet's line colours are faded towards the editor's background. */
    private const val MUTED_FADE = 0.5

    /** How far an outdated snippet's text is at most moved towards the background. */
    private const val MUTED_TEXT = 0.45

    private const val STEPS = 20

    /** The colour that marks the lines a thread is about; a theme may name its own. */
    private val MARKER: Color = JBColor.namedColor("BitBrains.Timeline.CommentedLine", JBUI.CurrentTheme.Focus.focusColor())

    /**
     * The palette for [scheme]: the scheme's diff colours for added and deleted lines, weakened towards the editor's
     * background only as far as the text needs to keep [MIN_CONTRAST] against them. For an [outdated] thread the line
     * colours are faded and the text is muted, but the text keeps [MUTED_MIN_CONTRAST] against every line.
     */
    fun palette(scheme: EditorColorsScheme, outdated: Boolean, marker: Color = MARKER): SnippetPalette {
        val background = scheme.defaultBackground
        val text = scheme.defaultForeground
        val added = readable(diffColor(scheme, DiffColors.DIFF_INSERTED) ?: background, text, background, MIN_CONTRAST)
        val removed = readable(diffColor(scheme, DiffColors.DIFF_DELETED) ?: background, text, background, MIN_CONTRAST)
        if (!outdated) return SnippetPalette(text, background, added, removed, marker)
        val fadedAdded = blend(added, background, MUTED_FADE)
        val fadedRemoved = blend(removed, background, MUTED_FADE)
        val lines = listOf(background, fadedAdded, fadedRemoved)
        val muted = (STEPS downTo 0).asSequence()
            .map { blend(text, background, MUTED_TEXT * it / STEPS) }
            .firstOrNull { candidate -> lines.all { contrast(candidate, it) >= MUTED_MIN_CONTRAST } } ?: text
        return SnippetPalette(muted, background, fadedAdded, fadedRemoved, blend(marker, background, MUTED_FADE))
    }

    private fun diffColor(scheme: EditorColorsScheme, key: TextAttributesKey): Color? =
        scheme.getAttributes(key)?.backgroundColor ?: scheme.getAttributes(key)?.errorStripeColor

    /** [color], moved towards [background] only as far as [text] needs for [min] contrast against it. */
    fun readable(color: Color, text: Color, background: Color, min: Double): Color =
        (0..STEPS).asSequence()
            .map { blend(color, background, it.toDouble() / STEPS) }
            .firstOrNull { contrast(text, it) >= min } ?: background

    /** [from] moved the fraction [toward] of the way to [to]. */
    fun blend(from: Color, to: Color, toward: Double): Color {
        fun mix(a: Int, b: Int) = (a + (b - a) * toward).toInt().coerceIn(0, 255)
        return Color(mix(from.red, to.red), mix(from.green, to.green), mix(from.blue, to.blue))
    }

    /** The contrast ratio between two colours, from 1 (none) to 21 (black on white). */
    fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun luminance(c: Color): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    }
}
