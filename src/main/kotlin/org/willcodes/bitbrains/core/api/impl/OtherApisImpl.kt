package org.willcodes.bitbrains.core.api.impl

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.willcodes.bitbrains.core.api.DiffMode
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.PipelinesApi
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.RepositoriesApi
import org.willcodes.bitbrains.core.api.UsersApi
import org.willcodes.bitbrains.core.model.AuthenticatedUser
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Branch
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.NewRepository
import org.willcodes.bitbrains.core.model.Pipeline
import org.willcodes.bitbrains.core.model.PipelineRef
import org.willcodes.bitbrains.core.model.PipelineStep
import org.willcodes.bitbrains.core.model.PipelineTestCase
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.Workspace
import org.willcodes.bitbrains.core.model.map

internal class PipelinesApiImpl(private val client: RestClient) : PipelinesApi {
    private fun pipelineSegments(repo: RepoRef, pipeline: String, vararg rest: String): Array<String> =
        arrayOf(*repoSegments(repo), "pipelines", pipeline, *rest)

    override suspend fun pipeline(repo: RepoRef, ref: PipelineRef, options: ReadOptions): BitbucketResult<Pipeline> {
        val key = when (ref) {
            is PipelineRef.Uuid -> ref.value
            is PipelineRef.BuildNumber -> ref.value.toString()
        }
        return client.readJson(ApiHost.url(*pipelineSegments(repo, key)), "GET /repositories/{repo}/pipelines/{pipeline}", options, Mappers::pipeline)
    }

    override suspend fun steps(repo: RepoRef, pipelineUuid: String, page: PageRequest, options: ReadOptions): BitbucketResult<Page<PipelineStep>> =
        client.readPage(page, PageLimits.PIPELINE_STEPS, "GET /repositories/{repo}/pipelines/{pipeline}/steps", options, first = { length ->
            ApiHost.url(*pipelineSegments(repo, pipelineUuid, "steps"), query = listOf(pageLength(length)))
        }, item = Mappers::pipelineStep)

    override suspend fun stepLog(repo: RepoRef, pipelineUuid: String, stepUuid: String): BitbucketResult<String> =
        // Bitbucket may redirect a log to storage on another host; the client follows it without the token.
        client.readText(
            ApiHost.url(*pipelineSegments(repo, pipelineUuid, "steps", stepUuid, "log")),
            "GET /repositories/{repo}/pipelines/{pipeline}/steps/{step}/log",
            ReadOptions.FRESH,
            store = false,
        )

    override suspend fun testCases(repo: RepoRef, pipelineUuid: String, stepUuid: String, page: PageRequest): BitbucketResult<Page<PipelineTestCase>> =
        client.readPage(
            page,
            PageLimits.TEST_CASES,
            "GET /repositories/{repo}/pipelines/{pipeline}/steps/{step}/test_reports/test_cases",
            ReadOptions.DEFAULT,
            first = { length ->
                ApiHost.url(*pipelineSegments(repo, pipelineUuid, "steps", stepUuid, "test_reports", "test_cases"), query = listOf(pageLength(length)))
            },
            item = Mappers::testCase,
        )
}

internal class RepositoriesApiImpl(private val client: RestClient) : RepositoriesApi {
    override suspend fun get(repo: RepoRef, options: ReadOptions): BitbucketResult<Repository> =
        client.readJson(ApiHost.url(*repoSegments(repo)), "GET /repositories/{repo}", options, Mappers::repository)

    override suspend fun listAccessible(page: PageRequest, options: ReadOptions): BitbucketResult<Page<Repository>> =
        client.readPage(page, PageLimits.REPOSITORIES, "GET /repositories?role=member", options, first = { length ->
            // In full-name order, so each page only adds repositories after the ones already read.
            ApiHost.url("repositories", query = listOf("role" to "member", "sort" to "full_name", pageLength(length)))
        }, item = Mappers::repository)

