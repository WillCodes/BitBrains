package org.willcodes.bitbrains.core.api.dc.impl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.willcodes.bitbrains.core.api.CoreApiBundle
import org.willcodes.bitbrains.core.api.DiffMode
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.PipelinesApi
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.RepositoriesApi
import org.willcodes.bitbrains.core.api.UNSUPPORTED_FIELD
import org.willcodes.bitbrains.core.api.impl.UnreadableResponse
import org.willcodes.bitbrains.core.api.unsupportedOperation
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Branch
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.NewRepository
import org.willcodes.bitbrains.core.model.Pipeline
import org.willcodes.bitbrains.core.model.PipelineRef
import org.willcodes.bitbrains.core.model.PipelineStep
import org.willcodes.bitbrains.core.model.PipelineTestCase
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.map
import java.net.URI

/** The repository endpoints of Bitbucket Data Center. Changed-file lists carry no line counts on this server. */
internal class DcRepositoriesApi(private val client: DcRestClient) : RepositoriesApi {
    private val host get() = client.host
    private val mappers = DcMappers(client.host, client.state.userNames)

    /** Reads the repository, then its default branch (left unknown when that read fails). */
    override suspend fun get(repo: RepoRef, options: ReadOptions): BitbucketResult<Repository> {
        val element = when (val read = client.readJson(host.api(*host.repo(repo)), "GET /projects/{key}/repos/{repo}", options) { it }) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val main = client.readJson(host.api(*host.repo(repo), "default-branch"), "GET /projects/{key}/repos/{repo}/default-branch", options) {
            mappers.branch(it).name
        }
        return mapped { mappers.repository(element, (main as? BitbucketResult.Success)?.value) }
    }

    /**
     * Lists the repositories the user may read, across projects. The search's permission parameter is documented
     * only loosely; this is the one place to change if the server wants another form.
     */
    override suspend fun listAccessible(page: PageRequest, options: ReadOptions): BitbucketResult<Page<Repository>> =
        client.readPage(page, DcPageLimits.REPOSITORIES, "GET /repos?permission", options, first = { length ->
            host.api("repos", query = listOf("permission" to "REPO_READ", "limit" to length?.toString()))
        }) { mappers.repository(it) }

    override suspend fun branches(repo: RepoRef, nameContains: String?, page: PageRequest, options: ReadOptions): BitbucketResult<Page<Branch>> =
        client.readPage(page, DcPageLimits.BRANCHES, "GET /projects/{key}/repos/{repo}/branches", options, first = { length ->
            host.api(*host.repo(repo), "branches", query = listOf("filterText" to nameContains?.takeIf { it.isNotBlank() }, "limit" to length?.toString()))
        }) { mappers.branch(it) }

    // The list of branches can only be searched by a part of their names: the newest commit of the ref itself tells where it is.
    override suspend fun branch(repo: RepoRef, name: String, options: ReadOptions): BitbucketResult<Branch?> =
        when (val tip = commitOf(repo, ServerHost.branchRef(name), options)) {
            is BitbucketResult.Success -> BitbucketResult.success(Branch(name, tip.value))
            is BitbucketResult.Failure -> if (tip.error is BitbucketError.NotFound) BitbucketResult.success(null) else tip
        }

