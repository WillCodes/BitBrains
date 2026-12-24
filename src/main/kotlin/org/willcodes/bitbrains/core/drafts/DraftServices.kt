package org.willcodes.bitbrains.core.drafts

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.LOCAL_REFUSAL_FIELD_PREFIX
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict

/** The field error key of refusals the drafts component makes itself; its value is the reason, worded for display. */
internal const val DRAFT_FIELD: String = LOCAL_REFUSAL_FIELD_PREFIX + "draft"

/** Which storage limit a draft would exceed. */
internal enum class DraftLimit {
    /** The draft's text is too long. */
    TEXT_LENGTH,

    /** The pull request already has as many unpublished drafts as allowed. */
    PULL_REQUEST_COUNT,

    /** All pull requests together already have as many unpublished drafts as allowed. */
    TOTAL_COUNT,

    /** The draft files together are as large as allowed. */
    TOTAL_SIZE,
}

/** The outcome of adding a draft. */
internal sealed interface DraftAddResult {
    data class Added(val draft: Draft) : DraftAddResult

    /** The draft parent is unknown, discarded, or belongs to another account; nothing was added. */
    data object ParentNotFound : DraftAddResult

    /** The draft parent is a task draft, which nothing can reply to or attach to; nothing was added. */
    data object ParentNotAComment : DraftAddResult

    /** The draft would exceed [limit]; nothing was added. [reason] is worded for display, plain text. */
    data class LimitReached(val limit: DraftLimit, val reason: String) : DraftAddResult

    /**
     * The drafts of this pull request cannot be saved (their file cannot be read or written, see
     * [DraftStore.setAside], or the IDE is shutting down); nothing was added. [reason] is worded for display.
     */
    data class StorageUnavailable(val reason: String) : DraftAddResult

    /**
     * The drafts of this pull request are open in another IDE window or process, which alone may change them until
     * it lets go; nothing was added. [reason] is worded for display. Meanwhile the drafts shown here may be out of
     * date: they are read again from time to time, not at every change the other process makes.
     */
    data class OpenElsewhere(val reason: String) : DraftAddResult
}

/** Why a change to a draft was refused. */
internal enum class DraftRefusal {
    /** The draft does not exist for that account, was discarded, or is already published. */
    NOT_FOUND,

    /** The draft is being published, or an earlier publish of it has not been settled yet; it cannot change meanwhile. */
    BEING_PUBLISHED,

    /** The new text is blank. */
    BLANK_TEXT,

    /** The new text is longer than the store allows. */
    TEXT_TOO_LONG,

    /** A new position was given without the commit it was placed against. */
    BASE_COMMIT_MISSING,

    /** The new position is not allowed for this draft (a task, or a reply, has no position of its own). */
    POSITION_NOT_ALLOWED,

    /** The drafts of this pull request cannot be saved now. */
    STORAGE_UNAVAILABLE,

    /** The drafts of this pull request are open in another IDE window or process, which alone may change them. */
    OPEN_ELSEWHERE,
}

/** The outcome of editing a draft. */
internal sealed interface DraftEditResult {
    data class Edited(val draft: Draft) : DraftEditResult

    /** Nothing changed; [reason] is worded for display, plain text. */
    data class Refused(val refusal: DraftRefusal, val reason: String) : DraftEditResult
}

/** Why a draft file is listed in [DraftStore.setAside]. */
internal enum class SetAsideReason {
    /** A newer version of the plugin wrote it; it was moved aside untouched. */
    NEWER_FORMAT,

    /** It is not a valid draft file; it was moved aside untouched. */
    UNREADABLE,

    /**
     * It could not be read or written (or moved aside, or locked); it is left in place and changes to its drafts are
     * refused. Writing keeps being retried; the entry goes once a write succeeds.
     */
    INACCESSIBLE,

    /**
     * Another IDE window or process has these drafts open: they are shown as last saved, and changes are refused
     * until it lets go. What is shown may be out of date: the file is read again, and taking over tried, from time
     * to time (about every half minute) while something in this IDE holds the drafts ([DraftStore.hold]) or nothing
     * has held them yet, and at every attempted change. The entry goes once this IDE takes them over.
     */
    OPEN_ELSEWHERE,

