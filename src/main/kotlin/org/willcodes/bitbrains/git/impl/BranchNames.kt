package org.willcodes.bitbrains.git.impl

/**
 * Branch names from Bitbucket are passed to git as arguments, so only names git itself accepts as a branch and that
 * cannot be read as an option, a revision expression, a full ref (`refs/...`) or one of git's own heads (`HEAD`,
 * `FETCH_HEAD`, `ORIG_HEAD`, ...) are used; anything else is refused before git runs.
 */
internal object BranchNames {
    private const val MAX_LENGTH = 255
    private val FORBIDDEN = Regex("""[\s~^:?*\[\\]""")
    private val SPECIAL_HEAD = Regex("""[A-Z_]*HEAD""")

    /** True when [name] is a branch name that is safe to pass to git. */
    fun isSafe(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_LENGTH) return false
        if (name.startsWith("-") || name.startsWith("/") || name.endsWith("/") || name.endsWith(".")) return false
        if (name.startsWith("refs/") || SPECIAL_HEAD.matches(name)) return false
        if (name == "@" || name.contains("..") || name.contains("@{") || name.contains("//")) return false
        if (name.any { it.isISOControl() || it.code == 0x7f } || FORBIDDEN.containsMatchIn(name)) return false
        return name.split('/').none { it.startsWith(".") || it.endsWith(".lock") }
    }
}

/** Git's own output prepared for showing: URLs lose any user name and password written into them. */
internal object GitOutputText {
    private val CREDENTIALS = Regex("""(://)[^/@\s'"]+@""")

    /** [output] with `scheme://user:secret@host` shortened to `scheme://host`. */
    fun redact(output: String): String = output.replace(CREDENTIALS, "$1")
}