    /**
     * The default reviewers the server's conditions name for a pull request from [source] into [destination]. The
     * server needs both branches and the ids of both repositories (the source's own when it is a fork); while either
     * branch is unknown there are none. Its answer is read as a list of users, or as conditions each naming reviewers,
     * whichever it is.
     */
    override suspend fun defaultReviewers(repo: RepoRef, source: String?, destination: String?, options: ReadOptions, sourceRepo: RepoRef?): BitbucketResult<List<User>> {
        if (source.isNullOrBlank() || destination.isNullOrBlank()) return BitbucketResult.success(emptyList())
        val targetId = when (val read = repositoryId(repo, options)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val sourceId = if (sourceRepo == null || sourceRepo == repo) targetId else when (val read = repositoryId(sourceRepo, options)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        val url = host.group(
            "default-reviewers", *host.repo(repo), "reviewers",
            query = listOf("sourceRepoId" to sourceId, "targetRepoId" to targetId, "sourceRefId" to ServerHost.branchRef(source), "targetRefId" to ServerHost.branchRef(destination)),
        )
        return client.readJson(url, "GET /default-reviewers/projects/{key}/repos/{repo}/reviewers", options) { element ->
            val entries = (element as? JsonArray) ?: ((element as? JsonObject)?.get("values") as? JsonArray) ?: throw UnreadableResponse("reviewers are not a list")
            entries.flatMap(::reviewersOf).mapNotNull { runCatching { mappers.user(it) }.getOrNull() }.distinctBy { it.uuid }
        }
    }

    /** The people [entry] names: itself, or, when it is a condition, its reviewers and then the members of its groups. */
    private fun reviewersOf(entry: JsonElement): List<JsonElement> {
        val people = (entry as? JsonObject)?.get("reviewers") as? JsonArray
        val groups = (entry as? JsonObject)?.get("reviewerGroups") as? JsonArray
        if (people == null && groups == null) return listOf(entry)
        return people.orEmpty() + groups.orEmpty().flatMap { group -> ((group as? JsonObject)?.get("users") as? JsonArray).orEmpty() }
    }

    private suspend fun repositoryId(repo: RepoRef, options: ReadOptions): BitbucketResult<String> =
        client.readJson(host.api(*host.repo(repo)), "GET /projects/{key}/repos/{repo}", options) {
            (mappers.decode(DcRepositoryDto.serializer(), it).id ?: throw UnreadableResponse("repository without id")).toString()
        }

    override suspend fun commitsBetween(repo: RepoRef, include: String, exclude: String, page: PageRequest): BitbucketResult<Page<Commit>> =
        client.readPage(page, DcPageLimits.COMMITS, "GET /projects/{key}/repos/{repo}/commits?since&until", ReadOptions.DEFAULT, first = { length ->
            host.api(*host.repo(repo), "commits", query = listOf("since" to exclude, "until" to include, "limit" to length?.toString()))
        }) { mappers.commit(it) }

    /**
     * The diff from [destination] to [source]. Compared from their merge base, the base is read first; directly, the
     * diff is between the two. Only some of the files: one diff per path, joined.
     */
    override suspend fun diffBetween(repo: RepoRef, source: String, destination: String, mode: DiffMode, paths: List<String>, options: ReadOptions): BitbucketResult<String> {
        val since = when (val base = oldSide(repo, source, destination, mode, options)) {
            is BitbucketResult.Success -> base.value
            is BitbucketResult.Failure -> return base
        }
        return rawDiffs(paths) { segments -> host.api(*host.repo(repo), "diff", *segments, query = listOf("since" to since, "until" to source)) }
            .let { readJoined(it, "GET /projects/{key}/repos/{repo}/diff/{path}?since&until", options) }
    }

    /** One file's diff, read at its new path; the server pairs a renamed file only when told its old path as well. */
    override suspend fun fileDiffBetween(repo: RepoRef, source: String, destination: String, file: ChangedFile, mode: DiffMode, options: ReadOptions): BitbucketResult<String> {
        val segments = host.pathSegments(file.path) ?: return unsafePath()
        val since = when (val base = oldSide(repo, source, destination, mode, options)) {
            is BitbucketResult.Success -> base.value
            is BitbucketResult.Failure -> return base
        }
        val renamedFrom = file.oldPath?.takeIf { file.newPath != null && it != file.newPath }
        val url = host.api(*host.repo(repo), "diff", *segments, query = listOf("since" to since, "until" to source, "srcPath" to renamedFrom))
        return client.readDiff(url, "GET /projects/{key}/repos/{repo}/diff/{path}?since&until", options)
    }

    /** The revision the old side of a diff from [destination] to [source] is read at. */
    private suspend fun oldSide(repo: RepoRef, source: String, destination: String, mode: DiffMode, options: ReadOptions): BitbucketResult<String> = when (mode) {
        DiffMode.DIRECT -> BitbucketResult.success(destination)
        DiffMode.MERGE_BASE -> mergeBase(repo, source, destination, options)
    }

    /**
     * The commit [ref] names, for an endpoint that takes a commit and not any ref. A branch name may hold a `/`, which a
     * path segment cannot carry, so anything but a hash is looked up first as the newest commit reachable from it.
     */
    private suspend fun commitOf(repo: RepoRef, ref: String, options: ReadOptions): BitbucketResult<String> {
        if (CommitHashes.isValid(ref.lowercase())) return BitbucketResult.success(ref)
        val url = host.api(*host.repo(repo), "commits", query = listOf("until" to ref, "limit" to "1"))
        return client.readJson(url, "GET /projects/{key}/repos/{repo}/commits?until", options) {
            val first = ((it as? JsonObject)?.get("values") as? JsonArray)?.firstOrNull() ?: throw UnreadableResponse("no commit for a ref")
            mappers.commit(first).hash
        }
    }

    private suspend fun mergeBase(repo: RepoRef, source: String, destination: String, options: ReadOptions): BitbucketResult<String> {
        val commit = when (val found = commitOf(repo, source, options)) {
            is BitbucketResult.Success -> found.value
            is BitbucketResult.Failure -> return found
        }
        val other = when (val found = commitOf(repo, destination, options)) {
            is BitbucketResult.Success -> found.value
            is BitbucketResult.Failure -> return found
        }
        val url = host.api(*host.repo(repo), "commits", commit, "merge-base", query = listOf("otherCommitId" to other))
        val reply = when (val read = client.read(url, "GET /projects/{key}/repos/{repo}/commits/{commit}/merge-base", options)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return read
        }
        // The server answers with nothing when the two share no commit.
        if (reply.status == 204 || reply.body.isEmpty()) {
            return BitbucketResult.failure(BitbucketError.Rejected(fieldErrors = mapOf(UNSUPPORTED_FIELD to CoreApiBundle.message("refused.no.common.history"))))
        }
        return client.decodeReply(reply) {
            mappers.hashOrNull(((it as? JsonObject)?.get("id") as? JsonPrimitive)?.content) ?: throw UnreadableResponse("merge base without id")
        }
    }

    /** The URLs of the raw diffs to read: one for the whole change when [paths] is empty, else one per path. */
    private fun rawDiffs(paths: List<String>, url: (Array<String>) -> URI): List<URI>? =
        if (paths.isEmpty()) listOf(url(emptyArray())) else paths.map { path -> url(host.pathSegments(path) ?: return null) }

    private suspend fun readJoined(urls: List<URI>?, template: String, options: ReadOptions): BitbucketResult<String> {
        if (urls == null) return BitbucketResult.failure(BitbucketError.Unexpected())
        if (urls.size > MAX_JOINED_PATHS) return tooManyPaths(client.log, urls.size)
        val text = StringBuilder()
        for (url in urls) {
            when (val read = client.readDiff(url, template, options)) {
                is BitbucketResult.Success -> text.append(read.value).also { if (read.value.isNotEmpty() && !read.value.endsWith("\n")) it.append('\n') }
                is BitbucketResult.Failure -> return read
            }
        }
        return BitbucketResult.success(text.toString())
    }

    /** Changed files from [destination] to [source]: compared as a pull request would be, or between the two commits. */
    override suspend fun diffstatBetween(repo: RepoRef, source: String, destination: String, mode: DiffMode, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ChangedFile>> =
        client.readPage(page, DcPageLimits.CHANGES, "GET /projects/{key}/repos/{repo}/changes", options, first = { length ->
            when (mode) {
                DiffMode.MERGE_BASE -> host.api(*host.repo(repo), "compare", "changes", query = listOf("from" to source, "to" to destination, "limit" to length?.toString()))
                DiffMode.DIRECT -> host.api(*host.repo(repo), "changes", query = listOf("since" to destination, "until" to source, "limit" to length?.toString()))
            }
        }, mayEndAtLimit = true) { mappers.changedFile(it) }

    override suspend fun commitDiff(repo: RepoRef, commit: String, paths: List<String>, options: ReadOptions): BitbucketResult<String> {
        val hash = when (val found = commitOf(repo, commit, options)) {
            is BitbucketResult.Success -> found.value
            is BitbucketResult.Failure -> return found
        }
        return readJoined(rawDiffs(paths) { segments -> host.api(*host.repo(repo), "commits", hash, "diff", *segments) }, "GET /projects/{key}/repos/{repo}/commits/{commit}/diff/{path}", options)
    }

    override suspend fun commitDiffstat(repo: RepoRef, commit: String, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ChangedFile>> {
        val hash = when (val found = if (page.cursor == null) commitOf(repo, commit, options) else BitbucketResult.success(commit)) {
            is BitbucketResult.Success -> found.value
            is BitbucketResult.Failure -> return found
        }
        return client.readPage(page, DcPageLimits.CHANGES, "GET /projects/{key}/repos/{repo}/commits/{commit}/changes", options, first = { length ->
            host.api(*host.repo(repo), "commits", hash, "changes", query = listOf("limit" to length?.toString()))
        }, mayEndAtLimit = true) { mappers.changedFile(it) }
    }

    /**
     * The file's raw bytes at [commit]. A path whose name the server's address rules cannot carry (a `;` or `\` in a
     * name) is refused without a request.
     */
    override suspend fun fileContent(repo: RepoRef, commit: String, path: String, maxBytes: Int, options: ReadOptions): BitbucketResult<FileContent> {
        val segments = host.pathSegments(path) ?: return unsafePath()
        val url = host.api(*host.repo(repo), "raw", *segments, query = listOf("at" to commit))
        if (!host.isOwn(url)) return unsafePath()
        return client.readBytes(url, "GET /projects/{key}/repos/{repo}/raw/{path}", options, maxBytes, refuse = { webPageInsteadOfFile(path, it) }).map { bytes ->
            bytes?.let(::fileContentOf) ?: FileContent.TooLarge(maxBytes)
        }
    }

    private fun unsafePath(): BitbucketResult<Nothing> =
        BitbucketResult.failure(BitbucketError.Rejected(fieldErrors = mapOf(UNSUPPORTED_FIELD to CoreApiBundle.message("refused.path.unsafe"))))

    /** Text decoded as UTF-8 (a byte-order mark dropped), or binary when a NUL byte appears near the start, as git judges it. */
    private fun fileContentOf(bytes: ByteArray): FileContent {
        val probe = minOf(bytes.size, BINARY_PROBE_BYTES)
        for (i in 0 until probe) if (bytes[i] == 0.toByte()) return FileContent.Binary
        return FileContent.Text(bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
    }

    /**
     * Creates a git repository in the project [NewRepository.projectKey] (or the workspace's project). The server
     * takes the name and decides visibility from the project, so [NewRepository.isPrivate] is not sent.
     * When the answer leaves out who can see the project, the project is read once for it; when that does not tell
     * either, the repository comes back with its visibility unknown.
     */
    override suspend fun create(repository: NewRepository): BitbucketResult<Repository> {
        val project = repository.projectKey ?: repository.workspace
        val body = buildJsonObject {
            put("name", repository.slug)
            put("scmId", "git")
        }
        val url = host.api("projects", ServerHost.projectKey(project), "repos")
        val answer = client.writeJson("POST", url, "POST /projects/{key}/repos", body) { element: JsonElement -> element to mappers.repository(element) }
        val (element, created) = when (answer) {
            is BitbucketResult.Success -> answer.value
            is BitbucketResult.Failure -> return answer
        }
        if (created.visibilityKnown) return BitbucketResult.success(created)
        val projectPublic = client.readJson(host.api("projects", ServerHost.projectKey(project)), "GET /projects/{key}", ReadOptions.FRESH) {
            mappers.decode(DcProjectDto.serializer(), it).public
        }
        return mapped { mappers.repository(element, projectPublic = (projectPublic as? BitbucketResult.Success)?.value) }
    }

    private companion object {
        const val BINARY_PROBE_BYTES = 8000
    }
}

/** Bitbucket Data Center has no Pipelines: every call is refused without a request. */
internal object DcPipelinesApi : PipelinesApi {
    override suspend fun pipeline(repo: RepoRef, ref: PipelineRef, options: ReadOptions): BitbucketResult<Pipeline> = BitbucketResult.failure(unsupportedOperation())

    override suspend fun steps(repo: RepoRef, pipelineUuid: String, page: PageRequest, options: ReadOptions): BitbucketResult<Page<PipelineStep>> =
        BitbucketResult.failure(unsupportedOperation())

    override suspend fun stepLog(repo: RepoRef, pipelineUuid: String, stepUuid: String): BitbucketResult<String> = BitbucketResult.failure(unsupportedOperation())

    override suspend fun testCases(repo: RepoRef, pipelineUuid: String, stepUuid: String, page: PageRequest): BitbucketResult<Page<PipelineTestCase>> =
        BitbucketResult.failure(unsupportedOperation())
}
