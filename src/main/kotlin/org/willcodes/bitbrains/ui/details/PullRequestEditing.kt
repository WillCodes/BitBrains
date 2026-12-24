package org.willcodes.bitbrains.ui.details

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.data.BoundedList
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.actions.PullRequestPermissions

/** The title, description and reviewers being edited. */
internal data class EditForm(val title: String, val description: String, val reviewers: List<User>) {
    companion object {
        fun of(pr: PullRequest): EditForm = EditForm(pr.title, pr.description, pr.reviewers)
    }
}

/** Where editing a pull request's details stands. */
internal sealed interface EditState {
    data object Idle : EditState

    /**
     * Editing [form], begun from [base]. [saving] while the change is sent; [error] says why the last save failed
     * (plain text). [newer] is a version changed elsewhere since [base]: the user's text is kept, and they choose to
     * save over it or take it.
     */
    data class Editing(
        val form: EditForm,
        val base: PullRequest,
        val saving: Boolean = false,
        @Nls val error: String? = null,
        val newer: PullRequest? = null,
    ) : EditState
}

/**
 * Editing a pull request's title, description and reviewers in the details view, without Swing. Editing is offered
 * to the author and to those Bitbucket lets change the pull request (see [PullRequestPermissions.canEdit]).
 *
 * Saving reads the pull request again first: when its title, description or reviewers changed elsewhere since editing
 * began, nothing is sent, the user's text is kept and the newer version shown; they may then save over it or take
 * it. Only what changed is sent, the details first and then the reviewers. A refusal is shown as plain text.
 *
 * [members] lists the workspace's members for the reviewer chooser; they are read once per editing session. Where the
 * server is asked for people by name instead, [find] does so and [members] is not used. [me] is the signed-in user.
 */
