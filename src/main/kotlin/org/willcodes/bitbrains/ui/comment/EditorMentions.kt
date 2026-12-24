package org.willcodes.bitbrains.ui.comment

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.RepositoryService
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.User
import java.util.concurrent.ConcurrentHashMap

/** What an editor's `@` completion offers and writes. */
internal interface MentionSource {
    /** Everyone a mention may name now, each once, for a list that narrows as the user types. */
    fun mentionPeople(): List<User> = emptyList()

    /**
     * What completing a mention of [user] writes into [text]: `@Name`, shown by name and written as Bitbucket needs it
     * when sent, or the mention as Bitbucket needs it when a name could not be read back without doubt.
     */
    fun mentionInsertion(user: User, text: String): String = MentionCompletion.markup(user)

    /** Whether the server is asked for people as a mention is typed ([findPeople]), rather than all being read ahead. */
    val searchesPeople: Boolean get() = false

    /**
     * Asks the server for people whose name contains [typed], and adds them to those mentions are completed from. True
     * when someone not known before was found; false when no one was, or the search failed.
     */
    suspend fun findPeople(typed: String): Boolean = false
}

/**
 * The mentions of one open editor: completed from [people] (already loaded, read on each completion) and those read or
 * found meanwhile, written by name where that can be undone, and written back by [rawText]. [initialNames] are the
 * mentions the editor's first text shows by name ([MentionNames.hide]); [search] asks the server for people by name,
 * where mentions are completed that way.
 */
internal class EditorMentions(
    private val syntax: MentionSyntax = MentionSyntax.ACCOUNT_ID,
    initialNames: Map<String, String> = emptyMap(),
    private val search: (suspend (typed: String) -> List<User>)? = null,
    private val people: () -> List<User> = { emptyList() },
) : MentionSource {
    /** Mentions the text shows by name: `@Name` to the mention as Bitbucket needs it. Changed on the UI thread. */
    private val names = ConcurrentHashMap(initialNames)

    private val added = MutableStateFlow<List<User>>(emptyList())

    /** Adds [users] to those mentions are completed from. */
    fun add(users: List<User>) = added.update { (it + users).distinctBy(User::uuid) }

    /** Takes over what [other]'s text shows by name, for an editor its text moves to. */
    fun takeNamesOf(other: EditorMentions) = names.putAll(other.names)

    fun everyone(): List<User> = people() + added.value

    override fun mentionPeople(): List<User> =
        everyone().filter { it.displayName.isNotBlank() }.distinctBy { it.uuid.trim('{', '}').lowercase() }.sortedBy { it.displayName.lowercase() }

    override val searchesPeople: Boolean get() = search != null

    override suspend fun findPeople(typed: String): Boolean {
        val found = search?.invoke(typed).orEmpty()
        val known = everyone().mapTo(HashSet()) { it.uuid }
        val new = found.filter { it.uuid !in known }
        if (new.isNotEmpty()) add(new)
        return new.isNotEmpty()
    }

    // A user name can be read as it is, so it is written as it will be sent.
    override fun mentionInsertion(user: User, text: String): String =
        if (syntax == MentionSyntax.USER_NAME) MentionCompletion.markup(user, syntax) else MentionNames.insertion(user, everyone(), text, names)

    /** [text] as it is sent: the mentions it shows by name written as Bitbucket needs them. */
    fun rawText(text: String): String = MentionNames.restore(text, names)
}

/**
 * The people mentions in what is written on the pull request [key] are completed from and named by, read from
 * [session], the session its views show now. [members] are the members of its workspace; [findUsers] asks the server
 * for people by name, where its users are searched rather than all read.
 */
internal class WritingPeople(
    private val key: ReviewKey,
    private val session: () -> PullRequestSession,
    private val members: MemberCache? = null,
    private val findUsers: suspend (typed: String) -> List<User> = { typed -> usersFound(key, typed) },
) {
    val syntax: MentionSyntax get() = MentionSyntax.of(session().capabilities)

    /** The pull request's people, the comments' authors and the user, each once. */
    fun known(): List<User> {
        val shown = session()
        val fromPr = shown.details.value.lastValue?.let { listOf(it.author) + it.reviewers + it.participants.map { p -> p.user } }.orEmpty()
        val authors = shown.comments.value.lastValue.orEmpty().mapNotNull { (it as? ReviewComment.Published)?.comment?.author }
        return (fromPr + authors + listOfNotNull(shown.currentUser.value)).distinctBy(::personKey)
    }

    private fun cache(): MemberCache? = members ?: ApplicationManager.getApplication()?.let { WorkspaceMembers.getInstance().cache }

    /** [raw] with its mentions shown by name, for an editor of it. */
    fun hide(raw: String): MentionNames.Shown {
        if (syntax == MentionSyntax.USER_NAME) return MentionNames.Shown(raw, emptyMap())
        return MentionNames.hide(raw, (known() + cache()?.cached(key.account, key.pr.repo.workspace).orEmpty()).distinctBy(::personKey))
    }

    /** The mentions of a new editor whose first text shows [names]. */
    fun mentions(names: Map<String, String> = emptyMap()): EditorMentions =
        EditorMentions(syntax, names, findUsers.takeIf { syntax == MentionSyntax.USER_NAME }, ::known)

    /** More people mentions are completed from, asked of the server. */
    suspend fun more(): List<User> =
        if (syntax == MentionSyntax.USER_NAME) findUsers("") else cache()?.members(key.account, key.pr.repo.workspace).orEmpty()

    private companion object {
        /** Most people asked for at once. */
        const val MAX_FOUND = 100

        fun personKey(user: User): String = user.uuid.trim().trim('{', '}').lowercase()

        /** The users of the server of [key]'s account whose name contains [typed]; none where they cannot be read. */
        suspend fun usersFound(key: ReviewKey, typed: String): List<User> {
            val services = ApplicationManager.getApplication() ?: return emptyList()
            val result = services.service<RepositoryService>().findUsers(key.account, key.pr.repo, typed, MAX_FOUND)
            return (result as? BitbucketResult.Success)?.value.orEmpty()
        }
    }
}
