package org.willcodes.bitbrains.core.data

import org.willcodes.bitbrains.core.api.UsersApi
import org.willcodes.bitbrains.core.api.unsupportedOperation
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.AuthenticatedUser
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Branch
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.NewPullRequest
import org.willcodes.bitbrains.core.model.NewRepository
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.PullRequestState
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.Workspace
import org.willcodes.bitbrains.core.model.map

/*
 * Account-level access to Bitbucket for callers outside the data layer. Conventions shared by the services here:
 * - Every function is `suspend`, returns a BitbucketResult and throws nothing but cancellation.
 * - Accounts are named by AccountId; an account that is not signed in fails with `Unauthorized`.
 * - Lists that can grow without bound are read up to a limit and returned as a BoundedList; the others are
 *   read to the end.
 */

/** The first items of a longer list: [complete] is false when more existed than were read. */
internal data class BoundedList<out T>(val items: List<T>, val complete: Boolean)

/** Where the next page of a list continues; opaque, and valid only for the account and list it came from. */
@JvmInline
internal value class RepositoryPageToken(val value: String)

/** A page of repositories; [next] is null on the last page. */
internal data class RepositoryPage(val items: List<Repository>, val next: RepositoryPageToken?)

/** A page of branches; [next] is null on the last page. */
internal data class BranchPage(val items: List<Branch>, val next: RepositoryPageToken?)

/** Checks tokens and reads who an account is. An application service. */
internal interface AccountVerifier {
    /**
     * Checks [token] against [server] before any account exists, as sign-in does: returns the user it belongs to,
     * the scopes it was granted and its expiry when Bitbucket reports one. The token goes to [server] only; nothing
     * is cached and the token is not kept. [userName] is the user to read on a server that does not say who a
     * token belongs to; Bitbucket Cloud ignores it. `Unauthorized` for an invalid, expired or revoked token.
     */
    suspend fun verifyToken(server: ServerAddress, token: String, userName: String? = null): BitbucketResult<AuthenticatedUser>

    /**
     * Re-reads the signed-in user and scopes of [account], bypassing the response cache. `Unauthorized` without a
     * request while the account needs to sign in again (it has no usable token); use [verifyToken] for a new one.
     */
    suspend fun verify(account: AccountId): BitbucketResult<AuthenticatedUser>
}

/** Repository-level operations: creating pull requests and repositories, branches, members. An application service. */
internal interface RepositoryService {
    /** The repository itself, with its main branch when Bitbucket names one; `NotFound` when it cannot be seen. */
    suspend fun repository(account: AccountId, repo: RepoRef): BitbucketResult<Repository>

    /** Branches of [repo], only those whose name contains [nameContains] when given, at most [limit]. */
    suspend fun branches(account: AccountId, repo: RepoRef, nameContains: String? = null, limit: Int = 200): BitbucketResult<BoundedList<Branch>>

    /**
     * One page of the branches of [repo] whose name contains [nameContains] (all of them when blank): the first page
     * when [after] is null, otherwise the page [after] (the previous page's [BranchPage.next]) names. For views that
     * search a long list while the user types. This default, for stand-ins, reads [branches] as one last page.
     */
    suspend fun branchesPage(account: AccountId, repo: RepoRef, nameContains: String, after: RepositoryPageToken? = null): BitbucketResult<BranchPage> =
        if (after != null) BitbucketResult.Success(BranchPage(emptyList(), null))
        else branches(account, repo, nameContains.ifBlank { null }).map { BranchPage(it.items, null) }

    /**
     * The repository's effective default reviewers, repository and project level combined, for a pull request from the
     * branch [source] of [sourceRepo] ([repo] when null) into [destination]. Bitbucket Cloud's do not depend on the
     * branches; a server whose do gives none while either branch is unknown.
     */
    suspend fun defaultReviewers(
        account: AccountId,
        repo: RepoRef,
        source: String? = null,
        destination: String? = null,
        sourceRepo: RepoRef? = null,
    ): BitbucketResult<List<User>>

    /** Commits on [source] not on [destination], newest first, at most [limit]. Revisions are branches or commit hashes. */
    suspend fun commitsBetween(account: AccountId, repo: RepoRef, source: String, destination: String, limit: Int = 100): BitbucketResult<BoundedList<Commit>>