    /**
     * Drafts an earlier version of the plugin kept in its own folder, for a pull request that already had different
     * drafts here. The earlier file was moved here untouched; the drafts here are the ones in use.
     */
    EARLIER_COPY,
}

/**
 * A draft file that the store does not use or cannot change, kept untouched so nothing in it is lost or overwritten. [key] is the
 * account and pull request whose drafts it held; [keptAt] is where the file is now.
 */
internal data class SetAsideDraftFile(val key: ReviewKey, val reason: SetAsideReason, val keptAt: String) {
    val newerFormat: Boolean get() = reason == SetAsideReason.NEWER_FORMAT

    /** A file whose drafts can be taken back into use ([DraftStore.restoreSetAside]): an earlier copy. */
    val canRestore: Boolean get() = reason == SetAsideReason.EARLIER_COPY

    /** A file moved aside that can be deleted ([DraftStore.discardSetAside]), as opposed to a state that passes. */
    val canDiscard: Boolean get() = reason == SetAsideReason.EARLIER_COPY || reason == SetAsideReason.NEWER_FORMAT || reason == SetAsideReason.UNREADABLE
}

/** The outcome of taking a set-aside file's drafts back into use. */
internal sealed interface SetAsideRestoreResult {
    /**
     * [restored] drafts were added to the pull request's drafts. [left] drafts could not be: a reply whose parent draft
     * is neither here nor in the file, or a draft whose publish was not settled while one with its id but other content
     * is here. The file is deleted once nothing is left and the restored drafts are saved; otherwise it is kept
     * ([fileKept]), and when only saving failed, [left] is zero and the drafts are saved later like any change.
     */
    data class Restored(val restored: Int, val left: Int, val fileKept: Boolean = left > 0) : SetAsideRestoreResult

    /** Nothing changed, for [reason] (plain text for display). */
    data class Refused(val reason: String) : SetAsideRestoreResult
}

/**
 * Local drafts, persisted per account and pull request across IDE restarts (and into a new IDE version that
 * imports the previous version's settings), and shared by every project open on the same repository. An
 * application service.
 *
 * - Every lookup and change names the account as well as the draft: only that account's drafts of the draft's
 *   pull request are loaded and searched, so a draft id from a link never finds another account's draft.
 * - Loading: drafts of an account and pull request are read from disk on first use. Every function suspends
 *   until they are loaded and never observes a partly loaded state; later calls return at once.
 * - Changes apply in memory at once and are written to disk in the background; a failed write is logged and
 *   retried, never reported to the caller. When the drafts of a pull request cannot be saved at all, changes are
 *   refused instead (and the file is listed in [setAside]).
 * - A draft that is being published, or whose earlier publish has not been settled ([publishOutcomeUnknown]),
 *   cannot change. It cannot be discarded while being posted; one whose publish outcome is unknown can be, which
 *   also forgets that publish.
 * - One IDE process at a time may change the drafts of a pull request: the first to load them, until it lets go
 *   of them (see [hold]) or exits. Others show them as last saved, which may be out of date, and refuse changes
 *   and publishing with [DraftAddResult.OpenElsewhere] or [DraftRefusal.OPEN_ELSEWHERE] (listed in [setAside]);
 *   they take over once the first lets go.
 * - Once published, only the mapping from the draft's id to the published item is kept: [resolve] finds it,
 *   [find] no longer does.
 * - Functions that name a draft return null (or false) when it cannot change: it does not exist for that account,
 *   was discarded, is published, is being published, or cannot be saved.
 * - A change to an accepted draft's text, position or parent takes the acceptance back (the draft is
 *   [TriageState.UNREVIEWED] again), so what was accepted is what gets published. Only [editInTriage] and
 *   [moveToPullRequest], the draft triage view's own changes, keep it, as does a remap of the user's own draft to a new
 *   commit; an agent's draft that moved must be accepted again.
 */
internal interface DraftStore {
    /** Unpublished drafts of [key] in creation order, updated on every change. */
    suspend fun drafts(key: ReviewKey): StateFlow<List<Draft>>