    override suspend fun branches(repo: RepoRef, nameContains: String?, page: PageRequest, options: ReadOptions): BitbucketResult<Page<Branch>> =
        client.readPage(page, PageLimits.BRANCHES, "GET /repositories/{repo}/refs/branches", options, first = { length ->
            val filter = nameContains?.takeIf { it.isNotBlank() }?.let { "name~${bbqlString(it)}" }
            ApiHost.url(*repoSegments(repo), "refs", "branches", query = listOf("q" to filter, pageLength(length)))
        }, item = Mappers::branch)

    override suspend fun branch(repo: RepoRef, name: String, options: ReadOptions): BitbucketResult<Branch?> =
        client.readPage(PageRequest.FIRST, PageLimits.BRANCHES, "GET /repositories/{repo}/refs/branches?q", options, first = { length ->
            ApiHost.url(*repoSegments(repo), "refs", "branches", query = listOf("q" to "name=${bbqlString(name)}", pageLength(length)))
        }, item = Mappers::branch).map { page -> page.values.firstOrNull { it.name == name } }

    // Bitbucket Cloud's default reviewers do not depend on the branches.
    override suspend fun defaultReviewers(repo: RepoRef, source: String?, destination: String?, options: ReadOptions, sourceRepo: RepoRef?): BitbucketResult<List<User>> =
        client.readAll(PageLimits.REVIEWERS, "GET /repositories/{repo}/effective-default-reviewers", options, maxItems = 500, first = { length ->
            ApiHost.url(*repoSegments(repo), "effective-default-reviewers", query = listOf(pageLength(length)))
        }, item = Mappers::member)

    override suspend fun commitsBetween(repo: RepoRef, include: String, exclude: String, page: PageRequest): BitbucketResult<Page<Commit>> =
        client.readPage(page, PageLimits.COMMITS, "GET /repositories/{repo}/commits?include&exclude", ReadOptions.DEFAULT, first = { length ->
            ApiHost.url(*repoSegments(repo), "commits", query = listOf("include" to include, "exclude" to exclude, pageLength(length)))
        }, item = Mappers::commit)

    /** Bitbucket's revision spec for a comparison: `source..destination`. */
    private fun spec(source: String, destination: String): String = "$source..$destination"

    private fun topic(mode: DiffMode): String = if (mode == DiffMode.MERGE_BASE) "true" else "false"

    override suspend fun diffBetween(
        repo: RepoRef,
        source: String,
        destination: String,
        mode: DiffMode,
        paths: List<String>,
        options: ReadOptions,
    ): BitbucketResult<String> = client.readText(
        ApiHost.url(*repoSegments(repo), "diff", spec(source, destination), query = listOf("topic" to topic(mode)) + paths.map { "path" to it }),
        "GET /repositories/{repo}/diff/{spec}",
        options,
    )

    override suspend fun diffstatBetween(
        repo: RepoRef,
        source: String,
        destination: String,
        mode: DiffMode,
        page: PageRequest,
        options: ReadOptions,
    ): BitbucketResult<Page<ChangedFile>> =
        client.readPage(page, PageLimits.DIFFSTAT, "GET /repositories/{repo}/diffstat/{spec}", options, first = { length ->
            ApiHost.url(*repoSegments(repo), "diffstat", spec(source, destination), query = listOf("topic" to topic(mode), pageLength(length)))
        }, item = Mappers::changedFile)

    override suspend fun commitDiff(repo: RepoRef, commit: String, paths: List<String>, options: ReadOptions): BitbucketResult<String> =
        client.readText(ApiHost.url(*repoSegments(repo), "diff", commit, query = paths.map { "path" to it }), "GET /repositories/{repo}/diff/{commit}", options)

