package org.willcodes.bitbrains.core.api.impl

import org.willcodes.bitbrains.core.api.BitbucketApi
import org.willcodes.bitbrains.core.api.CommentsApi
import org.willcodes.bitbrains.core.api.DiffMode
import org.willcodes.bitbrains.core.api.MergeRequest
import org.willcodes.bitbrains.core.api.MergeStatus
import org.willcodes.bitbrains.core.api.MergeTask
import org.willcodes.bitbrains.core.api.NewComment
import org.willcodes.bitbrains.core.api.NewTask
import org.willcodes.bitbrains.core.api.Page
import org.willcodes.bitbrains.core.api.PageRequest
import org.willcodes.bitbrains.core.api.PipelinesApi
import org.willcodes.bitbrains.core.api.PullRequestQuery
import org.willcodes.bitbrains.core.api.PullRequestUpdate
import org.willcodes.bitbrains.core.api.PullRequestsApi
import org.willcodes.bitbrains.core.api.ReadOptions
import org.willcodes.bitbrains.core.api.RepositoriesApi
import org.willcodes.bitbrains.core.api.TasksApi
import org.willcodes.bitbrains.core.api.UsersApi
import org.willcodes.bitbrains.core.api.unsupportedServer
import org.willcodes.bitbrains.core.model.ActivityEvent
import org.willcodes.bitbrains.core.model.AuthenticatedUser
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Branch
import org.willcodes.bitbrains.core.model.BuildStatus
import org.willcodes.bitbrains.core.model.ChangedFile
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommentResolution
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.core.model.MergeCheck
import org.willcodes.bitbrains.core.model.MergeConflict
import org.willcodes.bitbrains.core.model.NewPullRequest
import org.willcodes.bitbrains.core.model.NewRepository
import org.willcodes.bitbrains.core.model.Participant
import org.willcodes.bitbrains.core.model.Pipeline
import org.willcodes.bitbrains.core.model.PipelineRef
import org.willcodes.bitbrains.core.model.PipelineStep
import org.willcodes.bitbrains.core.model.PipelineTestCase
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.PrTask
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.Repository
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.Workspace

/**
 * The client of an account on a server this plugin cannot talk to yet: every operation fails with
 * [unsupportedServer] at once. It holds no token and sends nothing.
 */
internal object UnsupportedServerApi : BitbucketApi {
    private val refused: BitbucketResult<Nothing> = BitbucketResult.failure(unsupportedServer())