internal class PullRequestEditor(
    private val scope: CoroutineScope,
    private val session: PullRequestSession,
    private val members: suspend () -> BitbucketResult<BoundedList<User>>,
    private val me: () -> User?,
    private val find: (suspend (query: String) -> BitbucketResult<List<User>>)? = null,
) {
    /** True where each search for a reviewer asks the server, so it waits for typing to pause. */
    val asksServer: Boolean get() = find != null

    /** Whether the next search sends a request, so typing should pause first: always on such a server, else until the members are read. */
    val nextSearchReads: Boolean get() = asksServer || memberList == null

    /** The members read in this editing session, or null before they are read. */
    @Volatile
    private var memberList: BitbucketResult<BoundedList<User>>? = null
    private val memberLock = Mutex()

    private val note = MutableStateFlow<String?>(null)

    /**
     * What the reviewer chooser should say about the members listed, plain text: why they cannot be listed, or that the
     * list was cut at its limit; null when all are listed.
     */
    val memberNote: StateFlow<String?> = note.asStateFlow()

    private val current = MutableStateFlow<EditState>(EditState.Idle)
    val state: StateFlow<EditState> = current.asStateFlow()

    val canEdit: StateFlow<Boolean> = combine(session.details, session.mergeReadiness, session.currentUser) { details, readiness, user ->
        PullRequestPermissions.of(details.lastValue, me() ?: user, readiness.lastValue).canEdit
    }.stateIn(scope, SharingStarted.Eagerly, permitted())

    private fun permitted(): Boolean =
        PullRequestPermissions.of(session.details.value.lastValue, me() ?: session.currentUser.value, session.mergeReadiness.value.lastValue).canEdit

    /** Starts editing the pull request as last read; false when it cannot be edited or editing already runs. */
    fun start(): Boolean {
        val pr = session.details.value.lastValue ?: return false
        if (!permitted() || current.value is EditState.Editing) return false
        memberList = null
        note.value = null
        current.value = EditState.Editing(EditForm.of(pr), pr)
        return true
    }

    /** Replaces the form being edited. */
    fun update(form: EditForm) {
        val editing = current.value as? EditState.Editing ?: return
        if (!editing.saving) current.value = editing.copy(form = form)
    }

    fun addReviewer(user: User) {
        val editing = current.value as? EditState.Editing ?: return
        if (editing.form.reviewers.none { it.uuid == user.uuid }) update(editing.form.copy(reviewers = editing.form.reviewers + user))
    }

    fun removeReviewer(user: User) {
        val editing = current.value as? EditState.Editing ?: return
        update(editing.form.copy(reviewers = editing.form.reviewers.filterNot { it.uuid == user.uuid }))
    }

    /** Stops editing, dropping the changes. */
    fun cancel() {
        val editing = current.value as? EditState.Editing ?: return
        if (!editing.saving) current.value = EditState.Idle
    }

    /** Drops the user's changes for the newer version, and goes on editing from it. */
    fun takeNewer() {
        val editing = current.value as? EditState.Editing ?: return
        val newer = editing.newer ?: return
        current.value = EditState.Editing(EditForm.of(newer), newer)
    }

    /**
     * Saves the form, once: false while a save runs or when not editing. With [overwrite] (after a version changed
     * elsewhere was shown) the form is saved over the newer version.
     */
    fun save(overwrite: Boolean = false): Boolean {
        val editing = current.value as? EditState.Editing ?: return false
        if (editing.saving) return false
        if (editing.form.title.isBlank()) {
            current.value = editing.copy(error = UiDetailsBundle.message("edit.title.required"))
            return false
        }
        current.value = editing.copy(saving = true, error = null)
        scope.launch { current.value = send(editing, overwrite) }
        return true
    }

    private suspend fun send(editing: EditState.Editing, overwrite: Boolean): EditState {
        session.readAgain(setOf(SessionPart.DETAILS))
        // Without a fresh read the change could go over someone else's: nothing is sent.
        val read = session.details.value
        if (read is LoadingState.Failed) return editing.copy(saving = false, error = ErrorText.message(read.error))
        val latest = (read as? LoadingState.Loaded)?.value ?: return editing.copy(saving = false, error = UiDetailsBundle.message("edit.read.failed"))
        val since = if (overwrite) editing.newer ?: editing.base else editing.base
        if (changed(since, latest)) return editing.copy(saving = false, newer = latest)

        val form = editing.form
        val saved = editing.copy(base = latest, newer = null)
        val title = form.title.trim().takeIf { it != latest.title }
        val description = form.description.takeIf { it != latest.description }
        // Compared as sets: the same reviewers read back in another order are no change.
        val reviewers = form.reviewers.map { it.uuid }.takeIf { it.toSet() != latest.reviewers.map { r -> r.uuid }.toSet() }
        if (title == null && description == null && reviewers == null) return EditState.Idle
        // One update: a text change carries the reviewers chosen, or those just read (the author left out). It names the
        // version compared above, so a change that lands before it arrives is refused, not overwritten.
        val sent = reviewers ?: latest.reviewers.map { it.uuid }.filter { it != latest.author.uuid }
        val result = session.updateDetails(title, description, sent, begunFrom = latest.revision)
        if (result is BitbucketResult.Failure) return failed(saved, result.error)
        return EditState.Idle
    }

    private suspend fun failed(editing: EditState.Editing, error: BitbucketError): EditState {
        // Bitbucket refusing a change made over a newer version: show that version, keep the user's text.
        if (error is BitbucketError.Conflict) {
            session.readAgain(setOf(SessionPart.DETAILS))
            val latest = session.details.value.lastValue
            if (latest != null) return editing.copy(saving = false, newer = latest, error = ErrorText.message(error))
        }
        return editing.copy(saving = false, error = ErrorText.message(error))
    }

    /** The workspace's members, read once per editing session; what to say about them is in [memberNote]. */
    private suspend fun loadMembers(): List<User> = memberLock.withLock {
        val known = memberList ?: members().also { result ->
            // A failed read is tried again with the next search, unless the token may not read members at all.
            if (result is BitbucketResult.Success || (result as? BitbucketResult.Failure)?.error is BitbucketError.Forbidden) memberList = result
            note.value = when {
                result is BitbucketResult.Failure && result.error is BitbucketError.Forbidden -> UiDetailsBundle.message("edit.members.forbidden")
                result is BitbucketResult.Failure -> UiDetailsBundle.message("edit.members.failed", ErrorText.message(result.error))
                result is BitbucketResult.Success && !result.value.complete -> UiDetailsBundle.message("edit.members.cut", result.value.items.size)
                else -> null
            }
        }
        (known as? BitbucketResult.Success)?.value?.items.orEmpty()
    }

    /** The people the server finds for [query]; what to say about them is in [memberNote]. */
    private suspend fun askServer(find: suspend (String) -> BitbucketResult<List<User>>, query: String): List<User> {
        val result = find(query)
        val found = (result as? BitbucketResult.Success)?.value.orEmpty()
        note.value = when {
            result is BitbucketResult.Failure -> UiDetailsBundle.message("edit.people.failed", ErrorText.message(result.error))
            found.size >= MOST_FOUND -> UiDetailsBundle.message("edit.people.cut", found.size)
            else -> null
        }
        return found
    }

    /**
     * The people who can be asked to review and match [query] (by name or nickname), the author left out; empty when
     * they cannot be read.
     */
    suspend fun searchMembers(query: String): List<User> {
        val all = find?.let { askServer(it, query.trim()) } ?: loadMembers()
        val author = session.details.value.lastValue?.author?.uuid
        val text = query.trim()
        return all.filter { it.uuid != author }
            // What the server found it matched in its own way, such as by user name.
            .filter { find != null || text.isEmpty() || it.displayName.contains(text, ignoreCase = true) || it.nickname?.contains(text, ignoreCase = true) == true }
            .sortedBy { it.displayName.lowercase() }
    }

    /** True while editing with changes that would be lost if the editor went away. */
    fun holdsChanges(): Boolean {
        val editing = current.value as? EditState.Editing ?: return false
        return editing.saving || editing.form != EditForm.of(editing.base)
    }

    companion object {
        /** The most people one search of the server gives. */
        const val MOST_FOUND: Int = 50

        /** Whether what can be edited differs between [before] and [after]. */
        fun changed(before: PullRequest, after: PullRequest): Boolean =
            before.title != after.title || before.description != after.description ||
                before.reviewers.map { it.uuid }.toSet() != after.reviewers.map { it.uuid }.toSet()
    }
}
