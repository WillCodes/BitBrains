package org.willcodes.bitbrains.core.data.impl

import org.willcodes.bitbrains.core.account.OptionalScope
import org.willcodes.bitbrains.core.api.DiffMode
import org.willcodes.bitbrains.core.api.PageCursor
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.PullRequestQuery
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.data.BoundedList
import org.willcodes.bitbrains.core.data.BranchPage
import org.willcodes.bitbrains.core.data.FileChanges
import org.willcodes.bitbrains.core.data.MAX_FILE_CONTENT_BYTES
import org.willcodes.bitbrains.core.data.MAX_FILE_DIFF_BYTES
import org.willcodes.bitbrains.core.data.RepositoryPage
import org.willcodes.bitbrains.core.data.RepositoryPageToken
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.model.AccountId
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
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.Workspace
import org.willcodes.bitbrains.core.model.map
import org.willcodes.bitbrains.core.model.onSuccess
import java.util.concurrent.ConcurrentHashMap

/**
 * Repository-level operations over the REST client. Workspace members are kept in memory per account and
 * workspace until refreshed; entries of accounts that are no longer signed in are dropped on the next read.
 */
internal class RepositoryServiceCore(private val env: DataEnvironment) : RepositoryService {
    private val access = ApiAccess(env)

    private data class MembersKey(val account: AccountId, val workspace: String)

    /** Members read with [limit]; enough for any request up to that limit, or for every request when complete. */
    private class CachedMembers(val members: BoundedList<User>, val limit: Int)

    private val members = ConcurrentHashMap<MembersKey, CachedMembers>()

    override suspend fun repository(account: AccountId, repo: RepoRef): BitbucketResult<Repository> =
        access.call(account) { it.repositories.get(repo) }

    override suspend fun branches(account: AccountId, repo: RepoRef, nameContains: String?, limit: Int): BitbucketResult<BoundedList<Branch>> =
        access.call(account) { api -> readBounded(limit) { api.repositories.branches(repo, nameContains, it) } }

    override suspend fun branchesPage(account: AccountId, repo: RepoRef, nameContains: String, after: RepositoryPageToken?): BitbucketResult<BranchPage> =
        access.call(account) { api ->
            api.repositories.branches(repo, nameContains.ifBlank { null }, PageRequest(BRANCH_PAGE_LENGTH, after?.let { PageCursor(it.value) }))
                .map { page -> BranchPage(page.values, page.next?.let { RepositoryPageToken(it.value) }) }
        }

    override suspend fun defaultReviewers(account: AccountId, repo: RepoRef, source: String?, destination: String?, sourceRepo: RepoRef?): BitbucketResult<List<User>> =
        access.call(account) { it.repositories.defaultReviewers(repo, source, destination, sourceRepo = sourceRepo) }

    override suspend fun commitsBetween(account: AccountId, repo: RepoRef, source: String, destination: String, limit: Int): BitbucketResult<BoundedList<Commit>> =
        access.call(account) { api -> readBounded(limit) { api.repositories.commitsBetween(repo, include = source, exclude = destination, page = it) } }

    override suspend fun changesBetween(account: AccountId, repo: RepoRef, source: String, destination: String): BitbucketResult<FileChanges> =
        access.call(account) { api ->
            readFileChanges { api.repositories.diffstatBetween(repo, source, destination, DiffMode.MERGE_BASE, it) }
        }

    override suspend fun diffBetween(account: AccountId, repo: RepoRef, source: String, destination: String, path: String?): BitbucketResult<String> =
        access.call(account) { it.repositories.diffBetween(repo, source, destination, DiffMode.MERGE_BASE, listOfNotNull(path)) }

    override suspend fun fileDiffBetween(account: AccountId, repo: RepoRef, source: String, destination: String, file: ChangedFile): BitbucketResult<String> =
        access.call(account) { it.repositories.fileDiffBetween(repo, source, destination, file, DiffMode.MERGE_BASE, ReadOptions(maxBytes = MAX_FILE_DIFF_BYTES)) }

    override suspend fun fileContent(account: AccountId, repo: RepoRef, revision: String, path: String): BitbucketResult<FileContent> =
        access.call(account) { it.repositories.fileContent(repo, revision, path, MAX_FILE_CONTENT_BYTES) }

