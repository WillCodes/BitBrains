package org.willcodes.bitbrains.ui.comment

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.User

/** How a comment, reply or task is sent: posted on Bitbucket at once, or kept as a local draft visible only here. */
internal enum class SubmitMode { POST, DRAFT }

/** What a write ended with. The texts of [Failed] are plain text, worded for display. */
internal sealed interface WriteOutcome {
    data object Done : WriteOutcome

    /** Nothing was written (or nothing more): [message] says why, [details] is the technical line, if any. */
    data class Failed(
        val message: String,
        val details: String? = null,
        /** The text from outside the item has now, when saving again replaces it: shown with [message], which says so. */
        val newer: String? = null,
    ) : WriteOutcome

    companion object {
        /** The failure for a data-layer [error], worded by [ErrorText]. */
        fun of(error: BitbucketError): Failed = Failed(ErrorText.message(error), ErrorText.details(error))
    }
}

/** What a comment editor is for. */
internal enum class EditorPurpose {
    /** A new comment: on the pull request, or on lines of a file. */
    NEW,

    /** A reply to a thread. */
    REPLY,

    /** A new text for a comment or draft already written. */
    EDIT,
}

/** Where a comment editor is in its work. */
internal sealed interface EditorStatus {
    /** The user is writing. */
    data object Editing : EditorStatus

    /** [text] is being sent ([mode] null for an edit that only saves); the editor takes no other submission meanwhile. */
    data class Sending(val text: String, val mode: SubmitMode?) : EditorStatus

    /** The latest submission, [asTask] or not, failed; the text is kept and [retry][CommentEditorViewModel.retry] sends it again. */
    data class Failed(val failure: WriteOutcome.Failed, val mode: SubmitMode?, val asTask: Boolean = false) : EditorStatus
}

/**
 * The state of one comment editor, without Swing: the markdown text, the ways it can be sent, sending and failure, the
 * preview and mention completion. A submission is taken only while nothing is being sent, so a comment is never sent
 * twice; on failure the text stays for another try. The editor closes once its text is written.
 */
internal interface CommentEditorViewModel : MentionSource {
    val purpose: EditorPurpose

    /** The markdown being written. */
    val text: MutableStateFlow<String>

    /**
     * The ways the text can be sent, from [SubmitChoices]: the first is the editor's main action and the other its
     * second one. Empty for an edit that only saves, which keeps what was edited as it is (a draft stays a draft).
     */
    val modes: List<SubmitMode>

    /** What is written, as the buttons name it. */
    val kind: WrittenKind get() = if (purpose == EditorPurpose.REPLY) WrittenKind.REPLY else WrittenKind.COMMENT

    val status: StateFlow<EditorStatus>

    /** Why nothing can be sent from this editor now (such as a closed pull request), or null. Plain text. */
    val blockedReason: StateFlow<String?>

    /** Why the text can be kept but not be posted now ([SubmitMode.POST]), such as another text than the one the user accepted of an agent's draft; or null. */
    val whyNotPost: StateFlow<String?> get() = MutableStateFlow(null)

    /** True while the text is not blank, nothing is being sent and nothing blocks sending. */
    val canSubmit: StateFlow<Boolean>

    /** Whether the rendered preview is shown instead of the text. */
    val preview: StateFlow<Boolean>

    fun setPreview(shown: Boolean)

    /** Names for mentions in the preview. */
    val mentions: MentionDirectory

    /** The people a mention starting with [prefix] may name, best matches first; from the people already loaded. */
    fun mentionCandidates(prefix: String): List<User>

    /** The text as it is sent: [text] with the mentions it shows by name written as Bitbucket needs them. */
    fun rawText(): String = text.value

    /**
     * Sends the text as [mode] (the default mode when null). Returns false, doing nothing, while
     * the text is blank, something is being sent, sending is blocked or the editor is closed.
     */
    fun submit(mode: SubmitMode? = null): Boolean

    /** Whether the text can be written as a task instead: for a new comment or reply where a task is a comment with a flag. */
    val offersTask: Boolean get() = false

    /**
     * Sends the text as a task instead of a comment, the editor's usual way: kept as a draft or added at once. Returns
     * false, doing nothing, when [offersTask] is false and whenever [submit] would.
     */
    fun submitAsTask(): Boolean = false

    /** Sends the text again the way the failed submission did; false when there is no failure to retry. */
    fun retry(): Boolean

    /**
     * Whether the editor offers to insert a code suggestion: only for a new comment on lines of the new side of a file,
     * where a suggestion replaces those lines.
     */
    val offersSuggestion: Boolean get() = false

    /**
     * A suggestion block ([Suggestions.block]) proposing the commented lines as they read now, for the user to change;
     * null when no suggestion is offered or the lines cannot be read.
     */
    fun suggestionBlock(): String? = null

    /** True when closing now would lose text the user wrote: it is not blank and differs from what the editor began with. */
    val wouldLoseText: Boolean

    /** Closes the editor without sending, asking nothing; nothing while sending. */
    fun close()

