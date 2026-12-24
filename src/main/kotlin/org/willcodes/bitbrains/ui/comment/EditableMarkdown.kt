package org.willcodes.bitbrains.ui.comment

/**
 * A comment's (or task's) markdown as the user edits it: what Bitbucket's website writes for its own editor and never
 * shows is left out of [text], and put back by [restore].
 *
 * - A kramdown attribute list (`{: … }`) right after an image or a link, such as `{: data-layout='center' }`, is
 *   layout for the website. It is hidden while editing and written back after the same image or link.
 * - A line holding nothing but invisible characters (zero-width space, zero-width non-joiner, word joiner,
 *   byte-order mark) is the website's empty paragraph. It is hidden, together with the blank lines it leaves at the
 *   end of the text. An invisible character inside a line of text is kept: it may be part of the writing.
 *
 * Text the user did not change is restored exactly as it was, byte for byte.
 */
internal class EditableMarkdown private constructor(
    /** The markdown as Bitbucket holds it. */
    val original: String,
    /** The markdown shown in the editor. */
    val text: String,
    private val markers: List<Marker>,
) {
    /**
     * A hidden attribute list and the image or link it followed ([anchor], as written), which ends at [end] in [text]
     * and is the [occurrence]th (from 0) of its kind there.
     */
    private data class Marker(val anchor: String, val list: String, val end: Int, val occurrence: Int = 0)

    /** True when [text] differs from [original]: something is hidden while editing. */
    val hidesAnything: Boolean get() = text != original

    /**
     * The markdown to save for [edited], the editor's text: [original] when the user changed nothing (line ends aside,
     * which the editor may change), otherwise [edited] with each hidden attribute list written back after the same
     * image or link: the same occurrence of it while the text holds as many, else the one nearest to where it was (from the start or the
     * end of the text). A
     * list whose image or link the user removed is left out.
     */
    fun restore(edited: String): String {
        if (normal(edited) == normal(text)) return original
        if (markers.isEmpty()) return edited
        val inserts = ArrayList<Pair<Int, String>>()
        for (marker in markers) {
            val ends = endsOf(edited, marker.anchor)
            if (ends.isEmpty()) continue
            val before = endsOf(text, marker.anchor).size
            // Nearest to where it was, counted from the start or from the end (text added above moves it from the start).
            val end = if (ends.size == before) {
                ends[marker.occurrence]
            } else {
                ends.minBy { minOf(kotlin.math.abs(it - marker.end), kotlin.math.abs((edited.length - it) - (text.length - marker.end))) }
            }
            // The user may have written the list back themselves, and two lists never go after the same one.
            if (edited.startsWith("{:", end) || inserts.any { it.first == end }) continue
            inserts += end to marker.list
        }
        val result = StringBuilder(edited)
        inserts.sortedByDescending { it.first }.forEach { (end, list) -> result.insert(end, list) }
        return result.toString()
    }

    companion object {
        private const val INVISIBLE = "\u200B\u200C\u2060\uFEFF"
        private const val MAX_ATTRIBUTE_LIST_LENGTH = 200

        /** An attribute list: attributes separated by spaces, and nothing else, between `{:` and `}`. */
        private const val ATTRIBUTE = """(?:[A-Za-z_][\w-]*=(?:'[^'\n{}]*'|"[^"\n{}]*"|[^\s'"{}]+)|\.[\w-]+|#[\w-]+)"""
        private val ATTRIBUTE_LIST = Regex("""\{:\s*$ATTRIBUTE(?:\s+$ATTRIBUTE)*\s*}""")

        /** An image or link ending right before an attribute list: `![alt](target)` or `[text](target)`. */
        private val LINK_BEFORE = Regex("""!?\[[^\[\]\n]*]\([^()\n]*\)$""")

        /** [markdown] made ready for editing. */
        fun of(markdown: String): EditableMarkdown {
            val markers = ArrayList<Marker>()
            val out = StringBuilder(markdown.length)
            var index = 0
            var lineStart = 0
            var removedPlaceholder = false
            while (index < markdown.length) {
                val c = markdown[index]
                if (c == '\n') {
                    out.append(c)
                    index++
                    lineStart = out.length
                    continue
                }
                if (index == 0 || markdown[index - 1] == '\n') {
                    val lineEnd = markdown.indexOf('\n', index).let { if (it < 0) markdown.length else it }
                    val line = markdown.substring(index, lineEnd)
                    if (line.any { it in INVISIBLE } && line.all { it in INVISIBLE || it == ' ' || it == '\t' || it == '\r' }) {
                        // The website's empty paragraph: the line goes, with its line break.
                        index = if (lineEnd < markdown.length) lineEnd + 1 else lineEnd
                        removedPlaceholder = true
                        continue
                    }
                }
                if (c == '{' && markdown.startsWith("{:", index)) {
                    val region = markdown.substring(index, minOf(markdown.length, index + MAX_ATTRIBUTE_LIST_LENGTH))
                    val list = ATTRIBUTE_LIST.matchAt(region, 0)?.value
                    val anchor = list?.let { LINK_BEFORE.find(out.substring(lineStart))?.value }
                    if (list != null && anchor != null) {
                        markers += Marker(anchor, list, out.length)
                        index += list.length
                        continue
                    }
                }
                out.append(c)
                index++
            }
            var text = out.toString()
            // Blank lines the hidden empty paragraphs leave at the end of the text go with them.
            if (removedPlaceholder) text = text.trimEnd('\n', '\r', ' ', '\t')
            val placed = markers.map { marker -> marker.copy(occurrence = endsOf(text, marker.anchor).indexOf(marker.end).coerceAtLeast(0)) }
            return EditableMarkdown(markdown, text, placed)
        }

        /** Where each occurrence of [anchor] ends in [text], in order. */
        private fun endsOf(text: String, anchor: String): List<Int> {
            val ends = ArrayList<Int>()
            var from = 0
            while (true) {
                val at = text.indexOf(anchor, from)
                if (at < 0) return ends
                ends += at + anchor.length
                from = at + 1
            }
        }

        private fun normal(text: String): String = text.replace("\r\n", "\n")
    }
}