    /** Files changed from [destination] to [source], compared from their merge base as a pull request is; read to the end, or to the server's limit. */
    suspend fun changesBetween(account: AccountId, repo: RepoRef, source: String, destination: String): BitbucketResult<FileChanges>

    /** The unified diff from [destination] to [source], of one file when [path] is given, compared as [changesBetween]. */
    suspend fun diffBetween(account: AccountId, repo: RepoRef, source: String, destination: String, path: String? = null): BitbucketResult<String>

    /**
     * The unified diff of [file] alone, compared as [changesBetween]: read with both its paths, as a rename read with
     * one of them shows as an added or deleted file. This default, for stand-ins, reads it by the path it shows.
     */
    suspend fun fileDiffBetween(account: AccountId, repo: RepoRef, source: String, destination: String, file: ChangedFile): BitbucketResult<String> =
        diffBetween(account, repo, source, destination, file.path)

    /** The file at [path] as it is at commit [revision], at most [MAX_FILE_CONTENT_BYTES]. */
    suspend fun fileContent(account: AccountId, repo: RepoRef, revision: String, path: String): BitbucketResult<FileContent> =
        BitbucketResult.Failure(unsupportedOperation())

    /**
     * Pull requests targeting [repo] whose source branch is [sourceBranch] (in [sourceRepo] only, when given), in
     * [states], newest first, at most [limit]; used to find the pull request of the current branch.
     */
    suspend fun pullRequestsForBranch(
        account: AccountId,
        repo: RepoRef,
        sourceBranch: String,
        states: Set<PullRequestState> = setOf(PullRequestState.OPEN),
        sourceRepo: RepoRef? = null,
        limit: Int = 10,
    ): BitbucketResult<BoundedList<PullRequest>>

    /** Creates a pull request in [repo]; `Rejected` with field errors when Bitbucket refuses the input. */
    suspend fun createPullRequest(account: AccountId, repo: RepoRef, request: NewPullRequest): BitbucketResult<PullRequest>

    /** Repositories [account] is a member of, across workspaces, at most [limit]. */
    suspend fun accessibleRepositories(account: AccountId, limit: Int = 500): BitbucketResult<BoundedList<Repository>>

    /**
     * One page of the repositories [account] is a member of, as [accessibleRepositories] lists them: the first page
     * when [after] is null, otherwise the page [after] (the previous page's [RepositoryPage.next]) names. For views
     * that show a long list while it loads. This default, for stand-ins, reads [accessibleRepositories] as one last page.
     */
    suspend fun accessibleRepositoriesPage(account: AccountId, after: RepositoryPageToken? = null): BitbucketResult<RepositoryPage> =
        if (after != null) BitbucketResult.Success(RepositoryPage(emptyList(), null))
        else accessibleRepositories(account).map { RepositoryPage(it.items, null) }

    /**
     * Creates a repository. `Forbidden` names the scopes Bitbucket asks for when the token lacks them (the optional
     * `admin:repository:bitbucket`), and none when the account may not create repositories in the workspace.
     */
    suspend fun createRepository(account: AccountId, repository: NewRepository): BitbucketResult<Repository>

    /** Workspaces [account] belongs to. */
    suspend fun workspaces(account: AccountId): BitbucketResult<List<Workspace>>

    /**
     * The workspaces or projects [account] may create a repository in, as far as the server tells: on Bitbucket Cloud
     * its [workspaces]; on a server with projects, those projects and the user's personal one. The server still
     * decides when a repository is created.
     */
    suspend fun repositoryOwners(account: AccountId): BitbucketResult<List<Workspace>> = workspaces(account)

    /**
     * Members of [workspace] for mention completion, at most [limit]. Cached per account and workspace for the
     * IDE session; [refresh] reads them again. `Forbidden` without the optional `read:workspace:bitbucket` scope.
     */
    suspend fun members(account: AccountId, workspace: String, refresh: Boolean = false, limit: Int = 1000): BitbucketResult<BoundedList<User>>

    /**
     * The users who can be named on pull requests of [repo] and whose name contains [query] (any case; everyone for an
     * empty one), at most [limit], as the server's own search finds them. For servers whose users are too many to read.
     */
    suspend fun findUsers(account: AccountId, repo: RepoRef, query: String, limit: Int = UsersApi.SEARCH_LIMIT): BitbucketResult<List<User>> =
        BitbucketResult.Failure(unsupportedOperation())
}
