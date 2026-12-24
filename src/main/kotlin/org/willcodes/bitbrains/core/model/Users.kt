package org.willcodes.bitbrains.core.model

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * A Bitbucket user as it appears on pull requests, comments and tasks.
 *
 * [uuid] (with braces, as Bitbucket writes it) identifies the user; [accountId] is the Atlassian account id
 * used to write mentions (`@{accountId}`). Bitbucket gives no email address.
 * [avatarUrl] points at a third-party host and must be fetched without credentials.
 */
@Serializable
internal data class User(
    val uuid: String,
    val displayName: String,
    val accountId: String? = null,
    val nickname: String? = null,
    val avatarUrl: String? = null,
) {
    init {
        require(uuid.isNotBlank()) { "User uuid is required" }
    }
}

internal enum class ParticipantRole { REVIEWER, PARTICIPANT }

/** A participant's review verdict. Approving and requesting changes exclude each other. */
internal enum class ReviewVerdict { NONE, APPROVED, CHANGES_REQUESTED }

/** A user's part in a pull request: reviewer or other participant, and their current verdict. */
internal data class Participant(
    val user: User,
    val role: ParticipantRole,
    val verdict: ReviewVerdict,
    val participatedOn: Instant? = null,
) {
    val approved: Boolean get() = verdict == ReviewVerdict.APPROVED
}