    /** True once the editor is closed, by [close] or because its text was written. */
    val closed: StateFlow<Boolean>

    /**
     * The view that should take the keyboard focus: the [requestFocus] opener whose request no view has taken yet, or
     * null. The same editor may be shown in several views; only the opener's takes the focus.
     */
    val focusRequest: StateFlow<Any?>

    /** Asks the view of [opener] (the code that opened or showed the editor) to take the keyboard focus. */
    fun requestFocus(opener: Any)

    /** Takes the pending focus request when it is [opener]'s; true when that view should take the focus now. */
    fun takeFocusRequest(opener: Any): Boolean
}

/**
 * An `@` mention being typed: the `@` is at [start] of the text and [prefix] (letters, digits, `.`, `_` and `-`) follows
 * it up to the caret.
 */
internal data class MentionQuery(val start: Int, val prefix: String)

/** How a server writes a mention in a comment's text. */
internal enum class MentionSyntax {
    /** `@{account id}`, which means nothing to a reader, so editors show the person's name in its place. */
    ACCOUNT_ID,

    /** `@user.name`, in quotation marks when the name has other characters than letters, digits, `.`, `_` and `-`. */
    USER_NAME;

    companion object {
        /** The syntax of a server with [capabilities]. */
        fun of(capabilities: ServerCapabilities): MentionSyntax = if (capabilities.mentionsByUserName) USER_NAME else ACCOUNT_ID
    }
}

/** Finding, matching and writing `@` mentions in a comment's markdown. Pure functions. */
internal object MentionCompletion {
    /** Most people offered at once. */
    const val MAX_CANDIDATES: Int = 8

    private const val MAX_PREFIX = 64

    private fun isMentionChar(c: Char): Boolean = c.isLetterOrDigit() || c == '.' || c == '_' || c == '-'

    /**
     * The mention typed just before [caret] in [text], or null: an `@` at the start of the text or after a space or
     * punctuation other than a mention character (so an e-mail address is not one), followed only by mention characters.
     */
    fun query(text: String, caret: Int): MentionQuery? {
        if (caret < 1 || caret > text.length) return null
        var index = caret
        while (index > 0 && isMentionChar(text[index - 1]) && caret - index <= MAX_PREFIX) index--
        val at = index - 1
        if (at < 0 || text[at] != '@' || caret - index > MAX_PREFIX) return null
        if (at > 0) {
            val before = text[at - 1]
            if (isMentionChar(before) || before == '@' || before == '`') return null
        }
        return MentionQuery(at, text.substring(index, caret))
    }

    /**
     * The people among [people] a mention starting with [prefix] names, each once: those whose display name, a word of
     * it, or nickname starts with it (ignoring case), names starting with it first, then alphabetical; at most
     * [MAX_CANDIDATES]. Everyone (alphabetical) for an empty prefix.
     */
    fun candidates(prefix: String, people: List<User>): List<User> {
        val wanted = prefix.lowercase()
        val unique = people.distinctBy { it.uuid.trim('{', '}').lowercase() }.filter { it.displayName.isNotBlank() }
        val ranked = unique.mapNotNull { user ->
            val name = user.displayName.lowercase()
            val nickname = user.nickname?.lowercase().orEmpty()
            val rank = when {
                wanted.isEmpty() -> 1
                name.startsWith(wanted) || nickname.startsWith(wanted) -> 0
                name.split(' ', '-', '.', '_').any { it.startsWith(wanted) } -> 1
                else -> return@mapNotNull null
            }
            rank to user
        }
        return ranked.sortedWith(compareBy<Pair<Int, User>>({ it.first }, { it.second.displayName.lowercase() })).map { it.second }.take(MAX_CANDIDATES)
    }

    /** How [user] is mentioned in markdown under [syntax]. */
    fun markup(user: User, syntax: MentionSyntax): String = when (syntax) {
        MentionSyntax.ACCOUNT_ID -> markup(user)
        MentionSyntax.USER_NAME -> {
            val name = user.accountId?.takeIf { it.isNotBlank() } ?: user.nickname?.takeIf { it.isNotBlank() } ?: user.uuid
            if (name.all(::isMentionChar)) "@$name" else "@\"$name\""
        }
    }

    /** How [user] is mentioned in markdown: `@{account id}`, or `@{uuid}` when Bitbucket gave no account id. */
    fun markup(user: User): String = "@{" + (user.accountId?.takeIf { it.isNotBlank() } ?: user.uuid.trim().let { if (it.startsWith("{")) it.trim('{', '}') else it }) + "}"

    /**
     * [text] with the mention [query] (typed up to [caret]) replaced by [user]'s mention and a space, and the caret
     * after it.
     */
    fun insert(text: String, query: MentionQuery, caret: Int, user: User): Pair<String, Int> {
        val inserted = markup(user) + " "
        val end = caret.coerceIn(query.start, text.length)
        val result = text.substring(0, query.start) + inserted + text.substring(end)
        return result to query.start + inserted.length
    }
}
