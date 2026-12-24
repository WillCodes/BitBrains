package org.willcodes.bitbrains.core.data

import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.api.BitbucketErrorText
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.plainText

/**
 * User-facing text for any [BitbucketError] a data-layer call returns, for screens and agent tools.
 *
 * Both [message] and [details] return plain text, not HTML: callers must show it as text (escaped, or in a
 * component that does not render markup) and never treat it as HTML. Any part that comes from Bitbucket is reduced
 * by [plainText] (no `<`, `>`, `&`, quotes or control characters, bounded length).
 *
 * - A merge whose outcome is unknown (`Unexpected` with [MERGE_OUTCOME_UNKNOWN_STATUS]) says the merge may still
 *   complete; one the server accepted without merging yet ([isAcceptedMerge]) says that.
 * - `Rejected` with field errors shows the field texts: the data layer's own refusals
 *   ([BitbucketError.Rejected.isLocalRefusal]) are worded from this component's bundle; other field texts are
 *   Bitbucket's, reduced to plain text.
 * - `Unauthorized` is worded to be true whether Bitbucket refused the token or the token could not be read.
 * - Every other error has the REST client's wording. Bitbucket's own [BitbucketError.serverMessage] is never
 *   part of [message]; [messageWithReason] adds it.
 */
internal object ErrorText {
    /** A sentence (or a few) saying what went wrong and what the user can do about it. Plain text, never HTML. */
    @Nls
    fun message(error: BitbucketError): String = when {
        error is BitbucketError.Unexpected && error.status == MERGE_OUTCOME_UNKNOWN_STATUS -> CoreDataBundle.message("merge.outcome.unknown")
        error.isAcceptedMerge -> CoreDataBundle.message("merge.accepted")
        error is BitbucketError.Rejected && error.isLocalRefusal -> CoreDataBundle.message("error.rejected.fields", error.fieldErrors.values.joinToString(" ") { it.trim() })
        error is BitbucketError.Rejected && fieldText(error).isNotEmpty() -> CoreDataBundle.message("error.rejected.fields", fieldText(error))
        else -> BitbucketErrorText.message(error)
    }

    /**
     * [message], and for a refusal (not allowed, or not in this state) also the reason the server gave, reduced to one
     * bounded line of plain text: only the server knows why it refuses a token or an action.
     */
    @Nls
    fun messageWithReason(error: BitbucketError): String {
        val message = message(error)
        val reason = if (error is BitbucketError.Forbidden || error is BitbucketError.Rejected) plainText(error.serverMessage) else ""
        return if (reason.isEmpty() || reason in message) message else CoreDataBundle.message("error.with.reason", message, reason)
    }

    /**
     * A short technical line for an error's details section, tagged with the component that reported it: the
     * data layer for its own refusals and an unknown merge outcome, the REST client for everything else. Plain text.
     */
    fun details(error: BitbucketError): String = when {
        error is BitbucketError.Unexpected && error.status == MERGE_OUTCOME_UNKNOWN_STATUS -> "$DATA_TAG " + CoreDataBundle.message("details.merge.unknown")
        error.isAcceptedMerge -> "$DATA_TAG " + CoreDataBundle.message("details.merge.accepted")
        error is BitbucketError.Rejected && error.isLocalRefusal -> "$DATA_TAG " + CoreDataBundle.message("details.rejected.before", error.fieldErrors.keys.sorted().joinToString(", "))
        else -> plainText(BitbucketErrorText.details(error))
    }

    /** Bitbucket's field texts of [error], reduced to one bounded line of plain text. */
    private fun fieldText(error: BitbucketError.Rejected): String =
        plainText(error.fieldErrors.values.map { plainText(it) }.filter { it.isNotEmpty() }.joinToString(" "))

    private const val DATA_TAG = "[bitbrains.data]"
}