    /**
     * Adds a draft and returns it with its new id. A draft parent must be an unpublished or published comment
     * draft of the same account and pull request; anything else is reported, never thrown.
     */
    suspend fun add(draft: NewDraft): DraftAddResult

    /**
     * Replaces the text and, when [anchor] is given, the position, which marks the draft placed again on
     * [baseCommit], the source commit the new position was chosen on (required with an anchor). Says why when
     * nothing changed.
     */
    suspend fun editDraft(
        account: AccountId,
        id: EntityId.Draft,
        text: String,
        anchor: CommentAnchor? = null,
        baseCommit: String? = null,
    ): DraftEditResult

    /**
     * Like [editDraft], made by the user in the draft triage view while deciding on the draft: an accepted draft stays
     * accepted.
     */
    suspend fun editInTriage(account: AccountId, id: EntityId.Draft, text: String): DraftEditResult = editDraft(account, id, text)

    /** Like [editDraft]; null when nothing changed. */
    suspend fun edit(account: AccountId, id: EntityId.Draft, text: String, anchor: CommentAnchor? = null, baseCommit: String? = null): Draft? =
        (editDraft(account, id, text, anchor, baseCommit) as? DraftEditResult.Edited)?.draft

    /**
     * Records the outcome of re-mapping the draft's anchor, or the user placing or confirming it on [baseCommit]
     * ([anchor] null keeps the position); null when it cannot change. PLACED and REMAPPED need [baseCommit].
     */
    suspend fun updateAnchor(account: AccountId, id: EntityId.Draft, anchor: CommentAnchor?, status: AnchorStatus, baseCommit: String?): Draft?

    /**
     * Marks the comment draft [id] to become a task when published ([Draft.asTask]), or takes the mark off; its text and
     * triage decision stay. A draft whose comment is posted already ([Draft.postedComment]) and is not to become a task
     * after all is done: it is recorded as published, and given back as such.
     */
    suspend fun setAsTask(account: AccountId, id: EntityId.Draft, asTask: Boolean): DraftEditResult

    /**
     * Records the user's triage decision on the draft shown to them as [shown]; null when it cannot change, or when it
     * no longer says what was shown ([Draft.saysSameAs]): the decision was on other content.
     */
    suspend fun setTriage(shown: Draft, state: TriageState): Draft?

    /**
     * Moves the draft [id] onto the pull request itself: an inline comment draft is taken off its lines, and a reply or
     * task on a published comment is taken off that comment (for a draft whose lines or comment are gone). It keeps its
     * id, text, author, triage decision and its own replies and tasks, and is placed. Null when it cannot change, an
     * agent wrote it and the user has not accepted it ([Draft.needsAcceptance]), or it is
     * neither of those (a draft on the pull request already, or one under another draft), or when it no longer is what the
     * user was [shown], when that is given ([Draft.saysSameAs], with the triage decision shown or accepted since). Null by
     * default, for stores that never move drafts.
     */
    suspend fun moveToPullRequest(account: AccountId, id: EntityId.Draft, shown: Draft? = null): Draft? = null

    /**
     * Deletes an unpublished draft; false when it cannot change, or while unpublished drafts have it as their
     * parent. A draft whose comment is posted already ([Draft.postedComment]) goes whatever replies to it: the comment
     * stays, and is what those replies reply to.
     */
    suspend fun discard(account: AccountId, id: EntityId.Draft): Boolean

    /** Records that the draft became the published item [remote]; returns it as published, or null when it cannot change. */
    suspend fun markPublished(account: AccountId, id: EntityId.Draft, remote: EntityId): Draft?

    /** The unpublished draft with this id, or null when unknown to [account], discarded or published. */
    suspend fun find(account: AccountId, id: EntityId.Draft): Draft?

    /**
     * What a draft id points at now for [account]: the published comment or task once published, the draft
     * itself before, or null when it is unknown to [account] or was discarded.
     */
    suspend fun resolve(account: AccountId, id: EntityId.Draft): EntityId?

    /**
     * Whether the draft [id] is being published now (being posted, or its publish not settled yet), so it cannot
     * change or be discarded meanwhile. False by default, for stores that never publish.
     */
    suspend fun isBeingPublished(account: AccountId, id: EntityId.Draft): Boolean = false

