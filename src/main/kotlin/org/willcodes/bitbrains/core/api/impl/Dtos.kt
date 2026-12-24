package org.willcodes.bitbrains.core.api.impl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Bitbucket's JSON, read tolerantly: unknown fields are ignored, missing or null fields take their defaults,
 * and unknown enum-like strings stay strings until mapped.
 */
internal object BitbucketJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
        isLenient = true
    }
}

// Every field has a default, so a missing field never fails decoding; mapping decides what is required.

@Serializable
internal class LinkDto(val href: String? = null)

@Serializable
internal class LinksDto(val self: LinkDto? = null, val html: LinkDto? = null, val avatar: LinkDto? = null)

@Serializable
internal class UserDto(
    @SerialName("display_name") val displayName: String? = null,
    val uuid: String? = null,
    @SerialName("account_id") val accountId: String? = null,
    val nickname: String? = null,
    val links: LinksDto? = null,
)

@Serializable
internal class ContentDto(val raw: String? = null, val html: String? = null)

@Serializable
internal class NameDto(val name: String? = null)

@Serializable
internal class HashDto(val hash: String? = null)

@Serializable
internal class IdDto(val id: Long? = null)

@Serializable
internal class RepositoryDto(
    @SerialName("full_name") val fullName: String? = null,
    val name: String? = null,
    val uuid: String? = null,
    @SerialName("is_private") val isPrivate: Boolean = true,
    val mainbranch: NameDto? = null,
    val links: LinksDto? = null,
)

/** A pull request side's branch; the destination's may carry the merge strategies its settings allow. */
@Serializable
internal class EndpointBranchDto(
    val name: String? = null,
    @SerialName("merge_strategies") val mergeStrategies: List<String> = emptyList(),
    @SerialName("default_merge_strategy") val defaultMergeStrategy: String? = null,
)

@Serializable
internal class EndpointDto(val branch: EndpointBranchDto? = null, val commit: HashDto? = null, val repository: RepositoryDto? = null)

@Serializable
internal class ParticipantDto(
    val user: UserDto? = null,
    val role: String? = null,
    val approved: Boolean = false,
    val state: String? = null,
    @SerialName("participated_on") val participatedOn: String? = null,
)

@Serializable
internal class PullRequestRenderedDto(val description: ContentDto? = null)

@Serializable
internal class PullRequestDto(
    val id: Long = 0,
    val title: String? = null,
    val description: String? = null,
    val state: String? = null,
    val draft: Boolean = false,
    val author: UserDto? = null,
    val source: EndpointDto? = null,
    val destination: EndpointDto? = null,
    val reviewers: List<UserDto> = emptyList(),
    val participants: List<ParticipantDto> = emptyList(),
    @SerialName("comment_count") val commentCount: Int = 0,
    @SerialName("task_count") val taskCount: Int = 0,
    @SerialName("close_source_branch") val closeSourceBranch: Boolean = false,
    @SerialName("created_on") val createdOn: String? = null,
    @SerialName("updated_on") val updatedOn: String? = null,
    val links: LinksDto? = null,
    val rendered: PullRequestRenderedDto? = null,
    @SerialName("closed_by") val closedBy: UserDto? = null,
    val reason: String? = null,
    @SerialName("merge_commit") val mergeCommit: HashDto? = null,
    val queued: Boolean = false,
)

@Serializable
internal class InlineDto(
    val path: String? = null,
    val from: Int? = null,
    val to: Int? = null,
    @SerialName("start_from") val startFrom: Int? = null,
    @SerialName("start_to") val startTo: Int? = null,
    val outdated: Boolean = false,
    @SerialName("src_rev") val sourceRevision: String? = null,
    @SerialName("dest_rev") val destinationRevision: String? = null,
)

@Serializable
internal class ResolutionDto(val user: UserDto? = null, @SerialName("created_on") val createdOn: String? = null)

@Serializable
internal class CommentDto(
    val id: Long = 0,
    @SerialName("created_on") val createdOn: String? = null,
    @SerialName("updated_on") val updatedOn: String? = null,
    val content: ContentDto? = null,
    val user: UserDto? = null,
    val deleted: Boolean = false,
    val inline: InlineDto? = null,
    val pending: Boolean = false,
    val parent: IdDto? = null,
    val resolution: ResolutionDto? = null,
    val links: LinksDto? = null,
)

