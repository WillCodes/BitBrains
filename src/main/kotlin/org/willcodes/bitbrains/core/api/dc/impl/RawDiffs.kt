package org.willcodes.bitbrains.core.api.dc.impl

import com.intellij.openapi.diagnostic.Logger
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult

/** The most files whose diffs are read one by one and joined; each costs a request and is kept in memory. */
internal const val MAX_JOINED_PATHS: Int = 100

/** The failure of a joined read of more than [MAX_JOINED_PATHS] files: too large, with nothing sent. */
internal fun tooManyPaths(log: Logger, count: Int): BitbucketResult<Nothing> {
    log.info("a diff of $count files was not read: at most $MAX_JOINED_PATHS are read one by one")
    return BitbucketResult.failure(BitbucketError.Unexpected(ReadOptions.TOO_LARGE_STATUS))
}

/** Raw diffs as Bitbucket Data Center writes them, turned into the form git writes. */
internal object RawDiffs {
    private const val OLD_PREFIX = "src://"
    private const val NEW_PREFIX = "dst://"

    /**
     * [diff] with its file headers in git's form. The server may name the two sides `src://` and `dst://` where git
     * writes `a/` and `b/`, in the `diff --git`, `---` and `+++` lines of each file's header; both forms are accepted
     * and the result always uses `a/` and `b/`. `/dev/null` is left alone, and so is a quoted path's escaping (only its
     * prefix changes). Lines inside hunks are never touched, so a changed line that happens to start with `--- ` stays
     * as it was. Which prefixes the server writes is not documented; this is the one place that decides it.
     */
    fun normalize(diff: String): String {
        if (!diff.contains(OLD_PREFIX) && !diff.contains(NEW_PREFIX)) return diff
        val out = StringBuilder(diff.length)
        var inHeader = true
        var start = 0
        while (start < diff.length) {
            val end = diff.indexOf('\n', start).let { if (it < 0) diff.length else it + 1 }
            val line = diff.substring(start, end)
            val text = line.trimEnd('\n', '\r')
            val ending = line.substring(text.length)
            when {
                text.startsWith("diff --git ") -> {
                    inHeader = true
                    out.append("diff --git ").append(gitLinePaths(text.removePrefix("diff --git "))).append(ending)
                }
                text.startsWith("@@") -> {
                    inHeader = false
                    out.append(line)
                }
                inHeader && text.startsWith("--- ") -> out.append("--- ").append(sidePath(text.removePrefix("--- "), OLD_PREFIX, "a/")).append(ending)
                inHeader && text.startsWith("+++ ") -> out.append("+++ ").append(sidePath(text.removePrefix("+++ "), NEW_PREFIX, "b/")).append(ending)
                else -> out.append(line)
            }
            start = end
        }
        return out.toString()
    }

    /** One side's path: the server's prefix replaced by git's, inside quotes too; anything else as it is. */
    private fun sidePath(path: String, serverPrefix: String, gitPrefix: String): String = when {
        path.startsWith(serverPrefix) -> gitPrefix + path.removePrefix(serverPrefix)
        path.startsWith("\"$serverPrefix") -> "\"" + gitPrefix + path.removePrefix("\"$serverPrefix")
        else -> path
    }

    /** The two paths of a `diff --git` line with the server's prefixes replaced by git's. */
    private fun gitLinePaths(rest: String): String {
        val old = sidePath(rest, OLD_PREFIX, "a/")
        if (old == rest) return rest
        // The new side starts at the last " dst://" (or ` "dst://`), so a path holding that text cannot split wrongly
        // unless it is ambiguous for git as well.
        val quoted = old.lastIndexOf(" \"$NEW_PREFIX")
        if (quoted > 0) return old.substring(0, quoted) + " \"b/" + old.substring(quoted + 2 + NEW_PREFIX.length)
        val plain = old.lastIndexOf(" $NEW_PREFIX")
        if (plain > 0) return old.substring(0, plain) + " b/" + old.substring(plain + 1 + NEW_PREFIX.length)
        return old
    }
}
