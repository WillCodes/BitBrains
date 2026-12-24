package org.willcodes.bitbrains.core.api.dc.impl

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Bitbucket Data Center's JSON, read with the same tolerant settings as Cloud's: every field has a default, so a
// missing field never fails decoding; the mappers decide what is required.

@Serializable
internal class DcUserDto(
    val name: String? = null,
    val slug: String? = null,
    val displayName: String? = null,
    val emailAddress: String? = null,
    val id: Long? = null,
    val active: Boolean = true,
    val type: String? = null,
    val avatarUrl: String? = null,
)

@Serializable
internal class DcParticipantDto(
    val user: DcUserDto? = null,
    val role: String? = null,
    val approved: Boolean = false,
    val status: String? = null,
    val lastReviewedCommit: String? = null,
)

@Serializable
internal class DcProjectDto(
    val key: String? = null,
    val name: String? = null,
    val id: Long? = null,
    val type: String? = null,
    val public: Boolean? = null,
    val owner: DcUserDto? = null,
)

@Serializable
internal class DcLinkDto(val href: String? = null, val name: String? = null)

@Serializable
internal class DcLinksDto(val self: List<DcLinkDto> = emptyList(), val clone: JsonElement? = null)

@Serializable
internal class DcRepositoryDto(
    val id: Long? = null,
    val slug: String? = null,
    val name: String? = null,
    val project: DcProjectDto? = null,
    val public: Boolean? = null,
    val archived: Boolean = false,
    val links: DcLinksDto? = null,
)

@Serializable
internal class DcRefDto(
    val id: String? = null,
    val displayId: String? = null,
    val latestCommit: String? = null,
    val type: String? = null,
    val repository: DcRepositoryDto? = null,
)

@Serializable
internal class DcPullRequestDto(
    val id: Long = 0,
    val version: Int? = null,
    val title: String? = null,
    val description: String? = null,
    val descriptionAsHtml: String? = null,
    val state: String? = null,
    val draft: Boolean = false,
    val createdDate: Long? = null,
    val updatedDate: Long? = null,
    val closedDate: Long? = null,
    val fromRef: DcRefDto? = null,
    val toRef: DcRefDto? = null,
    val author: DcParticipantDto? = null,
    val reviewers: List<DcParticipantDto> = emptyList(),
    val participants: List<DcParticipantDto> = emptyList(),
    val properties: JsonObject? = null,
    val links: DcLinksDto? = null,
)

@Serializable
internal class DcMultilineMarkerDto(val startLine: Int? = null, val startLineType: String? = null)

@Serializable
internal class DcMultilineSpanDto(
    val srcSpanStart: Int? = null,
    val srcSpanEnd: Int? = null,
    val dstSpanStart: Int? = null,
    val dstSpanEnd: Int? = null,
)

/** A comment's position. [path] and [srcPath] arrive as text or as a path object; read them with [pathText]. */
@Serializable
internal class DcAnchorDto(
    val diffType: String? = null,
    val fromHash: String? = null,
    val toHash: String? = null,
    val path: JsonElement? = null,
    val srcPath: JsonElement? = null,
    val line: Int? = null,
    val lineType: String? = null,
    val fileType: String? = null,
    val multilineMarker: DcMultilineMarkerDto? = null,
    val multilineSpan: DcMultilineSpanDto? = null,
    val orphaned: Boolean = false,
)

@Serializable
internal class DcParentDto(val id: Long = 0)

@Serializable
internal class DcCommentDto(
    val id: Long = 0,
    val version: Int? = null,
    val text: String? = null,
    val html: String? = null,
    val author: DcUserDto? = null,
    val createdDate: Long? = null,
    val updatedDate: Long? = null,
    val parent: DcParentDto? = null,
    val comments: List<DcCommentDto> = emptyList(),
    val anchor: DcAnchorDto? = null,
    val severity: String? = null,
    val state: String? = null,
    val pending: Boolean = false,
    val reply: Boolean = false,
    val resolvedDate: Long? = null,
    val resolver: DcUserDto? = null,
    val threadResolved: Boolean = false,
    val threadResolvedDate: Long? = null,
    val threadResolver: DcUserDto? = null,
)

