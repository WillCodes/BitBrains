package org.willcodes.bitbrains.core.api.dc.impl

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.willcodes.bitbrains.core.api.CachePolicy
import org.willcodes.bitbrains.core.api.CommentsApi
import org.willcodes.bitbrains.core.api.CoreApiBundle
import org.willcodes.bitbrains.core.api.NewComment
import org.willcodes.bitbrains.core.api.NewTask
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.TasksApi
import org.willcodes.bitbrains.core.api.UNSUPPORTED_FIELD
import org.willcodes.bitbrains.core.api.unsupportedOperation
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommentResolution
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.RefusedAction

/** Reads and writes single comments by id, with the version every change of one must name. */
internal class DcCommentStore(private val client: DcRestClient) {
    private val host get() = client.host
    val mappers = DcMappers(client.host, client.state.userNames)

    fun url(pr: PrId, commentId: Long, query: List<Pair<String, String?>> = emptyList()) = host.api(*host.pr(pr, "comments", commentId.toString()), query = query)

    suspend fun read(pr: PrId, commentId: Long, options: ReadOptions): BitbucketResult<DcCommentDto> =
        client.readJson(url(pr, commentId), "GET /projects/{key}/repos/{repo}/pull-requests/{id}/comments/{comment}", options) {
            mappers.decode(DcCommentDto.serializer(), it)
        }

    /** Creates a comment from [body]; the answer is the created comment. */
    suspend fun post(pr: PrId, body: JsonObject): BitbucketResult<DcCommentDto> =
        client.writeJson("POST", host.api(*host.pr(pr, "comments")), "POST /projects/{key}/repos/{repo}/pull-requests/{id}/comments", body) {
            mappers.decode(DcCommentDto.serializer(), it)
        }

    /**
     * Reads the comment afresh for its version, then sends [change] with that version. Returns the comment as read
     * and as answered, so a caller can keep what the answer leaves out (its parent, its position).
     */
    suspend fun change(pr: PrId, commentId: Long, change: (DcCommentDto) -> JsonObject): BitbucketResult<Pair<DcCommentDto, DcCommentDto>> {
        val current = when (val read = read(pr, commentId, ReadOptions.FRESH)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val version = current.version ?: return BitbucketResult.failure(BitbucketError.Unexpected())
        val body = JsonObject(change(current) + ("version" to kotlinx.serialization.json.JsonPrimitive(version)))
        return client.writeJson("PUT", url(pr, commentId), "PUT /projects/{key}/repos/{repo}/pull-requests/{id}/comments/{comment}", body) {
            current to mappers.decode(DcCommentDto.serializer(), it)
        }.refusing(RefusedAction.CHANGE_COMMENT)
    }

    /** Reads the comment afresh for its version, then deletes it. The server refuses a comment that has replies. */
    suspend fun delete(pr: PrId, commentId: Long): BitbucketResult<Unit> {
        val version = when (val read = read(pr, commentId, ReadOptions.FRESH)) {
            is BitbucketResult.Success -> read.value.version ?: return BitbucketResult.failure(BitbucketError.Unexpected())
            is BitbucketResult.Failure -> return read
        }
        return client.writeUnit("DELETE", url(pr, commentId, listOf("version" to version.toString())), "DELETE /projects/{key}/repos/{repo}/pull-requests/{id}/comments/{comment}").refusing(RefusedAction.CHANGE_COMMENT)
    }

    /**
     * The comment as the model holds it, keeping the parent and position of [before] where [after] omits them. A reply
     * whose parent neither names is looked up in the threads.
     */
    suspend fun comment(pr: PrId, before: DcCommentDto?, after: DcCommentDto): BitbucketResult<Comment> {
        val parent = parentOf(pr, before, after)
        return mapped { mappers.comment(after, pr, parentId = parent, inherited = before?.anchor?.let(mappers::position)) }
    }

    /**
     * The comment that the one read as [before] and answered as [after] replies to. When a reply does not say, it is
     * looked up in the pull request's threads; null when it is no reply or is not found there.
     */
    suspend fun parentOf(pr: PrId, before: DcCommentDto?, after: DcCommentDto): Long? {
        listOf(before, after).firstNotNullOfOrNull { dto -> dto?.parent?.id?.takeIf { it > 0 } }?.let { return it }
        if (before?.reply != true && !after.reply) return null
        val feed = DcActivityFeed.read(client, mappers, pr, ReadOptions.DEFAULT) as? BitbucketResult.Success ?: return null
        return DcThreads.of(feed.value.entries, mappers).entries[after.id]?.parentId
    }
}

/**
 * The comment endpoints of Bitbucket Data Center.
 *
 * The server has no list of all comments of a pull request. [list] builds it from the activity feed, whose comment
 * entries carry each thread with its replies, and marks inline threads outdated with per-file reads. Deleted
 * comments are gone on this server, so they are not listed. Tasks are comments too, so they appear here with
 * [Comment.task] set. Resolving plain threads is not offered: [resolve] and [reopen] refuse without a request.
 */
internal class DcCommentsApi(private val client: DcRestClient, private val pullRequests: DcPullRequestsApi) : CommentsApi {
    private val host get() = client.host
    private val store = DcCommentStore(client)
    private val mappers get() = store.mappers

