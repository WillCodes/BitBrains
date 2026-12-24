package org.willcodes.bitbrains.core.account

import org.jetbrains.annotations.Nls

/** The token scopes the plugin asks for. A token without every [REQUIRED] scope cannot be used to sign in. */
internal object BitbucketScopes {
    const val READ_REPOSITORY: String = "read:repository:bitbucket"
    const val READ_PULL_REQUEST: String = "read:pullrequest:bitbucket"
    const val WRITE_PULL_REQUEST: String = "write:pullrequest:bitbucket"
    const val READ_USER: String = "read:user:bitbucket"

    /** Scopes without which the plugin cannot work, in the order the sign-in dialog lists them. */
    val REQUIRED: List<String> = listOf(READ_REPOSITORY, READ_PULL_REQUEST, WRITE_PULL_REQUEST, READ_USER)
}

/**
 * A scope a token may lack: the account still signs in, and the feature that needs the scope is turned off
 * with [unavailableMessage] as the explanation.
 */
internal enum class OptionalScope(val scope: String, private val featureKey: String, private val purposeKey: String, private val missingKey: String) {
    /** Reading a workspace's members, and the workspaces a project can be shared in. */
    MENTIONS("read:workspace:bitbucket", "scope.feature.mentions", "scope.purpose.mentions", "scope.missing.explanation"),

    /** Creating a repository, which Bitbucket allows only with its broadest repository scope. */
    SHARE_PROJECT("admin:repository:bitbucket", "scope.feature.share.project", "scope.purpose.share.project", "scope.missing.explanation.broad"),
    ;

    /** The feature this scope unlocks, as the settings name it. */
    @Nls
    fun featureName(): String = CoreAccountBundle.message(featureKey)

    /**
     * What the plugin uses this scope for, as the sign-in dialog says after the scope's name. Choosing a workspace is
     * part of sharing a project, so it is said only when [offersSharing].
     */
    @Nls
    fun purpose(offersSharing: Boolean): String =
        CoreAccountBundle.message(if (this == MENTIONS && !offersSharing) "scope.purpose.mentions.without.sharing" else purposeKey)

    /** Why the feature is off for an account whose token lacks this scope, and what to do about it. */
    @Nls
    fun unavailableMessage(): String = CoreAccountBundle.message(missingKey, featureName(), scope)

    companion object {
        /** The optional scope named [scope], or null when it is not one. */
        fun of(scope: String): OptionalScope? = entries.firstOrNull { it.scope == scope }
    }
}

/** True when Bitbucket reported that this account's token was granted [scope]; false when it was not, or when Bitbucket did not report scopes. */
internal fun BitbucketAccount.hasScope(scope: String): Boolean = scope in grantedScopes

/**
 * True unless Bitbucket reported this account's scopes and [feature]'s scope is not among them. When scopes were
 * not reported the feature is tried, and Bitbucket's answer decides.
 */
internal fun BitbucketAccount.canUse(feature: OptionalScope): Boolean = grantedScopes.isEmpty() || hasScope(feature.scope)

/** The optional scopes this account's token is known to lack; empty when Bitbucket did not report scopes. */
internal fun BitbucketAccount.missingOptionalScopes(): List<OptionalScope> = OptionalScope.entries.filterNot { canUse(it) }
