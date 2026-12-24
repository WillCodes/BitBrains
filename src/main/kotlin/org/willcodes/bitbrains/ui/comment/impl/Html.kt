package org.willcodes.bitbrains.ui.comment.impl

/** Escaping for text placed in the IDE's HTML pane, as element content or inside a double-quoted attribute. */
internal object Html {
    fun escape(text: CharSequence): String {
        val out = StringBuilder(text.length + 16)
        escapeTo(text, out)
        return out.toString()
    }

    fun escapeTo(text: CharSequence, out: StringBuilder) {
        for (c in text) {
            when (c) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&quot;")
                '\'' -> out.append("&#39;")
                else -> out.append(c)
            }
        }
    }

    /** Reverses [escape]; used only on the renderer's own output. */
    fun unescape(html: String): String =
        html.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")

    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "copy" to "©",
        "reg" to "®", "trade" to "™", "hellip" to "…", "mdash" to "—", "ndash" to "–",
        "laquo" to "«", "raquo" to "»", "middot" to "·", "times" to "×", "rarr" to "→",
        "larr" to "←", "deg" to "°", "euro" to "€", "pound" to "£",
    )

    private val ENTITY = Regex("""&(?:#[xX]([0-9a-fA-F]{1,6})|#([0-9]{1,7})|([A-Za-z][A-Za-z0-9]{1,31}));""")

    /**
     * The character an entity reference at [index] of [text] stands for, and the reference's length; null when there
     * is no known entity there. Code points that are invalid, NUL or surrogates become U+FFFD.
     */
    fun entityAt(text: String, index: Int): Pair<String, Int>? {
        val match = ENTITY.matchAt(text, index) ?: return null
        val (hex, decimal, name) = match.destructured
        val value = when {
            hex.isNotEmpty() -> codePoint(hex.toInt(16))
            decimal.isNotEmpty() -> codePoint(decimal.toInt())
            else -> NAMED[name] ?: return null
        }
        return value to match.value.length
    }

    /** [text] with its entity references replaced by the characters they stand for. */
    fun decodeEntities(text: String): String {
        if ('&' !in text) return text
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val entity = if (text[index] == '&') entityAt(text, index) else null
            if (entity != null) {
                out.append(entity.first)
                index += entity.second
            } else {
                out.append(text[index])
                index++
            }
        }
        return out.toString()
    }

    private fun codePoint(value: Int): String =
        if (value == 0 || value > Character.MAX_CODE_POINT || value in 0xD800..0xDFFF) "�" else String(Character.toChars(value))
}