    /**
     * Drafts of [key] whose publish may or may not have reached Bitbucket (the answer was lost or the IDE stopped)
     * and has not been settled yet; they cannot change until it is, but can be discarded.
     */
    suspend fun publishOutcomeUnknown(key: ReviewKey): StateFlow<Set<EntityId.Draft>> = NOTHING_UNKNOWN

    /**
     * Draft files the store does not use or cannot change (newer, unreadable, inaccessible, or open in another IDE),
     * including ones found from earlier runs.
     */
    val setAside: StateFlow<List<SetAsideDraftFile>> get() = NOTHING_SET_ASIDE

    /**
     * Declares that something in this IDE shows or works on the drafts of [key] until [holder]'s job completes.
     * [holder] must have a job; a scope without one is refused with [IllegalArgumentException].
     * Holds are counted per pull request across every caller and project. Returns at once.
     *
     * - Once a pull request has been held, its drafts are let go of a grace period (about half a minute) after its
     *   last hold ends, so another IDE window can take them over: pending changes are written first, and they are
     *   never let go of while one of them is being published here or has a publish whose outcome is not settled
     *   (then letting go is tried again later). Any later call for that pull request takes them back, reading
     *   them afresh, and so does a new hold.
     * - A pull request that was never held is kept until the IDE exits.
     * - While another IDE owns them, a hold also keeps this IDE looking at them from time to time, so what it shows
     *   follows that IDE's changes and it takes them over once that IDE lets go.
     */
    fun hold(key: ReviewKey, holder: CoroutineScope) {}

    /**
     * Adds the drafts of [file] (one listed in [setAside] that [SetAsideDraftFile.canRestore]) to its pull request's
     * drafts, skipping any already there unchanged (one changed since comes back under a new id), with the file's
     * records of drafts published or being published; writes them, and only then deletes the file and drops it from
     * [setAside]. Refused, changing nothing, when the drafts cannot change now, the file cannot be read, or the drafts
     * would pass a limit (count, text length or total size).
     */
    suspend fun restoreSetAside(file: SetAsideDraftFile): SetAsideRestoreResult =
        SetAsideRestoreResult.Refused(CoreDraftsBundle.message("set.aside.restore.unsupported"))

    /**
     * Deletes [file] (one listed in [setAside] that [SetAsideDraftFile.canDiscard]) and drops it from [setAside];
     * false when it is not such a file or could not be deleted (it stays listed).
     */
    suspend fun discardSetAside(file: SetAsideDraftFile): Boolean = false
}

private val NOTHING_SET_ASIDE: StateFlow<List<SetAsideDraftFile>> = MutableStateFlow(emptyList())
private val NOTHING_UNKNOWN: StateFlow<Set<EntityId.Draft>> = MutableStateFlow(emptySet())

/** The outcome of moving an anchor to a newer revision of its file. */
internal sealed interface RemapResult {
    /** The anchor's lines were found; [anchor] is where they are now (possibly unchanged, possibly another path). */
    data class Placed(val anchor: CommentAnchor) : RemapResult

    /** The anchored lines were removed or changed; the draft must be flagged, not moved or dropped. */
    data object Lost : RemapResult
}

/** Moves draft anchors when the pull request's code changes under them. Pure computation, no I/O. */
internal interface AnchorRemapper {
    /**
     * Maps [anchor] through [fileDiff], the unified diff of the anchor's file from the revision the anchor was
     * written against to the new revision, on the anchor's side. An empty diff means the file did not change.
     */
    fun remap(anchor: CommentAnchor, fileDiff: String): RemapResult
}