    override suspend fun list(pr: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<Comment>> {
        // Everything is read on the first page; there is no later one.
        if (page.cursor != null) return BitbucketResult.success(Page(emptyList()))
        val feed = when (val read = DcActivityFeed.read(client, mappers, pr, options)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val threads = DcThreads.of(feed.entries, mappers)
        val (outdated, requests) = outdatedRoots(pr, feed, threads, options)
        val comments = threads.entries.values.mapNotNull { entry ->
            val result = mapped { mappers.comment(entry.dto, pr, parentId = entry.parentId, inherited = entry.position, outdated = threads.rootOf(entry) in outdated) }
            (result as? BitbucketResult.Success)?.value
        }
        return BitbucketResult.success(Page(comments.sortedWith(compareBy({ it.createdOn }, { it.id })), requests = feed.requests + requests, cutShort = feed.cutShort))
    }

    /**
     * The roots of inline threads on the pull request's own diff that are outdated: written on an older source head
     * than the current one, and no longer placed on the current diff, which the server reports as orphaned in a read
     * of the file's comments. A thread written on the current head is never outdated. How the server marks a comment
     * that moved with the code is not documented; this is the one place that decides it.
     *
     * The current head comes from the feed's own pushes, and from the pull request only when the feed has none. What a
     * file read said is kept while the head and the destination commit stay the same and no new thread needs asking
     * about, so a repeated list reads no file again; a list asked to bypass the cache reads the files again. One list reads at most [MAX_FILE_READS] files ([MAX_FILE_READS_FRESH] when asked to bypass
     * the cache); threads of files left out stay where they are unless they were orphaned before, and a later list
     * goes on with those files. When a file's read fails, its threads on an older head count as outdated.
     *
     * Returns the roots and how many requests were made.
     */
    private suspend fun outdatedRoots(pr: PrId, feed: DcActivityFeed, threads: DcThreads, options: ReadOptions): Pair<Set<Long>, Int> {
        val roots = threads.entries.values.filter { it.parentId == null && it.position?.anchor != null && it.position.onPullRequestDiff && it.position.sourceRevision != null }
        if (roots.isEmpty()) return emptySet<Long>() to 0
        var requests = 0
        val current = if (feed.head != null) {
            null
        } else {
            requests++
            (pullRequests.readPullRequest(pr, options) as? BitbucketResult.Success)?.value
        }
        val head = feed.head ?: current?.source?.commitHash
        val target = feed.target ?: current?.destination?.commitHash
        val bypass = options.cache == CachePolicy.BYPASS
        val older = roots.filter { root -> head == null || !CommitHashes.sameCommit(root.position?.sourceRevision, head) }
        val outdated = HashSet<Long>()
        val most = if (bypass) MAX_FILE_READS_FRESH else MAX_FILE_READS
        var reads = 0
        var skipped = 0
        for ((path, onFile) in older.groupBy { it.rawPath }) {
            val ids = onFile.map { it.dto.id }.toSet()
            if (path == null) {
                outdated += ids
                continue
            }
            val kept = client.state.orphans[pr to path]
            if (!bypass && kept != null && kept.head == head && kept.target == target && kept.examined.containsAll(ids)) {
                outdated += ids intersect kept.orphaned
                continue
            }
            if (reads == most) {
                skipped++
                outdated += ids intersect kept?.orphaned.orEmpty()
                // With nothing counted as examined, a later list asks about this file instead of trusting the old answer.
                if (bypass && kept != null) client.state.orphans[pr to path] = FileOrphans(kept.head, kept.target, emptySet(), kept.orphaned)
                continue
            }
            reads++
            val orphaned = orphanedIn(pr, path)
            requests += orphaned?.requests ?: 1
            if (orphaned == null) {
                outdated += ids
                continue
            }
            if (head != null) client.state.orphans[pr to path] = FileOrphans(head, target, ids, orphaned.values.toSet())
            outdated += ids intersect orphaned.values.toSet()
        }
        if (skipped > 0) client.log.info("comments: $skipped files with older threads not asked about in this read; their threads stay in place")
        return outdated to requests
    }

    /** The ids of the comments on [path] that the server no longer places on the current diff; null when unreadable. */
    private suspend fun orphanedIn(pr: PrId, path: String): Page<Long>? {
        val read = client.readAllCounted(DcPageLimits.COMMENTS, "GET /projects/{key}/repos/{repo}/pull-requests/{id}/comments?path", ReadOptions.FRESH, maxItems = MAX_ORPHANS, first = { length ->
            host.api(*host.pr(pr, "comments"), query = listOf("path" to path, "anchorState" to "ORPHANED", "limit" to length?.toString()))
        }) { mappers.decode(DcCommentDto.serializer(), it).id }
        return (read as? BitbucketResult.Success)?.value
    }

    override suspend fun get(pr: PrId, commentId: Long, options: ReadOptions): BitbucketResult<Comment> =
        when (val read = store.read(pr, commentId, options)) {
            is BitbucketResult.Success -> store.comment(pr, null, read.value)
            is BitbucketResult.Failure -> read
        }

    override suspend fun create(pr: PrId, comment: NewComment): BitbucketResult<Comment> {
        val anchor = comment.anchor?.let { position ->
            when (val written = anchorJson(pr, position)) {
                is BitbucketResult.Success -> written.value
                is BitbucketResult.Failure -> return written
            }
        }
        val body = buildJsonObject {
            put("text", comment.text)
            comment.parentId?.let { id -> putJsonObject("parent") { put("id", id) } }
            anchor?.let { put("anchor", it) }
        }
        return when (val posted = store.post(pr, body)) {
            is BitbucketResult.Success -> mapped { mappers.comment(posted.value, pr, parentId = comment.parentId) }
            is BitbucketResult.Failure -> posted
        }
    }

    /**
     * The server's form of [anchor]. The server wants to know whether each named line was added, removed or left as
     * it was, and the file's new path with its old one for a renamed file; both are read from the pull request's
     * current changes and the file's diff, along with the commits that diff is between.
     * When the server cut that diff short and a line is not in it, what became of the line is not known, so the comment
     * is refused rather than placed as if the line were unchanged.
     */
    private suspend fun anchorJson(pr: PrId, anchor: CommentAnchor): BitbucketResult<JsonObject> {
        val files = when (val read = pullRequests.readChanges(pr, ReadOptions.FRESH)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val file = files.firstOrNull { it.holds(anchor) }
        val path = file?.newPath ?: file?.oldPath ?: anchor.path
        val srcPath = file?.oldPath?.takeIf { it != path }
        val diff = when (val read = readDiff(pr, path, srcPath)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val end = anchor.lines.end
        val start = anchor.lines.start
        if (diff.truncated && listOf(start, end).any { !diff.shows(anchor.side, it) }) {
            client.log.info("a comment was not sent: the server cut the file's diff short before its line")
            return BitbucketResult.failure(BitbucketError.Rejected(fieldErrors = mapOf(UNSUPPORTED_FIELD to CoreApiBundle.message("refused.line.not.in.diff"))))
        }
        return BitbucketResult.success(
            buildJsonObject {
                put("diffType", "EFFECTIVE")
                diff.fromHash?.let { put("fromHash", it) }
                diff.toHash?.let { put("toHash", it) }
                put("path", path)
                srcPath?.let { put("srcPath", it) }
                put("line", end)
                put("lineType", diff.kindOf(anchor.side, end))
                put("fileType", if (anchor.side == DiffSide.NEW) "TO" else "FROM")
                if (start != end) {
                    putJsonObject("multilineMarker") {
                        put("startLine", start)
                        put("startLineType", diff.kindOf(anchor.side, start))
                    }
                }
            },
        )
    }

    private fun ChangedFile.holds(anchor: CommentAnchor): Boolean =
        anchor.path == (if (anchor.side == DiffSide.NEW) newPath else oldPath ?: newPath)

    /**
     * The kind of each line of one file's diff, by side and line number, and the commits the diff is between;
     * [truncated] when the server left out part of it.
     */
    private class LineKinds(val fromHash: String?, val toHash: String?, val truncated: Boolean, private val new: Map<Int, String>, private val old: Map<Int, String>) {
        /** ADDED, REMOVED or CONTEXT; a line outside the hunks of a whole diff is unchanged context. */
        fun kindOf(side: DiffSide, line: Int): String = (if (side == DiffSide.NEW) new[line] else old[line]) ?: CONTEXT

        fun shows(side: DiffSide, line: Int): Boolean = line in (if (side == DiffSide.NEW) new else old)

        companion object {
            const val CONTEXT = "CONTEXT"
        }
    }

    private suspend fun readDiff(pr: PrId, path: String, srcPath: String?): BitbucketResult<LineKinds> {
        val segments = host.pathSegments(path) ?: return BitbucketResult.failure(BitbucketError.Unexpected())
        val url = host.api(*host.pr(pr, "diff", *segments), query = listOf("srcPath" to srcPath, "withComments" to "false"))
        return client.readJson(url, "GET /projects/{key}/repos/{repo}/pull-requests/{id}/diff/{path}", ReadOptions.FRESH) { element ->
            val root = element as? JsonObject ?: throw org.willcodes.bitbrains.core.api.impl.UnreadableResponse("diff is not an object")
            val text = { name: String -> (root[name] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content }
            val new = HashMap<Int, String>()
            val old = HashMap<Int, String>()
            // The mark may be on the whole answer or on the part that was cut: the file, a hunk or a segment.
            var truncated = isTruncated(root)
            val diffs = (root["diffs"] as? kotlinx.serialization.json.JsonArray) ?: kotlinx.serialization.json.JsonArray(listOf(root))
            diffs.forEach { diff ->
                truncated = truncated || isTruncated(diff)
                ((diff as? JsonObject)?.get("hunks") as? kotlinx.serialization.json.JsonArray).orEmpty().forEach { hunk ->
                    truncated = truncated || isTruncated(hunk)
                    ((hunk as? JsonObject)?.get("segments") as? kotlinx.serialization.json.JsonArray).orEmpty().forEach { segment ->
                        val obj = segment as? JsonObject ?: return@forEach
                        truncated = truncated || isTruncated(obj)
                        val type = (obj["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.uppercase() ?: return@forEach
                        (obj["lines"] as? kotlinx.serialization.json.JsonArray).orEmpty().forEach { line ->
                            val entry = line as? JsonObject ?: return@forEach
                            val source = (entry["source"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()
                            val destination = (entry["destination"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()
                            when (type) {
                                "ADDED" -> destination?.let { new[it] = type }
                                "REMOVED" -> source?.let { old[it] = type }
                                else -> {
                                    destination?.let { new.putIfAbsent(it, LineKinds.CONTEXT) }
                                    source?.let { old.putIfAbsent(it, LineKinds.CONTEXT) }
                                }
                            }
                        }
                    }
                }
            }
            LineKinds(text("fromHash")?.let(mappers::hashOrNull), text("toHash")?.let(mappers::hashOrNull), truncated, new, old)
        }
    }

    private fun isTruncated(part: JsonElement): Boolean = ((part as? JsonObject)?.get("truncated") as? JsonPrimitive)?.booleanOrNull == true

    override suspend fun edit(pr: PrId, commentId: Long, text: String): BitbucketResult<Comment> =
        when (val changed = store.change(pr, commentId) { current -> textChange(current, text) }) {
            is BitbucketResult.Success -> store.comment(pr, changed.value.first, changed.value.second)
            is BitbucketResult.Failure -> changed
        }

    override suspend fun delete(pr: PrId, commentId: Long): BitbucketResult<Unit> = store.delete(pr, commentId)

    // Resolving a plain thread is not offered on this server: refused without a request.
    override suspend fun resolve(pr: PrId, commentId: Long): BitbucketResult<CommentResolution> = BitbucketResult.failure(unsupportedOperation())

    override suspend fun reopen(pr: PrId, commentId: Long): BitbucketResult<Unit> = BitbucketResult.failure(unsupportedOperation())

    private companion object {
        /** The most files whose orphaned threads one list asks about. */
        const val MAX_FILE_READS = 10

        /** As [MAX_FILE_READS], for a list that bypasses the cache. */
        const val MAX_FILE_READS_FRESH = 20

        /** The most orphaned comments read of one file. */
        const val MAX_ORPHANS = 200
    }
}

/** A change of a comment's text that keeps whether it is a task and its task state. */
internal fun textChange(current: DcCommentDto, text: String): JsonObject = buildJsonObject {
    put("text", text)
    current.severity?.let { put("severity", it) }
    current.state?.takeIf { !it.equals("PENDING", ignoreCase = true) }?.let { put("state", it) }
}

/** Runs [block], turning a mapping failure into `Unexpected`. */
internal inline fun <T> mapped(block: () -> T): BitbucketResult<T> = try {
    BitbucketResult.success(block())
} catch (_: IllegalArgumentException) {
    BitbucketResult.failure(BitbucketError.Unexpected())
} catch (_: IllegalStateException) {
    BitbucketResult.failure(BitbucketError.Unexpected())
}

/**
 * The task endpoints of Bitbucket Data Center, where a task is a comment of severity BLOCKER: a task's id is its
 * comment's id, and a task under a comment is a reply. The list comes from the pull request's blocker comments.
 */
internal class DcTasksApi(private val client: DcRestClient) : TasksApi {
    private val host get() = client.host
    private val store = DcCommentStore(client)
    private val mappers get() = store.mappers

    override suspend fun list(pr: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<PrTask>> =
        when (val read = client.readPage(page, DcPageLimits.TASKS, "GET /projects/{key}/repos/{repo}/pull-requests/{id}/blocker-comments", options, first = { length ->
            host.api(*host.pr(pr, "blocker-comments"), query = listOf("limit" to length?.toString()))
        }) { mappers.decode(DcCommentDto.serializer(), it) }) {
            is BitbucketResult.Success -> placed(pr, read.value, options)
            is BitbucketResult.Failure -> read
        }

    /**
     * The tasks of [read], each under the comment it answers. A reply that does not name its parent is looked up in the
     * comment threads; one found nowhere is left out, because without its comment it would look like a task of the
     * whole pull request (the comment list still shows it as a reply). Whether the server names the parent or marks
     * replies in this list is not documented; [answersUnnamed] is the one place that reads the mark.
     */
    private suspend fun placed(pr: PrId, read: Page<DcCommentDto>, options: ReadOptions): BitbucketResult<Page<PrTask>> {
        val lookup = if (read.values.any(::answersUnnamed)) {
            when (val feed = DcActivityFeed.read(client, mappers, pr, options)) {
                is BitbucketResult.Success -> feed.value
                is BitbucketResult.Failure -> return feed
            }
        } else {
            null
        }
        val threads = lookup?.let { DcThreads.of(it.entries, mappers) }
        var unplaced = 0
        val tasks = read.values.mapNotNull { dto ->
            val parent = if (answersUnnamed(dto)) threads?.entries?.get(dto.id)?.parentId ?: run { unplaced++; return@mapNotNull null } else null
            (mapped { mappers.task(dto, pr, parentId = parent) } as? BitbucketResult.Success)?.value
        }
        if (unplaced > 0) client.log.info("tasks: left out $unplaced replies whose comment is unknown")
        return BitbucketResult.success(Page(tasks, read.next, read.totalSize, read.requests + (lookup?.requests ?: 0)))
    }

    /** Whether [dto] is a reply that does not say to which comment. */
    private fun answersUnnamed(dto: DcCommentDto): Boolean = dto.reply && (dto.parent?.id ?: 0) <= 0

    override suspend fun create(pr: PrId, task: NewTask): BitbucketResult<PrTask> {
        val body = buildJsonObject {
            put("text", task.text)
            put("severity", BLOCKER)
            task.commentId?.let { id -> putJsonObject("parent") { put("id", id) } }
        }
        return when (val posted = store.post(pr, body)) {
            is BitbucketResult.Success -> mapped { mappers.task(posted.value, pr, parentId = task.commentId) }
            is BitbucketResult.Failure -> posted
        }
    }

    override suspend fun edit(pr: PrId, taskId: Long, text: String): BitbucketResult<PrTask> = changeTask(pr, taskId) { textChange(it, text) }

    override suspend fun resolve(pr: PrId, taskId: Long): BitbucketResult<PrTask> = changeTask(pr, taskId) { buildJsonObject { put("state", "RESOLVED") } }

    override suspend fun reopen(pr: PrId, taskId: Long): BitbucketResult<PrTask> = changeTask(pr, taskId) { buildJsonObject { put("state", "OPEN") } }

    private suspend fun changeTask(pr: PrId, taskId: Long, change: (DcCommentDto) -> JsonObject): BitbucketResult<PrTask> =
        when (val changed = store.change(pr, taskId, change)) {
            is BitbucketResult.Success -> {
                val (before, after) = changed.value
                val parent = store.parentOf(pr, before, after)
                mapped { mappers.task(after, pr, parentId = parent) }
            }
            is BitbucketResult.Failure -> changed
        }

    override suspend fun delete(pr: PrId, taskId: Long): BitbucketResult<Unit> = store.delete(pr, taskId)

    /** Turns the comment into a task by giving it severity BLOCKER, or back into a plain comment with NORMAL. */
    override suspend fun setTask(pr: PrId, commentId: Long, task: Boolean): BitbucketResult<Comment> =
        when (val changed = store.change(pr, commentId) { buildJsonObject { put("severity", if (task) BLOCKER else NORMAL) } }) {
            is BitbucketResult.Success -> store.comment(pr, changed.value.first, changed.value.second)
            is BitbucketResult.Failure -> changed
        }

    private companion object {
        const val BLOCKER = "BLOCKER"
        const val NORMAL = "NORMAL"
    }
}
