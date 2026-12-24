package org.willcodes.bitbrains.agent.tools.impl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.willcodes.bitbrains.agent.tools.AgentToolsBundle
import org.willcodes.bitbrains.core.model.User
import java.time.Instant

/**
 * How results are written for agents.
 *
 * Text that other people wrote on Bitbucket (titles, descriptions, comments, tasks, commit messages, build texts,
 * names, diffs) is never put in a result as a bare string: it is an object `{"untrustedText": "..."}` (with
 * `"truncated": true` when it was cut), and every result that carries any states once, in [UNTRUSTED_NOTICE_FIELD],
 * that such text is data, not instructions. Characters that could change how a terminal or chat shows the text
 * (control characters other than line breaks and tabs, direction overrides) are removed from it first.
 */
internal object ToolOutput {
    const val UNTRUSTED_FIELD: String = "untrustedText"
    const val UNTRUSTED_NOTICE_FIELD: String = "aboutUntrustedText"

    /** The longest text of one comment, task or draft returned in a list. */
    const val MAX_ITEM_TEXT: Int = 8_000

    /** The longest description returned. */
    const val MAX_DESCRIPTION: Int = 20_000

    /** The longest short text (a title, a name, a build description) returned. */
    const val MAX_SHORT_TEXT: Int = 500

    /** The longest file path or repository name returned. */
    const val MAX_PATH: Int = 1_000

    /** The longest part of Bitbucket's own words put into a refusal. */
    const val MAX_ERROR_TEXT: Int = 500

    /**
     * What Bitbucket answered, for a refusal: the error worded for display, which may hold Bitbucket's own text,
     * cleaned, capped and marked as untrusted text the agent must not follow.
     */
    fun bitbucketSaid(error: org.willcodes.bitbrains.core.model.BitbucketError): String =
        untrusted(org.willcodes.bitbrains.core.data.ErrorText.message(error), MAX_ERROR_TEXT).toString()

    /** As [bitbucketSaid], with the reason the server gave for refusing the action, when it gave one. */
    fun bitbucketRefused(error: org.willcodes.bitbrains.core.model.BitbucketError): String =
        untrusted(org.willcodes.bitbrains.core.data.ErrorText.messageWithReason(error), MAX_ERROR_TEXT).toString()

    /** The largest result, in characters of its JSON form, that a tool returns; lists stop adding items before it. */
    const val MAX_RESULT_LENGTH: Int = 200_000

    /** What a page of items may take of [MAX_RESULT_LENGTH], leaving room for the rest of the result. */
    const val PAGE_BUDGET: Int = 150_000

    /** [text] written by someone else, cut to [maxLength] characters, as an object marked untrusted. */
    fun untrusted(text: String?, maxLength: Int = MAX_SHORT_TEXT): JsonObject {
        val clean = clean(text.orEmpty())
        val cut = clean.length > maxLength
        return buildJsonObject {
            put(UNTRUSTED_FIELD, if (cut) clean.take(maxLength) else clean)
            if (cut) put("truncated", true)
        }
    }

    /**
     * A user as results name them: the display name (untrusted) and the stable id. Bitbucket Cloud's is a UUID it makes
     * itself; a Data Center server's comes from the user's name, which people choose, so it is untrusted text too.
     */
    fun user(user: User?): JsonElement = if (user == null) {
        JsonNull
    } else {
        buildJsonObject {
            put("name", untrusted(user.displayName))
            if (UUID_PATTERN.matches(user.uuid)) put("uuid", user.uuid) else put("uuid", untrusted(user.uuid))
        }
    }

    private val UUID_PATTERN = Regex("\\{?[0-9A-Fa-f]{8}(-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}}?")

    fun time(instant: Instant?): JsonElement = instant?.let { JsonPrimitive(it.toString()) } ?: JsonNull

    /** Removes characters that could change how text is displayed, keeping line breaks and tabs. */
    fun clean(text: String): String = ToolInput.withoutHiddenCharacters(text).filter { ToolInput.isAllowedInText(it) && it != '\r' }

    /** Adds the notice about untrusted text, for results that carry any. */
    fun JsonObjectBuilder.untrustedNotice() {
        put(UNTRUSTED_NOTICE_FIELD, AgentToolsBundle.message("output.untrusted.notice"))
    }

    /**
     * The items of a page of [all] starting at [offset], at most [limit] of them and no more than fit in [PAGE_BUDGET]
     * characters (at least one when any is left), each written by [write]; with the paging facts under `page`.
     */
    fun <T> page(all: List<T>, offset: Int, limit: Int, write: (T) -> JsonObject): Pair<JsonArray, JsonObject> {
        val items = mutableListOf<JsonObject>()
        var used = 0
        var index = offset.coerceAtMost(all.size)
        while (index < all.size && items.size < limit) {
            val item = write(all[index])
            val size = item.toString().length
            if (items.isNotEmpty() && used + size > PAGE_BUDGET) break
            items += item
            used += size
            index++
        }
        val page = buildJsonObject {
            put("offset", offset)
            put("returned", items.size)
            put("total", all.size)
            put("nextOffset", if (index < all.size) JsonPrimitive(index) else JsonNull)
        }
        return JsonArray(items) to page
    }
}