/**
 * The result of publishing drafts: one entry per requested draft, in request order, with the published item's id
 * or the error, plus the outcome of the review verdict when one was requested and applied (null otherwise).
 * [verdictNotAttempted] is true when a verdict was requested but not applied because a draft was not published.
 *
 * Among the drafts not published, [changed] were held back because they no longer are what was shown, [lostLines]
 * because the lines they were written for are gone, and [behind] because Bitbucket had not brought the pull request up to
 * its source branch yet, so a comment on a line could have ended up outdated or on another line. [notAccepted] are an agent's
 * that the user has not accepted ([Draft.needsAcceptance]). [parentGone] belong to a comment that was deleted, and
 * [parentUnlisted] to one that is not among the comments of a list Bitbucket cut short, so it may be there or not. [uncheckable] have lines
 * that cannot be compared with the latest changes, now or later, as the files are too large or not text. Among those published,
 * [elsewhere] are comments Bitbucket put on another commit than the one their lines were checked on, or shows as outdated.
 *
 * A draft that failed need not be missing on Bitbucket: [unknown] are those that may have reached it, now or in an earlier
 * attempt that could not be checked yet, and [notTaskYet] those posted as a comment that is not a task yet. Both also
 * hold what earlier attempts left when this one ended before anything was sent.
 */
internal data class PublishReport(
    val drafts: List<Pair<EntityId.Draft, BitbucketResult<EntityId>>>,
    val verdict: BitbucketResult<Unit>?,
    val verdictNotAttempted: Boolean = false,
    val changed: Set<EntityId.Draft> = emptySet(),
    val lostLines: Set<EntityId.Draft> = emptySet(),
    val behind: Set<EntityId.Draft> = emptySet(),
    val elsewhere: Set<EntityId.Draft> = emptySet(),
    val uncheckable: Set<EntityId.Draft> = emptySet(),
    val notAccepted: Set<EntityId.Draft> = emptySet(),
    val parentGone: Set<EntityId.Draft> = emptySet(),
    val parentUnlisted: Set<EntityId.Draft> = emptySet(),
    val unknown: Set<EntityId.Draft> = emptySet(),
    val notTaskYet: Set<EntityId.Draft> = emptySet(),
) {
    /** What is known of the draft [id], whose publish failed. */
    fun failureOf(id: EntityId.Draft): PublishFailure = when (id) {
        in unknown -> PublishFailure.UNKNOWN
        in notTaskYet -> PublishFailure.NOT_A_TASK
        else -> PublishFailure.NOT_PUBLISHED
    }

    val allSucceeded: Boolean
        get() = drafts.all { it.second is BitbucketResult.Success } && !verdictNotAttempted &&
            (verdict == null || verdict is BitbucketResult.Success)
}

/** What is known of a draft whose publish failed. */
internal enum class PublishFailure {
    /** It is not on Bitbucket. */
    NOT_PUBLISHED,

    /** It may be on Bitbucket; publishing it again looks for it there first. */
    UNKNOWN,

    /** It is on Bitbucket as a comment, which could not be made a task; publishing it again only does that. */
    NOT_A_TASK,
    ;

    /** What to tell the user beside why it failed, plain text; null when the failure says it all. */
    @get:Nls
    val text: String?
        get() = when (this) {
            NOT_PUBLISHED -> null
            UNKNOWN -> CoreDraftsBundle.message("publish.outcome.unknown")
            NOT_A_TASK -> CoreDraftsBundle.message("publish.outcome.not.task")
        }

    /** [message], why it failed, followed by [text]. */
    @Nls
    fun after(@Nls message: String): String = listOfNotNull(message, text).joinToString(" ")
}

/**
 * What drafts published one after another share: whether the pull request is at the newest commit of its source branch is
 * looked up, and waited for, once for all of them rather than for each. For one batch, used by one caller at a time.
 */
internal class PublishBatch {
    private var head: String? = null
    private var isBehind = false

    /** Whether the pull request at [head] was found behind its source branch; null when that was not looked up for it yet. */
    fun knownBehind(head: String): Boolean? = isBehind.takeIf { CommitHashes.sameCommit(this.head, head) }

    fun found(head: String, isBehind: Boolean) {
        this.head = head
        this.isBehind = isBehind
    }
}

/**
 * Publishes local drafts to Bitbucket. A project service.
 *
 * A draft an agent wrote is sent only while the user has accepted it as it is ([Draft.needsAcceptance]), whichever
 * function is asked and whoever asks; this is checked at the moment it is sent. One that is not reports Rejected with
 * [DRAFT_FIELD] and is listed in [PublishReport.notAccepted].
 */
