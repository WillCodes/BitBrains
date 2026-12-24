package org.willcodes.bitbrains.core.model

import kotlinx.serialization.Serializable

/**
 * How a pull request is merged. [apiValue] is Bitbucket Cloud's name for the strategy and [serverId] Bitbucket Data
 * Center's id for it; both servers name a strategy by a fixed id, so the meaning lives here and each client sends
 * its own server's id.
 *
 * [FAST_FORWARD_OR_MERGE] exists only on Data Center; Bitbucket Cloud never reports it and its client refuses it
 * without a request.
 */
@Serializable
internal enum class MergeStrategy(val apiValue: String, val serverId: String) {
    MERGE_COMMIT("merge_commit", "no-ff"),
    SQUASH("squash", "squash"),
    FAST_FORWARD("fast_forward", "ff-only"),
    SQUASH_FAST_FORWARD("squash_fast_forward", "squash-ff-only"),
    REBASE_FAST_FORWARD("rebase_fast_forward", "rebase-ff-only"),
    REBASE_MERGE("rebase_merge", "rebase-no-ff"),

    /** Fast forward when the destination has not moved on, otherwise a merge commit. */
    FAST_FORWARD_OR_MERGE("fast_forward_or_merge", "ff"),
    ;

    /** True when Bitbucket Cloud offers this strategy. */
    val onCloud: Boolean get() = this != FAST_FORWARD_OR_MERGE

    companion object {
        /** The strategies Bitbucket Cloud offers, in this order. */
        val CLOUD: List<MergeStrategy> = entries.filter { it.onCloud }

        /** The Cloud strategy with this Bitbucket Cloud name, or null for one this plugin does not know. */
        fun fromApiValue(value: String): MergeStrategy? = CLOUD.firstOrNull { it.apiValue == value }

        /** The strategy with this Bitbucket Data Center id, or null for one this plugin does not know. */
        fun fromServerId(id: String): MergeStrategy? = entries.firstOrNull { it.serverId == id }
    }
}

internal enum class MergeCheckKind(val apiType: String) {
    PULL_REQUEST_STATE("pullrequest_state_check"),
    USER_PERMISSION("current_user_permission_check"),
    GIT_MERGEABILITY("git_mergeability_check"),
    OTHER(""),
    ;

    companion object {
        /** The check kind with this Bitbucket `type`, or [OTHER] for one this plugin does not know. */
        fun fromApiType(type: String): MergeCheckKind = entries.firstOrNull { it.apiType == type && it != OTHER } ?: OTHER
    }
}

/** How a merge check stands. */
internal enum class MergeCheckStatus {
    PASSED,
    FAILED,

    /** Still being checked. */
    PENDING,

    /** The server left it out. */
    SKIPPED,

    /** The server could not check it, or gave a status this plugin does not know. */
    UNKNOWN,
    ;

    /** True once the check passed or failed. */
    val decided: Boolean get() = this == PASSED || this == FAILED

    companion object {
        /** The status with Bitbucket Cloud's name [value], or [UNKNOWN]. */
        fun fromApiValue(value: String?): MergeCheckStatus = entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: UNKNOWN
    }
}

/** What a merge check set up for a repository is about. */
internal enum class MergeRuleTopic(private vararg val apiKinds: String) {
    APPROVALS("minimum_approvals", "require_approvals_to_merge"),
    DEFAULT_REVIEWER_APPROVALS("minimum_default_reviewer_approvals", "default_reviewer_approvals", "require_default_reviewer_approvals_to_merge"),
    REVIEW_GROUP_APPROVALS("minimum_review_group_approvals", "review_group_approvals", "require_review_group_approvals_to_merge"),
    BUILDS("minimum_successful_builds", "require_passing_builds_to_merge"),
    TASKS("resolved_tasks", "require_tasks_to_be_completed"),
    COMMENTS("resolved_comments", "all_comments_resolved", "require_all_comments_resolved"),
    CHANGE_REQUESTS("no_changes_requested", "require_no_changes_requested"),
    COMMITS_BEHIND("maximum_commits_behind", "require_commits_behind"),

    /** A check an installed app adds. */
    CUSTOM,

    /** An app's check that only runs as part of the merge and has not started. */
    CUSTOM_ON_MERGE,

    MERGE_QUEUE,

    /** One this plugin does not know. */
    OTHER,
    ;

    companion object {
        /** The topic of a standard check with Bitbucket's `kind` [kind], or [OTHER]. */
        fun fromApiKind(kind: String?): MergeRuleTopic = entries.firstOrNull { kind != null && kind in it.apiKinds } ?: OTHER
    }
}

/**
 * The detail of a merge check set up for a repository: its [topic], how many it asks for ([needed]) and how many there
 * are ([observed]), where the server says, and the server's own [name] and [message] for it (outside text). For a
 * topic this plugin does not know, [apiKind] is what the server calls it.
 */
internal data class MergeRule(
    val topic: MergeRuleTopic,
    val needed: Int? = null,
    val observed: Int? = null,
    val name: String? = null,
    val message: String? = null,
    val apiKind: String? = null,
)

/**
 * One pre-merge condition from Bitbucket's mergeability checks.
 * [blocking] failed checks prevent a merge; [state] and [reason] carry the check's detail (for example `DRAFT`, `conflicts`).
 * [status] tells a check that failed from one not decided, neither of which [passed]; [rule] is what the repository
 * set up, for checks that are its own.
 */
internal data class MergeCheck(
    val kind: MergeCheckKind,
    val apiType: String,
    val passed: Boolean,
    val required: Boolean,
    val blocking: Boolean,
    val state: String? = null,
    val reason: String? = null,
    val status: MergeCheckStatus = if (passed) MergeCheckStatus.PASSED else MergeCheckStatus.FAILED,
    val rule: MergeRule? = null,
) {
    /** True for a check that only starts with the merge itself: waiting for it before merging would be waiting forever. */
    val runsWithMerge: Boolean get() = rule?.topic == MergeRuleTopic.CUSTOM_ON_MERGE
}

/** The [MergeCheck.apiType] of the check that fails when the server refuses the merge without saying why. */
internal const val UNEXPLAINED_REFUSAL_CHECK: String = "merge_not_allowed_check"

/** A file that conflicts between source and destination. */
internal data class MergeConflict(val path: String, val scenario: String, val message: String? = null)