    override suspend fun commitDiffstat(repo: RepoRef, commit: String, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ChangedFile>> =
        client.readPage(page, PageLimits.DIFFSTAT, "GET /repositories/{repo}/diffstat/{commit}", options, first = { length ->
            ApiHost.url(*repoSegments(repo), "diffstat", commit, query = listOf(pageLength(length)))
        }, item = Mappers::changedFile)

    override suspend fun fileContent(repo: RepoRef, commit: String, path: String, maxBytes: Int, options: ReadOptions): BitbucketResult<FileContent> {
        val segments = path.split('/')
        val read = client.readBytes(ApiHost.url(*repoSegments(repo), "src", commit, *segments.toTypedArray()), "GET /repositories/{repo}/src/{commit}/{path}", options, maxBytes)
        return when (read) {
            is BitbucketResult.Success -> BitbucketResult.success(read.value?.let(::fileContentOf) ?: FileContent.TooLarge(maxBytes))
            is BitbucketResult.Failure -> read
        }
    }

    /** Text decoded as UTF-8 (a byte-order mark dropped), or binary when a NUL byte appears near the start, as git judges it. */
    private fun fileContentOf(bytes: ByteArray): FileContent {
        val probe = minOf(bytes.size, BINARY_PROBE_BYTES)
        for (i in 0 until probe) if (bytes[i] == 0.toByte()) return FileContent.Binary
        val text = bytes.toString(Charsets.UTF_8)
        return FileContent.Text(text.removePrefix("\uFEFF"))
    }

    override suspend fun create(repository: NewRepository): BitbucketResult<Repository> {
        val body = buildJsonObject {
            put("scm", "git")
            put("is_private", repository.isPrivate)
            repository.name?.takeIf { it.isNotBlank() }?.let { put("name", it) }
            repository.description.takeIf { it.isNotBlank() }?.let { put("description", it) }
            repository.projectKey?.let { key -> putJsonObject("project") { put("key", key) } }
        }
        return client.writeJson("POST", ApiHost.url("repositories", repository.workspace, repository.slug), "POST /repositories/{repo}", body, Mappers::repository)
    }

    private companion object {
        const val BINARY_PROBE_BYTES = 8000
    }
}

internal class UsersApiImpl(private val client: RestClient) : UsersApi {
    // Bitbucket Cloud says who the token belongs to, so a user name is not needed.
    override suspend fun currentUser(options: ReadOptions, userName: String?): BitbucketResult<AuthenticatedUser> {
        val reply = when (val result = client.read(ApiHost.url("user"), "GET /user", options)) {
            is BitbucketResult.Success -> result.value
            is BitbucketResult.Failure -> return result
        }
        // The granted scopes come in a response header; Bitbucket does not report the token's expiry.
        val scopes = reply.header("x-oauth-scopes").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return client.decodeReply(reply) { element ->
            val user = Mappers.user(Mappers.decode(UserDto.serializer(), element)) ?: throw UnreadableResponse("user without uuid")
            AuthenticatedUser(user, scopes)
        }
    }

    override suspend fun workspaces(page: PageRequest, options: ReadOptions): BitbucketResult<Page<Workspace>> =
        client.readPage(page, PageLimits.WORKSPACES, "GET /user/workspaces", options, first = { length ->
            ApiHost.url("user", "workspaces", query = listOf(pageLength(length)))
        }, item = Mappers::workspaceAccess)

    override suspend fun workspaceMembers(workspace: String, page: PageRequest, options: ReadOptions): BitbucketResult<Page<User>> =
        client.readPage(page, PageLimits.MEMBERS, "GET /workspaces/{workspace}/members", options, first = { length ->
            ApiHost.url("workspaces", workspace, "members", query = listOf(pageLength(length)))
        }, item = Mappers::member)

    override suspend fun searchUsers(repo: RepoRef, query: String, limit: Int, options: ReadOptions): BitbucketResult<List<User>> {
        val wanted = query.trim().lowercase()
        val found = LinkedHashMap<String, User>()
        var page = PageRequest.FIRST
        repeat(UsersApi.SEARCH_MEMBER_PAGES) {
            val members = when (val result = workspaceMembers(repo.workspace, page, options)) {
                is BitbucketResult.Success -> result.value
                is BitbucketResult.Failure -> return result
            }
            members.values.filter { it.matches(wanted) }.forEach { found.putIfAbsent(it.uuid, it) }
            if (found.size >= limit) return BitbucketResult.success(found.values.take(limit))
            page = PageRequest(cursor = members.next ?: return BitbucketResult.success(found.values.toList()))
        }
        return BitbucketResult.success(found.values.toList())
    }

    private fun User.matches(wanted: String): Boolean =
        wanted.isEmpty() || displayName.lowercase().contains(wanted) || nickname?.lowercase()?.contains(wanted) == true
}