    override val pullRequests: PullRequestsApi = object : PullRequestsApi {
        override suspend fun list(repo: RepoRef, query: PullRequestQuery, page: PageRequest, options: ReadOptions): BitbucketResult<Page<PullRequest>> = refused
        override suspend fun get(id: PrId, options: ReadOptions): BitbucketResult<PullRequest> = refused
        override suspend fun create(repo: RepoRef, request: NewPullRequest): BitbucketResult<PullRequest> = refused
        override suspend fun update(id: PrId, update: PullRequestUpdate): BitbucketResult<PullRequest> = refused
        override suspend fun approve(id: PrId): BitbucketResult<Participant> = refused
        override suspend fun removeApproval(id: PrId): BitbucketResult<Unit> = refused
        override suspend fun requestChanges(id: PrId): BitbucketResult<Participant> = refused
        override suspend fun removeChangeRequest(id: PrId): BitbucketResult<Unit> = refused
        override suspend fun decline(id: PrId, reason: String?, revision: Int?): BitbucketResult<PullRequest> = refused
        override suspend fun merge(id: PrId, request: MergeRequest): BitbucketResult<MergeTask> = refused
        override suspend fun mergeStatus(task: MergeTask): BitbucketResult<MergeStatus> = refused
        override suspend fun mergeabilityChecks(id: PrId, options: ReadOptions): BitbucketResult<List<MergeCheck>> = refused
        override suspend fun conflicts(id: PrId, options: ReadOptions): BitbucketResult<List<MergeConflict>> = refused
        override suspend fun activity(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ActivityEvent>> = refused
        override suspend fun commits(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<Commit>> = refused
        override suspend fun diff(id: PrId, paths: List<String>, options: ReadOptions): BitbucketResult<String> = refused
        override suspend fun diffstat(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ChangedFile>> = refused
        override suspend fun statuses(id: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<BuildStatus>> = refused
    }

    override val comments: CommentsApi = object : CommentsApi {
        override suspend fun list(pr: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<Comment>> = refused
        override suspend fun get(pr: PrId, commentId: Long, options: ReadOptions): BitbucketResult<Comment> = refused
        override suspend fun create(pr: PrId, comment: NewComment): BitbucketResult<Comment> = refused
        override suspend fun edit(pr: PrId, commentId: Long, text: String): BitbucketResult<Comment> = refused
        override suspend fun delete(pr: PrId, commentId: Long): BitbucketResult<Unit> = refused
        override suspend fun resolve(pr: PrId, commentId: Long): BitbucketResult<CommentResolution> = refused
        override suspend fun reopen(pr: PrId, commentId: Long): BitbucketResult<Unit> = refused
    }

    override val tasks: TasksApi = object : TasksApi {
        override suspend fun list(pr: PrId, page: PageRequest, options: ReadOptions): BitbucketResult<Page<PrTask>> = refused
        override suspend fun create(pr: PrId, task: NewTask): BitbucketResult<PrTask> = refused
        override suspend fun edit(pr: PrId, taskId: Long, text: String): BitbucketResult<PrTask> = refused
        override suspend fun resolve(pr: PrId, taskId: Long): BitbucketResult<PrTask> = refused
        override suspend fun reopen(pr: PrId, taskId: Long): BitbucketResult<PrTask> = refused
        override suspend fun delete(pr: PrId, taskId: Long): BitbucketResult<Unit> = refused
        override suspend fun setTask(pr: PrId, commentId: Long, task: Boolean): BitbucketResult<Comment> = refused
    }

    override val pipelines: PipelinesApi = object : PipelinesApi {
        override suspend fun pipeline(repo: RepoRef, ref: PipelineRef, options: ReadOptions): BitbucketResult<Pipeline> = refused
        override suspend fun steps(repo: RepoRef, pipelineUuid: String, page: PageRequest, options: ReadOptions): BitbucketResult<Page<PipelineStep>> = refused
        override suspend fun stepLog(repo: RepoRef, pipelineUuid: String, stepUuid: String): BitbucketResult<String> = refused
        override suspend fun testCases(repo: RepoRef, pipelineUuid: String, stepUuid: String, page: PageRequest): BitbucketResult<Page<PipelineTestCase>> = refused
    }

    override val repositories: RepositoriesApi = object : RepositoriesApi {
        override suspend fun get(repo: RepoRef, options: ReadOptions): BitbucketResult<Repository> = refused
        override suspend fun listAccessible(page: PageRequest, options: ReadOptions): BitbucketResult<Page<Repository>> = refused
        override suspend fun branches(repo: RepoRef, nameContains: String?, page: PageRequest, options: ReadOptions): BitbucketResult<Page<Branch>> = refused
        override suspend fun branch(repo: RepoRef, name: String, options: ReadOptions): BitbucketResult<Branch?> = refused
        override suspend fun defaultReviewers(repo: RepoRef, source: String?, destination: String?, options: ReadOptions, sourceRepo: RepoRef?): BitbucketResult<List<User>> = refused
        override suspend fun commitsBetween(repo: RepoRef, include: String, exclude: String, page: PageRequest): BitbucketResult<Page<Commit>> = refused
        override suspend fun diffBetween(repo: RepoRef, source: String, destination: String, mode: DiffMode, paths: List<String>, options: ReadOptions): BitbucketResult<String> = refused
        override suspend fun diffstatBetween(repo: RepoRef, source: String, destination: String, mode: DiffMode, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ChangedFile>> = refused
        override suspend fun commitDiff(repo: RepoRef, commit: String, paths: List<String>, options: ReadOptions): BitbucketResult<String> = refused
        override suspend fun commitDiffstat(repo: RepoRef, commit: String, page: PageRequest, options: ReadOptions): BitbucketResult<Page<ChangedFile>> = refused
        override suspend fun fileContent(repo: RepoRef, commit: String, path: String, maxBytes: Int, options: ReadOptions): BitbucketResult<FileContent> = refused
        override suspend fun create(repository: NewRepository): BitbucketResult<Repository> = refused
    }

    override val users: UsersApi = object : UsersApi {
        override suspend fun currentUser(options: ReadOptions, userName: String?): BitbucketResult<AuthenticatedUser> = refused
        override suspend fun workspaces(page: PageRequest, options: ReadOptions): BitbucketResult<Page<Workspace>> = refused
        override suspend fun workspaceMembers(workspace: String, page: PageRequest, options: ReadOptions): BitbucketResult<Page<User>> = refused
        override suspend fun searchUsers(repo: RepoRef, query: String, limit: Int, options: ReadOptions): BitbucketResult<List<User>> = refused
    }
}