internal interface DraftPublisher {
    /**
     * Posts each of [drafts] of [key] and records the remote id against each draft.
     *
     * - Order: request order, except that a draft whose parent is another requested draft is posted after it.
     * - Draft parents: a reply or task whose [Draft.parent] is a draft is posted against the comment that parent
     *   became, found through [DraftStore.resolve] after the parent is posted (or earlier, if it was published
     *   before). When the parent is not published by then (it failed, needs attention, or was not requested and
     *   is still a draft) the child is not posted and reports `Rejected`.
     * - Published parents: a reply or task on a comment that was deleted is not posted, reports `Rejected` and is in
     *   [PublishReport.parentGone]; when the comments cannot be read it is not posted either, nor when Bitbucket did not
     *   list them all and it is not among them ([PublishReport.parentUnlisted]).
     * - A failing draft does not stop the others and stays unpublished.
     * - Drafts that need attention are not posted and report `Rejected`; so are inline drafts whose position could
     *   not be checked against the current source commit, and drafts whose earlier publish could not be settled.
     *   Such refusals are `Rejected` with [DRAFT_FIELD], worded for display.
     * - The pull request is read again first, so a push the session has not heard of is taken into account; an inline
     *   draft is then posted only while the pull request is at the newest commit of its source branch. Bitbucket needs a
     *   moment for that after a push, which is waited for once; drafts still held back are in [PublishReport.behind].
     * - A comment draft marked to become a task ([Draft.asTask]) is posted, and the comment is then made a task. When that
     *   fails the draft stays, marked, with [Draft.postedComment], and publishing it again only makes that comment a
     *   task: the comment is never posted twice, whatever either says by then.
     * - When [verdict] is not NONE it is applied after the drafts, so a review lands as comments followed by
     *   approve or request changes; when any requested draft was not published, the verdict is not applied
     *   ([PublishReport.verdictNotAttempted]).
     * - Runs off the caller's thread.
     * - The drafts are posted as the store has them. What the user publishes goes through [publishShown] instead.
     */
    suspend fun publish(key: ReviewKey, drafts: List<EntityId.Draft>, verdict: ReviewVerdict = ReviewVerdict.NONE): PublishReport

    /**
     * Like [publish] with no verdict, but each draft is posted only while it is still exactly [expected] (kind,
     * text, position, parent and base commit) and [TriageState.ACCEPTED]; this is checked at the moment it is sent,
     * so a draft changed after it was shown is never posted, and reports Rejected with [DRAFT_FIELD]. A publisher
     * that cannot check this posts nothing.
     *
     * [mayContinue] is asked before anything is read or changed and again before each draft is sent. Once it says no,
     * nothing more is sent: the drafts left stay as they are and report Rejected with [DRAFT_FIELD]. A draft being sent
     * by then is finished, with its second step when it is to become a task.
     */
    suspend fun publishIfUnchanged(key: ReviewKey, expected: List<Draft>, mayContinue: () -> Boolean = { true }): PublishReport = nothingPublished(expected)

    /**
     * Like [publish] with no verdict, for drafts the user publishes, given as they were [shown]: each is posted only
     * while it still says what was shown ([Draft.saysSameAs]) and the user's triage decision is the one shown, or
     * accepted since; so a draft that was accepted when shown and no longer is, is not posted. This is checked at the
     * moment it is sent. A draft held back stays as it is, reports Rejected with [DRAFT_FIELD], and is listed in
     * [PublishReport.changed]. A publisher that cannot check this posts nothing.
     */
    suspend fun publishShown(key: ReviewKey, shown: List<Draft>): PublishReport = nothingPublished(shown)

    /** [publishShown] for one part of [batch], whose other parts are published before or after it. */
    suspend fun publishShown(key: ReviewKey, shown: List<Draft>, batch: PublishBatch): PublishReport = publishShown(key, shown)

    private fun nothingPublished(drafts: List<Draft>): PublishReport = PublishReport(
        drafts.map { it.entityId to BitbucketResult.Failure(BitbucketError.Rejected(fieldErrors = mapOf(DRAFT_FIELD to CoreDraftsBundle.message("refusal.changed.since.shown")))) },
        null,
        changed = drafts.map { it.entityId }.toSet(),
    )
}
