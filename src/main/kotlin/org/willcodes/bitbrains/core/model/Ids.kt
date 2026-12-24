package org.willcodes.bitbrains.core.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.util.UUID

/**
 * A Bitbucket repository: workspace and repository slug, both lower case.
 *
 * On Bitbucket Cloud the workspace is the workspace slug; on Bitbucket Data Center it is the project key in lower
 * case, which for a personal project is the owner's name after a `~` (`~sample.user`). Only the workspace may start
 * with `~`.
 *
 * Bitbucket treats slugs case-insensitively, so the canonical form is lower case; use [of] or [parse]
 * for text from remotes, URLs or users. The constructor rejects anything not already canonical.
 */
@Serializable
internal data class RepoRef(val workspace: String, val slug: String) {
    init {
        require(isValidWorkspace(workspace)) { "Invalid workspace" }
        require(isValidSegment(slug)) { "Invalid repository slug" }
    }

    /** True when the workspace is a personal project (`~name`). */
    val isPersonal: Boolean get() = workspace.startsWith(PERSONAL_PREFIX)

    /** `workspace/slug`, as Bitbucket writes `full_name`. */
    val fullName: String get() = "$workspace/$slug"

    override fun toString(): String = fullName

    companion object {
        private val SEGMENT = Regex("""[a-z0-9_][a-z0-9._-]{0,127}""")

        /** True when [text] is a canonical (lower-case) workspace or repository slug, excluding `.` and `..`. */
        internal fun isValidSegment(text: String): Boolean = SEGMENT.matches(text) && text != "." && text != ".."

        private const val PERSONAL_PREFIX = "~"

        /** True when [text] is a valid segment, or `~` followed by one (a personal project). */
        internal fun isValidWorkspace(text: String): Boolean =
            isValidSegment(text) || (text.startsWith(PERSONAL_PREFIX) && isValidSegment(text.removePrefix(PERSONAL_PREFIX)))

        /** Builds a reference from any-case input; returns null when either part is not valid. */
        fun of(workspace: String, slug: String): RepoRef? {
            val ws = workspace.trim().lowercase()
            val repo = slug.trim().lowercase()
            return if (isValidWorkspace(ws) && isValidSegment(repo)) RepoRef(ws, repo) else null
        }

        /** Parses `workspace/slug`; returns null when the text is not exactly that. */
        fun parse(fullName: String): RepoRef? {
            val parts = fullName.split('/')
            return if (parts.size == 2) of(parts[0], parts[1]) else null
        }
    }
}

/** A pull request: its target repository and its number there. */
@Serializable
internal data class PrId(val repo: RepoRef, val number: Long) {
    init {
        require(number > 0) { "Pull request numbers start at 1" }
    }

    override fun toString(): String = "${repo.fullName}#$number"
}

/** Identity of a local draft, a random UUID in canonical lower-case form. */
@Serializable
@JvmInline
internal value class DraftId(val value: String) {
    init {
        require(UUID_FORM.matches(value)) { "Draft ids are lower-case UUIDs" }
    }

    override fun toString(): String = value

    companion object {
        private val UUID_FORM = Regex("""[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}""")

        /** Creates a new random draft id. */
        fun random(): DraftId = DraftId(UUID.randomUUID().toString())

        /** Parses a draft id; returns null when the text is not a lower-case UUID. */
        fun parse(text: String): DraftId? = if (UUID_FORM.matches(text)) DraftId(text) else null
    }
}

/**
 * A stable plugin-level identity for a pull request, comment, task or draft, used in links and tool results.
 *
 * Ids round-trip through [asString] / [parse]; the string uses only `[a-z0-9._/~-]` (`~` only to start a personal
 * project's workspace), so it can go into a URL path or query unescaped:
 * - pull request: `workspace/slug/pr/12`
 * - comment: `workspace/slug/pr/12/comment/925562177`
 * - task: `workspace/slug/pr/12/task/78232433`
 * - draft: `workspace/slug/pr/12/draft/<uuid>`
 *
 * A draft keeps its [Draft] id for life. When it is published the draft store records the remote
 * comment or task it became, so a [Draft] id handed out earlier still resolves, to the published item.
 */
@Serializable(with = EntityIdSerializer::class)
internal sealed interface EntityId {
    val pr: PrId

    /** The id's string form, accepted by [parse]. */
    fun asString(): String

    data class PullRequest(override val pr: PrId) : EntityId {
        override fun asString(): String = "${pr.repo.fullName}/pr/${pr.number}"
    }

    data class Comment(override val pr: PrId, val commentId: Long) : EntityId {
        init { require(commentId > 0) { "Comment ids are positive" } }

        override fun asString(): String = "${PullRequest(pr).asString()}/comment/$commentId"
    }

    data class Task(override val pr: PrId, val taskId: Long) : EntityId {
        init { require(taskId > 0) { "Task ids are positive" } }

        override fun asString(): String = "${PullRequest(pr).asString()}/task/$taskId"
    }

    data class Draft(override val pr: PrId, val draftId: DraftId) : EntityId {
        override fun asString(): String = "${PullRequest(pr).asString()}/draft/${draftId.value}"
    }

    companion object {
        private val NUMBER = Regex("""[1-9][0-9]{0,18}""")

        /** Parses the string form; returns null for anything that is not exactly a valid id. */
        fun parse(text: String): EntityId? {
            val parts = text.split('/')
            if (parts.size != 4 && parts.size != 6) return null
            if (parts[2] != "pr" || !NUMBER.matches(parts[3])) return null
            val repo = parts[0].takeIf(RepoRef::isValidWorkspace)?.let { ws ->
                parts[1].takeIf(RepoRef::isValidSegment)?.let { RepoRef(ws, it) }
            } ?: return null
            val pr = PrId(repo, parts[3].toLongOrNull() ?: return null)
            if (parts.size == 4) return PullRequest(pr)
            val value = parts[5]
            return when (parts[4]) {
                "comment" -> value.takeIf(NUMBER::matches)?.toLongOrNull()?.let { Comment(pr, it) }
                "task" -> value.takeIf(NUMBER::matches)?.toLongOrNull()?.let { Task(pr, it) }
                "draft" -> DraftId.parse(value)?.let { Draft(pr, it) }
                else -> null
            }
        }
    }
}

/** Writes an [EntityId] as its string form. */
internal object EntityIdSerializer : KSerializer<EntityId> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("org.willcodes.bitbrains.EntityId", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: EntityId) = encoder.encodeString(value.asString())

    override fun deserialize(decoder: Decoder): EntityId {
        val text = decoder.decodeString()
        return EntityId.parse(text) ?: throw SerializationException("Not an entity id")
    }
}
