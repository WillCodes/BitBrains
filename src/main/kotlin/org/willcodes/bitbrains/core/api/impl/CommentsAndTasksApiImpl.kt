package org.willcodes.bitbrains.core.api.impl

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.willcodes.bitbrains.core.api.CommentsApi
import org.willcodes.bitbrains.core.api.NewComment
import org.willcodes.bitbrains.core.api.NewTask
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.TasksApi
import org.willcodes.bitbrains.core.api.unsupportedOperation
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentResolution
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PrTask

/** `{"content":{"raw":text}}`, the body Bitbucket expects for comment and task text. */
private fun contentBody(text: String): JsonObject = buildJsonObject { putJsonObject("content") { put("raw", text) } }

internal class CommentsApiImpl(private val client: RestClient) : CommentsApi {
    override suspend fun list(pr: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<Comment>> =
        client.readPage(page, PageLimits.COMMENTS, "GET /repositories/{repo}/pullrequests/{id}/comments", options, first = { length ->
            // Without the inline wildcard the list leaves out the outdated flag and the revisions.
            ApiHost.url(*prSegments(pr, "comments"), query = listOf("fields" to "+values.inline.*", pageLength(length)))
        }) { Mappers.comment(it, pr) }

    override suspend fun get(pr: PrId, commentId: Long, options: ReadOptions): BitbucketResult<Comment> =
        client.readJson(
            ApiHost.url(*prSegments(pr, "comments", commentId.toString()), query = listOf("fields" to "+inline.*")),
            "GET /repositories/{repo}/pullrequests/{id}/comments/{comment}",
            options,
        ) { Mappers.comment(it, pr) }

    override suspend fun create(pr: PrId, comment: NewComment): BitbucketResult<Comment> {
        val body = buildJsonObject {
            putJsonObject("content") { put("raw", comment.text) }
            comment.anchor?.toInline()?.let { inline ->
                putJsonObject("inline") {
                    put("path", inline.path)
                    inline.from?.let { put("from", it) }
                    inline.to?.let { put("to", it) }
                    inline.startFrom?.let { put("start_from", it) }
                    inline.startTo?.let { put("start_to", it) }
                }
            }
            comment.parentId?.let { id -> putJsonObject("parent") { put("id", id) } }
        }
        return client.writeJson("POST", ApiHost.url(*prSegments(pr, "comments")), "POST /repositories/{repo}/pullrequests/{id}/comments", body) {
            Mappers.comment(it, pr)
        }
    }

    override suspend fun edit(pr: PrId, commentId: Long, text: String): BitbucketResult<Comment> =
        client.writeJson(
            "PUT",
            ApiHost.url(*prSegments(pr, "comments", commentId.toString())),
            "PUT /repositories/{repo}/pullrequests/{id}/comments/{comment}",
            contentBody(text),
        ) { Mappers.comment(it, pr) }

    override suspend fun delete(pr: PrId, commentId: Long): BitbucketResult<Unit> =
        client.writeUnit("DELETE", ApiHost.url(*prSegments(pr, "comments", commentId.toString())), "DELETE /repositories/{repo}/pullrequests/{id}/comments/{comment}")

    override suspend fun resolve(pr: PrId, commentId: Long): BitbucketResult<CommentResolution> =
        client.writeJson(
            "POST",
            ApiHost.url(*prSegments(pr, "comments", commentId.toString(), "resolve")),
            "POST /repositories/{repo}/pullrequests/{id}/comments/{comment}/resolve",
            null,
            Mappers::resolution,
        )

    override suspend fun reopen(pr: PrId, commentId: Long): BitbucketResult<Unit> =
        client.writeUnit(
            "DELETE",
            ApiHost.url(*prSegments(pr, "comments", commentId.toString(), "resolve")),
            "DELETE /repositories/{repo}/pullrequests/{id}/comments/{comment}/resolve",
        )
}

internal class TasksApiImpl(private val client: RestClient) : TasksApi {
    override suspend fun list(pr: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<PrTask>> =
        client.readPage(page, PageLimits.TASKS, "GET /repositories/{repo}/pullrequests/{id}/tasks", options, first = { length ->
            ApiHost.url(*prSegments(pr, "tasks"), query = listOf(pageLength(length)))
        }) { Mappers.task(it, pr) }

    override suspend fun create(pr: PrId, task: NewTask): BitbucketResult<PrTask> {
        val body = buildJsonObject {
            putJsonObject("content") { put("raw", task.text) }
            task.commentId?.let { id -> putJsonObject("comment") { put("id", id) } }
        }
        return client.writeJson("POST", ApiHost.url(*prSegments(pr, "tasks")), "POST /repositories/{repo}/pullrequests/{id}/tasks", body) {
            Mappers.task(it, pr)
        }
    }

    override suspend fun edit(pr: PrId, taskId: Long, text: String): BitbucketResult<PrTask> = put(pr, taskId, contentBody(text))

    override suspend fun resolve(pr: PrId, taskId: Long): BitbucketResult<PrTask> = put(pr, taskId, buildJsonObject { put("state", "RESOLVED") })

    override suspend fun reopen(pr: PrId, taskId: Long): BitbucketResult<PrTask> = put(pr, taskId, buildJsonObject { put("state", "UNRESOLVED") })

    private suspend fun put(pr: PrId, taskId: Long, body: JsonObject): BitbucketResult<PrTask> =
        client.writeJson("PUT", ApiHost.url(*prSegments(pr, "tasks", taskId.toString())), "PUT /repositories/{repo}/pullrequests/{id}/tasks/{task}", body) {
            Mappers.task(it, pr)
        }

    override suspend fun delete(pr: PrId, taskId: Long): BitbucketResult<Unit> =
        client.writeUnit("DELETE", ApiHost.url(*prSegments(pr, "tasks", taskId.toString())), "DELETE /repositories/{repo}/pullrequests/{id}/tasks/{task}")

    // Bitbucket Cloud keeps tasks apart from comments: a comment cannot become one.
    override suspend fun setTask(pr: PrId, commentId: Long, task: Boolean): BitbucketResult<Comment> =
        BitbucketResult.failure(unsupportedOperation())
}
