package org.willcodes.bitbrains.core.api

import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.RefusedAction
import org.willcodes.bitbrains.core.model.UnexpectedAnswer
import org.willcodes.bitbrains.core.model.plainText

/**
 * User-facing text for a [BitbucketError], from this component's bundle. Bitbucket's own message is never part of
 * [message]; callers that want to show it can add [BitbucketError.serverMessage] as untrusted detail. What an answer names
 * and a text repeats, such as the scopes a token lacks, is reduced to plain text first ([plainText]).
 */
internal object BitbucketErrorText {
    /** A sentence saying what went wrong and what the user can do about it. */
    @Nls
    fun message(error: BitbucketError): String = when (error) {
        is BitbucketError.Unauthorized -> CoreApiBundle.message("error.unauthorized")
        is BitbucketError.Forbidden -> {
            val scopes = plainText(error.requiredScopes.map { plainText(it) }.filter { it.isNotEmpty() }.joinToString(", "), MAX_SCOPES_LENGTH)
            if (scopes.isEmpty()) when (error.action) {
                null -> CoreApiBundle.message("error.forbidden")
                RefusedAction.MERGE -> CoreApiBundle.message("error.forbidden.merge")
                RefusedAction.CHANGE_COMMENT -> CoreApiBundle.message("error.forbidden.change.comment")
            }
            else CoreApiBundle.message("error.forbidden.scopes", scopes)
        }
        is BitbucketError.NotFound ->
            if (error.possiblyUnauthenticated) CoreApiBundle.message("error.not.found.maybe.unauthenticated")
            else CoreApiBundle.message("error.not.found")
        is BitbucketError.RateLimited -> error.retryAfter?.inWholeSeconds?.takeIf { it > 0 }
            ?.let { CoreApiBundle.message("error.rate.limited.wait", it) }
            ?: CoreApiBundle.message("error.rate.limited")
        is BitbucketError.Conflict -> CoreApiBundle.message("error.conflict")
        is BitbucketError.Rejected -> CoreApiBundle.message("error.rejected")
        is BitbucketError.Network -> CoreApiBundle.message("error.network")
        is BitbucketError.Server -> CoreApiBundle.message("error.server", error.status)
        is BitbucketError.Unexpected -> when (error.answer) {
            null -> CoreApiBundle.message("error.unexpected")
            UnexpectedAnswer.NOT_A_DIFF -> CoreApiBundle.message("error.unexpected.not.a.diff")
            UnexpectedAnswer.WEB_PAGE -> CoreApiBundle.message("error.unexpected.web.page")
            UnexpectedAnswer.REDIRECTED -> CoreApiBundle.message("error.unexpected.redirected")
        }
    }

    /** A short technical line for an error's details section, tagged with the component that reported it. */
    fun details(error: BitbucketError): String {
        val status = when (error) {
            is BitbucketError.Server -> " ${error.status}"
            is BitbucketError.Unexpected -> error.status?.let { " $it" }.orEmpty()
            is BitbucketError.Network -> plainText(error.description).let { if (it.isEmpty()) "" else ": $it" }
            else -> ""
        }
        return "[bitbrains.api] ${error::class.simpleName}$status"
    }

    /** The most of the scopes named in a message. */
    private const val MAX_SCOPES_LENGTH = 500
}
