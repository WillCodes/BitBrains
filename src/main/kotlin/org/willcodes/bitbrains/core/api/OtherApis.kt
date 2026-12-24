package org.willcodes.bitbrains.core.api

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

/**
 * Bitbucket Pipelines read endpoints, used to show the steps of a build status that came from Pipelines.
 * Needs the optional `read:pipeline:bitbucket` scope: without it every call fails with `Forbidden`.
 * `pipelineUuid` parameters take [Pipeline.uuid].
 */
internal interface PipelinesApi {
    /**
     * Reads one pipeline run, named by uuid or by build number. Reading by build number has not been confirmed
     * against Bitbucket; a `NotFound` for a build number may mean the endpoint takes only uuids.
     */
    suspend fun pipeline(repo: RepoRef, ref: PipelineRef, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Pipeline>

    /** Lists the steps of a run with their state and duration. */
    suspend fun steps(repo: RepoRef, pipelineUuid: String, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<PipelineStep>>

    /**
     * Reads a step's log as text; `NotFound` when the step has no log. When Bitbucket redirects the log to
     * another host the client follows it without sending the token there.
     */
    suspend fun stepLog(repo: RepoRef, pipelineUuid: String, stepUuid: String): BitbucketResult<String>

    /** Lists a step's test cases from its test report; `NotFound` when the step has no report. */
    suspend fun testCases(repo: RepoRef, pipelineUuid: String, stepUuid: String, page: PageRequest = PageRequest.FIRST): BitbucketResult<Page<PipelineTestCase>>
}

/** How two revisions are compared. */
internal enum class DiffMode {
    /** From the merge base of the two to the source, as a pull request shows it (Bitbucket's default, `topic=true`). */
    MERGE_BASE,

    /**
     * Straight from the destination to the source (`topic=false`), whatever their ancestry; used to follow a
     * branch from one pushed revision to the next, including after a force-push.
     */
    DIRECT,
}

/**
 * Repository endpoints. Every function returns a [BitbucketResult]; see [BitbucketApi] for conventions.
 * Revisions (`source`, `destination`, `commit`) are commit hashes, short or full, or branch names.
 */
internal interface RepositoriesApi {
    /** Reads one repository; `NotFound` (possibly unauthenticated) when it cannot be seen. */
    suspend fun get(repo: RepoRef, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Repository>

    /** Lists repositories the current user is a member of, across workspaces, in full-name (workspace/slug) order. */
    suspend fun listAccessible(page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<Repository>>

    /** Lists branches, optionally only those whose name contains [nameContains]. */
    suspend fun branches(repo: RepoRef, nameContains: String? = null, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<Branch>>

    /** The branch called exactly [name], with the commit it is at; null when there is none. */
    suspend fun branch(repo: RepoRef, name: String, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Branch?>

    /**
     * Lists the repository's effective default reviewers (repository and project level) for a pull request from
     * [source] into [destination] (branch names). Bitbucket Cloud's defaults do not depend on the branches and it
     * ignores them; a server whose defaults do may answer with none while either is unknown (null). [sourceRepo] is
     * the repository [source] is in when that is not [repo] (a fork); null means [repo] itself.
     */
    suspend fun defaultReviewers(
        repo: RepoRef,
        source: String? = null,
        destination: String? = null,
        options: ReadOptions = ReadOptions.DEFAULT,
        sourceRepo: RepoRef? = null,
    ): BitbucketResult<List<User>>

    /** Lists commits on [include] that are not on [exclude], newest first; used to preview a new pull request. */
    suspend fun commitsBetween(repo: RepoRef, include: String, exclude: String, page: PageRequest = PageRequest.FIRST): BitbucketResult<Page<Commit>>

    /**
     * Reads the unified diff from [destination] to [source] compared as [mode] says, of the files at [paths] only
     * when some are given; following Bitbucket's redirect is the client's job.
     */
    suspend fun diffBetween(
        repo: RepoRef,
        source: String,
        destination: String,
        mode: DiffMode = DiffMode.MERGE_BASE,
        paths: List<String> = emptyList(),
        options: ReadOptions = ReadOptions.DEFAULT,
    ): BitbucketResult<String>

    /**
     * Reads the unified diff of [file] alone, one of the files changed from [destination] to [source]. A renamed file's
     * diff names both its paths, so it reads as a rename and not as a deleted and an added file.
     */
    suspend fun fileDiffBetween(
        repo: RepoRef,
        source: String,
        destination: String,
        file: ChangedFile,
        mode: DiffMode = DiffMode.MERGE_BASE,
        options: ReadOptions = ReadOptions.DEFAULT,
    ): BitbucketResult<String> = diffBetween(repo, source, destination, mode, listOfNotNull(file.oldPath, file.newPath).distinct(), options)

    /** Lists files changed from [destination] to [source], with line counts, compared as [mode] says. */
    suspend fun diffstatBetween(
        repo: RepoRef,
        source: String,
        destination: String,
        mode: DiffMode = DiffMode.MERGE_BASE,
        page: PageRequest = PageRequest.FIRST,
        options: ReadOptions = ReadOptions.DEFAULT,
    ): BitbucketResult<Page<ChangedFile>>

    /** Reads the unified diff of [commit] against its first parent, of the files at [paths] only when some are given. */
    suspend fun commitDiff(repo: RepoRef, commit: String, paths: List<String> = emptyList(), options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<String>

    /** Lists the files [commit] changed against its first parent, with line counts. */
    suspend fun commitDiffstat(repo: RepoRef, commit: String, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<ChangedFile>>

    /**
     * Reads the file at [path] as it is at [commit]: its text, [FileContent.Binary] when it holds binary data, or
     * [FileContent.TooLarge] when it is larger than [maxBytes] (nothing more is read). `NotFound` when the commit or
     * the file does not exist.
     */
    suspend fun fileContent(repo: RepoRef, commit: String, path: String, maxBytes: Int, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<FileContent>

    /** Creates a repository; needs the optional `admin:repository:bitbucket` scope. */
    suspend fun create(repository: NewRepository): BitbucketResult<Repository>
}

/** User and workspace endpoints. Every function returns a [BitbucketResult]; see [BitbucketApi] for conventions. */
internal interface UsersApi {
    /**
     * Reads the user the token belongs to, its granted scopes and expiry when reported; `Unauthorized` for a bad token.
     * [userName] names the user to read on a server that does not say who a token belongs to; Bitbucket Cloud
     * ignores it.
     */
    suspend fun currentUser(options: ReadOptions = ReadOptions.DEFAULT, userName: String? = null): BitbucketResult<AuthenticatedUser>

    /** Lists the workspaces the current user belongs to. */
    suspend fun workspaces(page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<Workspace>>

    /**
     * Lists where the current user may create a repository, as far as the server tells: on Bitbucket Cloud the
     * [workspaces]; on a server with projects, the user's personal project followed by the others.
     */
    suspend fun repositoryOwners(page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<Workspace>> =
        workspaces(page, options)

    /**
     * Lists workspace members for mention completion. Bitbucket has no name search, so callers cache the list
     * and filter it themselves. Needs the optional `read:workspace:bitbucket` scope.
     */
    suspend fun workspaceMembers(workspace: String, page: PageRequest = PageRequest.FIRST, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<Page<User>>

    /**
     * Finds users who can be named on pull requests of [repo] and whose display name or nickname contains [query]
     * (any case), at most [limit] of them. On Bitbucket Cloud, which has no name search, this reads the members of
     * the repository's workspace (at most [SEARCH_MEMBER_PAGES] pages) and filters them, so it needs the same scope
     * as [workspaceMembers]; a server with its own search asks it instead.
     */
    suspend fun searchUsers(repo: RepoRef, query: String, limit: Int = SEARCH_LIMIT, options: ReadOptions = ReadOptions.DEFAULT): BitbucketResult<List<User>>

    companion object {
        /** The default number of users [searchUsers] returns. */
        const val SEARCH_LIMIT: Int = 25

        /** The most pages of workspace members a Cloud [searchUsers] reads. */
        const val SEARCH_MEMBER_PAGES: Int = 10
    }
}
