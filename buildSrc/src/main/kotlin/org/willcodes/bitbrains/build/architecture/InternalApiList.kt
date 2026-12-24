package org.willcodes.bitbrains.build.architecture

/**
 * The review framework's API marked internal, as names a Kotlin source would write.
 *
 * File format, one entry per line, `#` starts a comment:
 * - `class a.b.Outer.Nested`: a class that is internal itself, through an outer class or through its package.
 * - `member a.b.Owner#name`: every overload of a method or field called `name` on a non-internal class is internal.
 *   Top-level Kotlin functions appear with their file facade as owner (`a.b.FileKt#name`).
 * - `overload a.b.Owner#name(descriptor)`: only some overloads are internal; source analysis cannot tell them apart,
 *   so these are reported by the Plugin Verifier only.
 * - `package a.b`: the whole package is internal.
 */
data class InternalApiList(
    val classes: Set<String>,
    val members: Set<MemberRef>,
    val overloads: Set<String>,
    val packages: Set<String>,
) {
    /** A fully internal member: owner class as written in source, and the member name. */
    data class MemberRef(val owner: String, val name: String) {
        val ownerPackage: String get() = owner.substringBeforeLast('.', "")

        /** True when the owner is a Kotlin file facade, so the member is a top-level declaration. */
        val isTopLevel: Boolean get() = owner.substringAfterLast('.').endsWith("Kt")

        /** The owner with a trailing `.Companion` removed, since companion members are called through the outer class. */
        val callableOwner: String get() = owner.removeSuffix(".Companion")

        /** Names a call site may use: the member itself, and the property name for a getter or setter. */
        val sourceNames: Set<String>
            get() = buildSet {
                if (name == "<init>") { add(callableOwner.substringAfterLast('.')); return@buildSet }
                add(name)
                ACCESSOR.matchEntire(name)?.let { add(it.groupValues[2].replaceFirstChar(Char::lowercaseChar)) }
            }
    }

    fun lines(): List<String> = buildList {
        packages.sorted().forEach { add("package $it") }
        classes.sorted().forEach { add("class $it") }
        members.map { "${it.owner}#${it.name}" }.sorted().forEach { add("member $it") }
        overloads.sorted().forEach { add("overload $it") }
    }

    companion object {
        private val ACCESSOR = Regex("""(get|set|is)([A-Z]\w*)""")

        val EMPTY = InternalApiList(emptySet(), emptySet(), emptySet(), emptySet())

        private val SOURCE_HEADER = Regex("""^#\s*Source:\s*[A-Za-z]+-(\d{4}\.\d+(?:\.\d+)?)\b""")

        /**
         * The IDE version named in a generated list's `# Source:` header (`idea-2026.3-win` gives `2026.3`),
         * or null when the header is missing or names no version.
         */
        fun sourceVersion(lines: List<String>): String? =
            lines.firstNotNullOfOrNull { SOURCE_HEADER.find(it.trim())?.groupValues?.get(1) }

        /**
         * A message describing why the list does not belong to [targetVersion], or null when it does: the
         * header's version must equal the target version or extend it (`2026.3.1` for `2026.3`).
         */
        fun versionMismatch(lines: List<String>, targetVersion: String): String? {
            val source = sourceVersion(lines) ?: return "The internal API list names no IDE version in its '# Source:' header."
            return if (source == targetVersion || source.startsWith("$targetVersion.")) null
            else "The internal API list was generated from IDE $source but the build targets $targetVersion."
        }

        /** Parses the checked-in list; unknown lines are an error so a corrupt list cannot silently disable the rule. */
        fun parse(lines: List<String>): InternalApiList {
            val classes = mutableSetOf<String>()
            val members = mutableSetOf<MemberRef>()
            val overloads = mutableSetOf<String>()
            val packages = mutableSetOf<String>()
            lines.map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
                val kind = line.substringBefore(' ')
                val value = line.substringAfter(' ').trim()
                when (kind) {
                    "class" -> classes += value
                    "package" -> packages += value
                    "overload" -> overloads += value
                    "member" -> members += MemberRef(value.substringBefore('#'), value.substringAfter('#'))
                    else -> throw IllegalArgumentException("Unrecognised internal API list entry: $line")
                }
            }
            return InternalApiList(classes, members, overloads, packages)
        }
    }
}
