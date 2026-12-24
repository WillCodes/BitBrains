package org.willcodes.bitbrains.build.architecture

/** A production source file as the checker sees it: a path relative to the project root with `/` separators, and its text. */
data class SourceFile(val path: String, val text: String)

/** One `import` directive of a Kotlin file. */
data class KotlinImport(val name: String, val isStar: Boolean, val line: Int)

/** A string literal and the line it starts on. */
data class StringLiteral(val value: String, val line: Int)

/**
 * A lexically split Kotlin file: code with comments and string contents blanked out (line numbers kept),
 * the string literals, the package and the imports. Lexing is approximate: string templates are treated
 * as string content, which is enough for name-based rules.
 */
class KotlinSource(val file: SourceFile) {
    /** Source lines with comments and string contents replaced by spaces. */
    val codeLines: List<String>

    /** String literals in order of appearance. */
    val strings: List<StringLiteral>

    val packageName: String?
    val imports: List<KotlinImport>

    init {
        val (code, literals) = lex(file.text)
        codeLines = code.split('\n')
        strings = literals
        packageName = codeLines.firstNotNullOfOrNull { PACKAGE.matchEntire(it.trim())?.groupValues?.get(1) }
        imports = codeLines.mapIndexedNotNull { index, line ->
            IMPORT.matchEntire(line.trim())?.let { match ->
                val raw = match.groupValues[1].replace("`", "")
                if (raw.endsWith(".*")) KotlinImport(raw.removeSuffix(".*"), true, index + 1)
                else KotlinImport(raw, false, index + 1)
            }
        }
    }

    /** Dotted names written in code outside `package` and `import` lines, with their line numbers. */
    fun qualifiedReferences(): List<Pair<String, Int>> = codeLines.flatMapIndexed { index, line ->
        val trimmed = line.trim()
        if (trimmed.startsWith("package ") || trimmed.startsWith("import ")) emptyList()
        else QUALIFIED.findAll(line).map { it.value to index + 1 }.toList()
    }

    /** All referenced names: imports first, then qualified names in code. */
    fun references(): List<Pair<String, Int>> =
        imports.map { it.name to it.line } + qualifiedReferences()

    private companion object {
        val PACKAGE = Regex("""package\s+([\w.]+)\s*;?""")
        val IMPORT = Regex("""import\s+([\w.`]+(?:\.\*)?)(?:\s+as\s+\w+)?\s*;?""")
        val QUALIFIED = Regex("""\b[a-z_]\w*(?:\.\w+)+""")

        fun lex(text: String): Pair<String, List<StringLiteral>> {
            val out = StringBuilder(text.length)
            val literals = mutableListOf<StringLiteral>()
            var i = 0
            var line = 1
            fun blank(c: Char) = out.append(if (c == '\n') '\n' else ' ')
            while (i < text.length) {
                val c = text[i]
                when {
                    text.startsWith("//", i) -> {
                        while (i < text.length && text[i] != '\n') { blank(text[i]); i++ }
                    }
                    text.startsWith("/*", i) -> {
                        var depth = 0
                        while (i < text.length) {
                            if (text.startsWith("/*", i)) { depth++; blank(' '); blank(' '); i += 2; continue }
                            if (text.startsWith("*/", i)) { depth--; blank(' '); blank(' '); i += 2; if (depth == 0) break; continue }
                            if (text[i] == '\n') line++
                            blank(text[i]); i++
                        }
                    }
                    text.startsWith("\"\"\"", i) -> {
                        val start = line
                        val value = StringBuilder()
                        out.append("\"\"\""); i += 3
                        while (i < text.length && !text.startsWith("\"\"\"", i)) {
                            if (text[i] == '\n') line++
                            value.append(text[i]); blank(text[i]); i++
                        }
                        if (i < text.length) { out.append("\"\"\""); i += 3 }
                        literals += StringLiteral(value.toString(), start)
                    }
                    c == '"' -> {
                        val value = StringBuilder()
                        out.append('"'); i++
                        while (i < text.length && text[i] != '"' && text[i] != '\n') {
                            if (text[i] == '\\' && i + 1 < text.length) {
                                value.append(text[i + 1]); blank(' '); blank(' '); i += 2; continue
                            }
                            value.append(text[i]); blank(text[i]); i++
                        }
                        if (i < text.length && text[i] == '"') { out.append('"'); i++ }
                        literals += StringLiteral(value.toString(), line)
                    }
                    c == '\'' -> {
                        out.append('\''); i++
                        while (i < text.length && text[i] != '\'' && text[i] != '\n') {
                            if (text[i] == '\\' && i + 1 < text.length) { blank(' '); blank(' '); i += 2; continue }
                            blank(text[i]); i++
                        }
                        if (i < text.length && text[i] == '\'') { out.append('\''); i++ }
                    }
                    else -> {
                        if (c == '\n') line++
                        out.append(c); i++
                    }
                }
            }
            return out.toString() to literals
        }
    }
}