    override suspend fun pullRequestsForBranch(
        account: AccountId,
        repo: RepoRef,
        sourceBranch: String,
        states: Set<PullRequestState>,
        sourceRepo: RepoRef?,
        limit: Int,
    ): BitbucketResult<BoundedList<PullRequest>> = access.call(account) { api ->
        val query = PullRequestQuery(states = states, sourceBranch = sourceBranch)
        // Bitbucket's order is not by creation, so every match is read (a branch has few) and sorted before bounding.
        readBounded(BRANCH_SCAN_LIMIT, keep = { sourceRepo == null || it.source.repository == sourceRepo }) { api.pullRequests.list(repo, query, it) }
            .map { found ->
                val newestFirst = found.items.sortedWith(compareByDescending<PullRequest> { it.createdOn }.thenByDescending { it.id.number })
                BoundedList(newestFirst.take(limit), found.complete && newestFirst.size <= limit)
            }
    }

    private companion object {
        /** At most this many pull requests of one source branch are examined. */
        const val BRANCH_SCAN_LIMIT = 500

        /** Repositories asked for per page; the REST client clamps it to what Bitbucket allows. */
        const val REPOSITORY_PAGE_LENGTH = 100

        /** Branches asked for per page; clamped as the repositories are. */
        const val BRANCH_PAGE_LENGTH = 100
    }

    override suspend fun createPullRequest(account: AccountId, repo: RepoRef, request: NewPullRequest): BitbucketResult<PullRequest> =
        access.call(account) { it.pullRequests.create(repo, request) }

    override suspend fun accessibleRepositories(account: AccountId, limit: Int): BitbucketResult<BoundedList<Repository>> =
        access.call(account) { api -> readBounded(limit) { api.repositories.listAccessible(it) } }

    override suspend fun accessibleRepositoriesPage(account: AccountId, after: RepositoryPageToken?): BitbucketResult<RepositoryPage> =
        access.call(account) { api ->
            api.repositories.listAccessible(PageRequest(REPOSITORY_PAGE_LENGTH, after?.let { PageCursor(it.value) }))
                .map { page -> RepositoryPage(page.values, page.next?.let { RepositoryPageToken(it.value) }) }
        }

    override suspend fun createRepository(account: AccountId, repository: NewRepository): BitbucketResult<Repository> =
        access.call(account) { it.repositories.create(repository) }

    override suspend fun workspaces(account: AccountId): BitbucketResult<List<Workspace>> =
        access.call(account) { api -> readAllPages { api.users.workspaces(it) } }

    override suspend fun repositoryOwners(account: AccountId): BitbucketResult<List<Workspace>> =
        access.call(account) { api -> readAllPages { api.users.repositoryOwners(it) } }

    override suspend fun members(account: AccountId, workspace: String, refresh: Boolean, limit: Int): BitbucketResult<BoundedList<User>> {
        forgetSignedOutAccounts()
        val key = MembersKey(account, workspace)
        val cached = members[key]?.takeUnless { refresh }?.takeIf { it.members.complete || it.limit >= limit }
        if (cached != null) {
            // The account must still be usable; a cached list is not a way around signing in again.
            (access.client(account) as? BitbucketResult.Failure)?.let { return it }
            val items = cached.members.items
            return BitbucketResult.Success(BoundedList(items.take(limit), cached.members.complete && items.size <= limit))
        }
        val options = if (refresh) ReadOptions.FRESH else ReadOptions.DEFAULT
        return access.callNeeding(OptionalScope.MENTIONS.scope, account) { api -> readBounded(limit) { api.users.workspaceMembers(workspace, it, options) } }
            .onSuccess { members[key] = CachedMembers(it, limit) }
    }

    override suspend fun findUsers(account: AccountId, repo: RepoRef, query: String, limit: Int): BitbucketResult<List<User>> =
        access.call(account) { it.users.searchUsers(repo, query, limit) }

    private fun forgetSignedOutAccounts() {
        val signedIn = env.accountRegistry().accounts.value.map { it.id }.toSet()
        members.keys.removeIf { it.account !in signedIn }
    }
}

/** The application service. */
internal class RepositoryServiceImpl : RepositoryService by RepositoryServiceCore(PlatformDataEnvironment)
