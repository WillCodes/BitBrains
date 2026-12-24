package org.willcodes.bitbrains.core.model

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * A signed-in Bitbucket account's stable key, assigned when the account is added and never reused.
 * Opaque and safe to log; it never contains the token.
 */
@Serializable
@JvmInline
internal value class AccountId(val value: String) {
    init {
        require(FORM.matches(value)) { "Account ids are 1 to 64 characters of [A-Za-z0-9._-]" }
    }

    override fun toString(): String = value

    private companion object {
        val FORM = Regex("""[A-Za-z0-9._-]{1,64}""")
    }
}

/**
 * A pull request as seen through one account. Sessions and drafts are keyed by both, so switching a project's
 * account never reuses another account's session or shows its drafts.
 */
@Serializable
internal data class ReviewKey(val account: AccountId, val pr: PrId) {
    val repo: RepoRef get() = pr.repo

    override fun toString(): String = "$account:$pr"
}

/** A git remote of a project that points at the Bitbucket repository [repository]. */
internal data class BitbucketRemote(val remoteName: String, val repository: RepoRef) {
    init {
        require(remoteName.isNotBlank()) { "A remote needs a name" }
    }
}

/**
 * The user a token belongs to and what the token may do.
 *
 * - [grantedScopes] is empty when Bitbucket did not say.
 * - [tokenExpiresAt] is null when Bitbucket does not report the token's expiry, which is the normal case.
 */
internal data class AuthenticatedUser(
    val user: User,
    val grantedScopes: Set<String>,
    val tokenExpiresAt: Instant? = null,
) {
    /** True when every scope in [scopes] was granted; false when Bitbucket did not report scopes. */
    fun hasScopes(scopes: Collection<String>): Boolean = grantedScopes.containsAll(scopes)
}

/** A workspace the current user belongs to. */
internal data class Workspace(val slug: String, val name: String, val uuid: String)

/** A new pull request from [sourceBranch] in [sourceRepo] (the target repository when null) into [destinationBranch]. */
internal data class NewPullRequest(
    val title: String,
    val sourceBranch: String,
    val destinationBranch: String,
    val description: String = "",
    val reviewerUuids: List<String> = emptyList(),
    val draft: Boolean = false,
    val closeSourceBranch: Boolean = false,
    val sourceRepo: RepoRef? = null,
) {
    init {
        require(title.isNotBlank()) { "A pull request needs a title" }
    }
}

/**
 * A repository to create in [workspace]; [projectKey] null uses the workspace's default project. [name] is the name
 * shown on Bitbucket (the slug when null); a blank [description] sends none.
 */
internal data class NewRepository(
    val workspace: String,
    val slug: String,
    val isPrivate: Boolean = true,
    val projectKey: String? = null,
    val name: String? = null,
    val description: String = "",
)
