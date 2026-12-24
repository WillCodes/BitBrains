package org.willcodes.bitbrains.ui.create

import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.User

/**
 * How a new pull request's fields are filled before the user types, as Bitbucket's website fills them.
 * Commits are given newest first, as Bitbucket lists them.
 *
 * - Title: the subject of the only commit when there is exactly one; otherwise the branch name's last part after a
 *   `/`, with `-` and `_` read as spaces and the first letter capitalised.
 * - An issue key in the branch name (upper-case letters and digits, a hyphen and a number, as `PROJ-123`) is put
 *   at the start of the title, unless the title already holds it.
 * - Description: the commit subjects as a list, oldest first, when there are several; the body of the only commit
 *   when there is one.
 * - Reviewers: the repository's effective default reviewers, without the author.
 */
internal object PullRequestPrefill {
    private val ISSUE_KEY = Regex("""(?<![A-Za-z0-9])[A-Z][A-Z0-9_]*[A-Z0-9]-[1-9][0-9]*(?![A-Za-z0-9])""")
    private val SEPARATORS = Regex("""[-_\s]+""")

    /** The first issue key in [branch], or null when it has none. */
    fun issueKey(branch: String): String? = ISSUE_KEY.find(branch)?.value

    /** The title for a pull request from [branch] with [commits]. */
    fun title(branch: String, commits: List<Commit>): String {
        val key = issueKey(branch)
        val base = commits.singleOrNull()?.summary?.trim()?.takeIf { it.isNotEmpty() } ?: titleFromBranch(branch, key)
        return when {
            key == null || holdsKey(base, key) -> base
            base.isEmpty() -> key
            else -> "$key $base"
        }
    }

    /** True when [text] holds [key] as a whole key, bounded as keys are found: `AB-1` is not in `AB-12`. */
    private fun holdsKey(text: String, key: String): Boolean =
        Regex("""(?<![A-Za-z0-9])${Regex.escape(key)}(?![A-Za-z0-9])""").containsMatchIn(text)

    private fun titleFromBranch(branch: String, key: String?): String {
        val last = branch.trimEnd('/').substringAfterLast('/')
        val withoutKey = if (key != null) last.replaceFirst(key, " ") else last
        val words = withoutKey.split(SEPARATORS).filter { it.isNotEmpty() }.joinToString(" ")
        if (words.isEmpty()) return if (key != null) "" else branch.trim()
        return words.replaceFirstChar { it.titlecase() }
    }

    /** The description for a pull request with [commits]. */
    fun description(commits: List<Commit>): String {
        commits.singleOrNull()?.let { return it.message.substringAfter('\n', "").trim() }
        return commits.asReversed().joinToString("\n") { "* " + it.summary.trim() }
    }

    /** [defaults] without [author] and without repeats, in their order. */
    fun reviewers(defaults: List<User>, author: User?): List<User> =
        defaults.filter { it.uuid != author?.uuid }.distinctBy { it.uuid }
}
