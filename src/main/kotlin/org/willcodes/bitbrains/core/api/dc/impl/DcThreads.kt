package org.willcodes.bitbrains.core.api.dc.impl

/** The comments of a pull request's activity feed by id, replies included, each with its place and the comment it answers. */
internal class DcThreads private constructor(val entries: Map<Long, Entry>) {
    /** One comment found in the feed: where it sits ([position], [rawPath]) and which comment it answers. */
    class Entry(val dto: DcCommentDto, val parentId: Long?, val position: DcMappers.Position?, val rawPath: String?)

    /** The id of the comment that starts [entry]'s thread. */
    fun rootOf(entry: Entry): Long {
        var current = entry
        repeat(MAX_DEPTH) {
            val parent = current.parentId?.let(entries::get) ?: return current.dto.id
            current = parent
        }
        return current.dto.id
    }

    companion object {
        private const val MAX_DEPTH = 64

        /**
         * The comments of [activities]' comment entries. A comment named by a deletion entry is left out. When a
         * comment appears more than once (in its thread and on its own) the copy with the higher version gives its
         * content; its parent and position are taken from whichever copy has them.
         */
        fun of(activities: List<DcActivityDto>, mappers: DcMappers): DcThreads {
            val deleted = activities.filter { it.commentAction.equals("DELETED", ignoreCase = true) }.mapNotNull { it.comment?.id }.toSet()
            val entries = LinkedHashMap<Long, Entry>()
            fun visit(dto: DcCommentDto, parentId: Long?, inherited: DcMappers.Position?, inheritedPath: String?) {
                if (dto.id <= 0 || dto.id in deleted) return
                val position = dto.anchor?.let(mappers::position) ?: inherited
                val rawPath = dto.anchor?.path?.let(::pathText) ?: inheritedPath
                val known = entries[dto.id]
                entries[dto.id] = if (known == null) {
                    Entry(dto, answered(dto, parentId), position, rawPath)
                } else {
                    val newer = if ((dto.version ?: -1) > (known.dto.version ?: -1)) dto else known.dto
                    Entry(newer, known.parentId ?: answered(dto, parentId), known.position ?: position, known.rawPath ?: rawPath)
                }
                dto.comments.forEach { visit(it, dto.id, position, rawPath) }
            }
            activities.filter { it.action.equals("COMMENTED", ignoreCase = true) && !it.commentAction.equals("DELETED", ignoreCase = true) }.forEach { activity ->
                val comment = activity.comment ?: return@forEach
                val anchor = mappers.activityAnchor(activity)
                visit(comment, null, anchor?.let(mappers::position), anchor?.path?.let(::pathText))
            }
            return DcThreads(entries)
        }

        /**
         * The comment [dto] answers: the one it is nested under, else the one it names as its parent. A reply listed as
         * its own entry is taken to be the reply itself; whether the server then names the parent is not documented.
         */
        private fun answered(dto: DcCommentDto, nestedUnder: Long?): Long? = nestedUnder ?: dto.parent?.id?.takeIf { it > 0 && it != dto.id }
    }
}
