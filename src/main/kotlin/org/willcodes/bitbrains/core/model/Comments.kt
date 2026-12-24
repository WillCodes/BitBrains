package org.willcodes.bitbrains.core.model

import kotlinx.serialization.Serializable
import java.time.Instant

/** Markdown text as written ([raw]) and as Bitbucket rendered it ([html]; null when not rendered, as for drafts). */
internal data class RichText(val raw: String, val html: String? = null)

/** Which file version a line number refers to: the destination (old) or the source (new) side of the diff. */
@Serializable
internal enum class DiffSide { OLD, NEW }

/** An inclusive, 1-based range of lines. A single line has [start] equal to [end]. */
@Serializable
internal data class LineRange(val start: Int, val end: Int) {
    init {
        require(start >= 1) { "Lines start at 1" }
        require(end >= start) { "A line range cannot end before it starts" }
    }

    val isSingleLine: Boolean get() = start == end

    companion object {
        /** The range covering only [line]. */
        fun single(line: Int): LineRange = LineRange(line, line)
    }
}

/**
 * Where an inline comment sits: a file path (in the side's revision), a side and a line range on that side.
 *
 * Maps to Bitbucket's `inline` object through [toInline] and [fromInline]: the new side uses `to` and
 * `start_to`, the old side `from` and `start_from`; a single line leaves the `start_` field empty.
 */
@Serializable
internal data class CommentAnchor(val path: String, val side: DiffSide, val lines: LineRange) {
    init {
        require(path.isNotBlank() && !path.startsWith("/") && '\n' !in path) { "Invalid file path" }
    }

    /** The equivalent Bitbucket `inline` position. */
    fun toInline(): InlinePosition = when (side) {
        DiffSide.NEW -> InlinePosition(path, from = null, to = lines.end, startFrom = null, startTo = lines.start.takeUnless { lines.isSingleLine })
        DiffSide.OLD -> InlinePosition(path, from = lines.end, to = null, startFrom = lines.start.takeUnless { lines.isSingleLine }, startTo = null)
    }

    companion object {
        /**
         * Reads a Bitbucket `inline` position; returns null when it names no line or is inconsistent.
         * When both `to` and `from` are present (an unchanged line), the new side wins, as Bitbucket's own UI places it.
         */
        fun fromInline(inline: InlinePosition): CommentAnchor? {
            if (inline.path.isBlank() || inline.path.startsWith("/")) return null
            val to = inline.to
            val from = inline.from
            return when {
                to != null -> rangeOf(inline.startTo, to)?.let { CommentAnchor(inline.path, DiffSide.NEW, it) }
                from != null -> rangeOf(inline.startFrom, from)?.let { CommentAnchor(inline.path, DiffSide.OLD, it) }
                else -> null
            }
        }

        private fun rangeOf(start: Int?, end: Int): LineRange? {
            val first = start ?: end
            return if (first in 1..end) LineRange(first, end) else null
        }
    }
}

/**
 * Bitbucket's `inline` object: `from` / `start_from` on the old side, `to` / `start_to` on the new side.
 * [sourceRevision] and [destinationRevision] are `src_rev` and `dest_rev`, the commits the comment was written
 * against, in Bitbucket's 12-character short form; null when Bitbucket omits them.
 */
internal data class InlinePosition(
    val path: String,
    val from: Int?,
    val to: Int?,
    val startFrom: Int?,
    val startTo: Int?,
    val sourceRevision: String? = null,
    val destinationRevision: String? = null,
)

/** Who resolved a comment thread, and when. */
internal data class CommentResolution(val user: User?, val resolvedOn: Instant)

/**
 * A published pull request comment.
 *
 * - General comments have no [anchor]; replies have a [parentId] and inherit the parent's anchor.
 * - [deleted] comments stay in the list with empty content, so threads keep their shape.
 * - [outdated] marks an inline comment whose line changed after it was written.
 * - [sourceRevision] and [destinationRevision] are the source and destination commits an inline comment was
 *   written against (short form, compare with [CommitHashes.sameCommit]), so an outdated thread can be shown on
 *   the code it was about; null for general comments and when Bitbucket omits them.
 * - [pending] marks a Bitbucket-side draft, visible only to its author; the plugin shows and deletes these
 *   but never creates or publishes them.
 * - [resolution] is set on a resolved thread's root comment.
 * - [filePath] is the file a file-level comment is about (one on a file but on no line); such a comment has no
 *   [anchor]. Null for every other comment.
 * - [task] is set when the comment itself is a task (on servers where a task is a comment with a flag) and says
 *   whether it is resolved; null for a plain comment, and always null on Bitbucket Cloud, whose tasks are separate.
 */
internal data class Comment(
    val id: Long,
    val pullRequest: PrId,
    val author: User,
    val content: RichText,
    val createdOn: Instant,
    val updatedOn: Instant? = null,
    val parentId: Long? = null,
    val anchor: CommentAnchor? = null,
    val outdated: Boolean = false,
    val deleted: Boolean = false,
    val pending: Boolean = false,
    val resolution: CommentResolution? = null,
    val webUrl: String? = null,
    val sourceRevision: String? = null,
    val destinationRevision: String? = null,
    val filePath: String? = null,
    val task: TaskState? = null,
) {
    init {
        require(id > 0) { "Comment ids are positive" }
        require(filePath == null || anchor == null) { "A comment on a line is not a file-level comment" }
        require(parentId == null || parentId != id) { "A comment cannot reply to itself" }
        require(!outdated || anchor != null) { "Only inline comments can be outdated" }
        require(sourceRevision == null || CommitHashes.isValid(sourceRevision)) { "Invalid source revision" }
        require(destinationRevision == null || CommitHashes.isValid(destinationRevision)) { "Invalid destination revision" }
    }

    val entityId: EntityId.Comment get() = EntityId.Comment(pullRequest, id)
    val isInline: Boolean get() = anchor != null
    val isReply: Boolean get() = parentId != null
    val isResolved: Boolean get() = resolution != null
}