@Serializable
internal class DcActivityDto(
    val id: Long = 0,
    val createdDate: Long? = null,
    val user: DcUserDto? = null,
    val action: String? = null,
    val commentAction: String? = null,
    val comment: DcCommentDto? = null,
    val commentAnchor: DcAnchorDto? = null,
    val fromHash: String? = null,
    val previousFromHash: String? = null,
    val toHash: String? = null,
    val previousToHash: String? = null,
    val addedReviewers: List<DcUserDto> = emptyList(),
    val removedReviewers: List<DcUserDto> = emptyList(),
)

@Serializable
internal class DcCommitAuthorDto(val name: String? = null, val emailAddress: String? = null)

@Serializable
internal class DcCommitParentDto(val id: String? = null, val displayId: String? = null)

@Serializable
internal class DcCommitDto(
    val id: String? = null,
    val displayId: String? = null,
    val message: String? = null,
    val author: DcCommitAuthorDto? = null,
    val authorTimestamp: Long? = null,
    val committerTimestamp: Long? = null,
    val parents: List<DcCommitParentDto> = emptyList(),
)

@Serializable
internal class DcChangeSideDto(val type: String? = null, val path: JsonElement? = null)

@Serializable
internal class DcConflictDto(val ourChange: DcChangeSideDto? = null, val theirChange: DcChangeSideDto? = null)

@Serializable
internal class DcChangeDto(
    val path: JsonElement? = null,
    val srcPath: JsonElement? = null,
    val type: String? = null,
    val nodeType: String? = null,
    val conflict: DcConflictDto? = null,
)

@Serializable
internal class DcBuildStatusDto(
    val key: String? = null,
    val name: String? = null,
    val state: String? = null,
    val url: String? = null,
    val description: String? = null,
    val ref: String? = null,
    val createdDate: Long? = null,
    val updatedDate: Long? = null,
)

@Serializable
internal class DcVetoDto(val summaryMessage: String? = null, val detailedMessage: String? = null)

@Serializable
internal class DcMergeabilityDto(
    val canMerge: Boolean? = null,
    val conflicted: Boolean = false,
    val outcome: String? = null,
    val vetoes: List<DcVetoDto> = emptyList(),
)

@Serializable
internal class DcStrategyDto(val id: String? = null, val name: String? = null, val enabled: Boolean = false)

@Serializable
internal class DcMergeConfigDto(val defaultStrategy: DcStrategyDto? = null, val strategies: List<DcStrategyDto> = emptyList())

@Serializable
internal class DcPullRequestSettingsDto(val mergeConfig: DcMergeConfigDto? = null)

@Serializable
internal class DcBranchDto(val id: String? = null, val displayId: String? = null, val latestCommit: String? = null)

@Serializable
internal class DcApplicationPropertiesDto(val version: String? = null, val buildNumber: String? = null, val displayName: String? = null)

@Serializable
internal class DcErrorMessageDto(val context: String? = null, val message: String? = null, val exceptionName: String? = null, val vetoes: List<DcVetoDto> = emptyList())

@Serializable
internal class DcErrorsDto(val errors: List<DcErrorMessageDto> = emptyList())

/**
 * The text of a path as Bitbucket Data Center writes it: plain text, or a path object whose `toString` holds the
 * text and whose `components` hold its segments. Null when absent or empty.
 */
internal fun pathText(element: JsonElement?): String? {
    val text = when (element) {
        null -> null
        is JsonPrimitive -> element.takeIf { it.isString }?.contentOrNull
        is JsonObject -> (element["toString"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: (element["components"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.takeIf { it.isNotEmpty() }?.joinToString("/")
        else -> null
    }
    return text?.takeIf { it.isNotEmpty() }
}