@Serializable
internal class TaskDto(
    val id: Long = 0,
    val state: String? = null,
    val content: ContentDto? = null,
    val creator: UserDto? = null,
    @SerialName("created_on") val createdOn: String? = null,
    @SerialName("updated_on") val updatedOn: String? = null,
    @SerialName("resolved_on") val resolvedOn: String? = null,
    @SerialName("resolved_by") val resolvedBy: UserDto? = null,
    val comment: IdDto? = null,
    val pending: Boolean = false,
)

@Serializable
internal class CommitAuthorDto(val raw: String? = null, val user: UserDto? = null)

@Serializable
internal class CommitDto(
    val hash: String? = null,
    val message: String? = null,
    val author: CommitAuthorDto? = null,
    val date: String? = null,
    val parents: List<HashDto> = emptyList(),
)

@Serializable
internal class DiffstatFileDto(val path: String? = null)

@Serializable
internal class DiffstatDto(
    val status: String? = null,
    val old: DiffstatFileDto? = null,
    val new: DiffstatFileDto? = null,
    @SerialName("lines_added") val linesAdded: Int = 0,
    @SerialName("lines_removed") val linesRemoved: Int = 0,
)

@Serializable
internal class StatusDto(
    val key: String? = null,
    val state: String? = null,
    val commit: HashDto? = null,
    val name: String? = null,
    val url: String? = null,
    val description: String? = null,
    val refname: String? = null,
    @SerialName("created_on") val createdOn: String? = null,
    @SerialName("updated_on") val updatedOn: String? = null,
)

@Serializable
internal class MergeCheckDto(
    val type: String? = null,
    val status: String? = null,
    val required: Boolean = false,
    val blocking: Boolean = false,
    val state: String? = null,
    val reason: String? = null,
    /** Which check it is: its `kind`, or an app's check's `name`. */
    val check: JsonElement? = null,
    /** What it asks for and what there is, each keyed by a name that depends on the kind. */
    val requirement: JsonElement? = null,
    val observed: JsonElement? = null,
    val message: JsonElement? = null,
    /** An app's check's result; absent while a check that runs with the merge has not started. */
    val uuid: JsonElement? = null,
)

@Serializable
internal class ConflictDto(val path: String? = null, val scenario: String? = null, val message: String? = null)

@Serializable
internal class MergeTaskStatusDto(
    @SerialName("task_status") val taskStatus: String? = null,
    @SerialName("merge_result") val mergeResult: JsonElement? = null,
    val error: JsonObject? = null,
)

@Serializable
internal class BranchDto(val name: String? = null, val target: HashDto? = null)

@Serializable
internal class WorkspaceDto(val slug: String? = null, val name: String? = null, val uuid: String? = null)

@Serializable
internal class WorkspaceAccessDto(val workspace: WorkspaceDto? = null)

@Serializable
internal class MemberDto(val user: UserDto? = null)

@Serializable
internal class PipelineStateDto(val name: String? = null, val result: NameDto? = null, val stage: NameDto? = null)

@Serializable
internal class PipelineDto(
    val uuid: String? = null,
    @SerialName("build_number") val buildNumber: Long = 0,
    val state: PipelineStateDto? = null,
    @SerialName("created_on") val createdOn: String? = null,
    @SerialName("completed_on") val completedOn: String? = null,
)

@Serializable
internal class PipelineStepDto(
    val uuid: String? = null,
    val name: String? = null,
    val state: PipelineStateDto? = null,
    @SerialName("started_on") val startedOn: String? = null,
    @SerialName("completed_on") val completedOn: String? = null,
    @SerialName("duration_in_seconds") val durationInSeconds: Long? = null,
)

@Serializable
internal class TestCaseDto(
    val name: String? = null,
    @SerialName("fully_qualified_name") val fullyQualifiedName: String? = null,
    @SerialName("class_name") val className: String? = null,
    val status: String? = null,
    val duration: JsonElement? = null,
    val message: String? = null,
)
