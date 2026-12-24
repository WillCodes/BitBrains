package org.willcodes.bitbrains.core.drafts.impl

import com.intellij.openapi.project.Project
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.ReviewComment
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.drafts.CoreDraftsBundle
import org.willcodes.bitbrains.core.drafts.DRAFT_FIELD
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.DraftPublisher
import org.willcodes.bitbrains.core.drafts.PublishBatch
import org.willcodes.bitbrains.core.drafts.PublishReport
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.Comment
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PullRequest
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.model.ReviewVerdict
import org.willcodes.bitbrains.core.model.map
import kotlin.time.Duration.Companion.seconds

/**
 * Publishes drafts through the pull request's session. See [DraftPublisher] for the contract.
 *
 * - Runs on the environment's work dispatcher, never the caller's thread, and keeps the store from letting go of
 *   the pull request's drafts until it is done.
 * - First the details are read afresh, publishes an earlier run left unsettled are settled (before anything moves,
 *   so a record is compared with the position it was sent with), and then the drafts' positions are re-mapped onto
 *   the current source commit.
 * - Each draft is recorded on disk with exactly what is about to be sent, and that record's content is what is
 *   posted; the record goes when the outcome is known. After an answer that leaves the outcome unknown (no
 *   answer, a server failure, an unexpected answer, or cancellation) the record stays and the draft is frozen, and
 *   the next attempt first looks for the item Bitbucket may have created.
 * - A draft an agent wrote is sent only while the user has accepted it: looked at first, and once more as it is recorded,
 *   when nothing can change it any more.
 * - A published draft keeps its id: the store maps it to the created comment or task, and asking to publish it
 *   again reports that item without posting.
 * - A comment draft marked to become a task is posted and the comment made a task. Once the comment is known, the store
 *   keeps it with the draft, so whatever becomes of the second step, a later attempt sends only that one.
 * - An inline draft is posted only when its position is known to be on the current source commit, and that is the newest
 *   one of the source branch. Bitbucket brings a pull request up to a push a moment later: before the first inline draft
 *   of a batch the two are compared, waiting a few seconds when they differ. A branch that cannot be read, or is gone,
 *   holds nothing back.
 * - A reply or task is sent only while the comment it belongs to is known to be there: one that was deleted, and one
 *   whose comments cannot be read, is held back.
 * - The verdict is applied only when every requested draft was published.
 */
internal class DraftPublishing(
    private val env: DraftsEnvironment,
    private val remapping: DraftRemapping = DraftRemapping(),
    private val reconciler: PublishReconciler = PublishReconciler(clock = env::now),
) : DraftPublisher {
    override suspend fun publish(key: ReviewKey, drafts: List<EntityId.Draft>, verdict: ReviewVerdict): PublishReport =
        withContext(env.workDispatcher) {
            val store = env.store() ?: return@withContext failAll(drafts, verdict, BitbucketError.Unexpected())
            store.whilePublishing(key) {
                env.sessions().withSession(key) { session -> publishWith(store, session, drafts, verdict, expected = null) }
            }
        }

    override suspend fun publishIfUnchanged(key: ReviewKey, expected: List<Draft>, mayContinue: () -> Boolean): PublishReport =
        publishExpected(key, expected, mayContinue) { ExpectedDraft.AcceptedExactly(it) }

    override suspend fun publishShown(key: ReviewKey, shown: List<Draft>): PublishReport = publishShown(key, shown, PublishBatch())

    override suspend fun publishShown(key: ReviewKey, shown: List<Draft>, batch: PublishBatch): PublishReport =
        publishExpected(key, shown, batch = batch) { ExpectedDraft.AsShown(it) }

    private suspend fun publishExpected(
        key: ReviewKey,
        drafts: List<Draft>,
        mayContinue: () -> Boolean = { true },
        batch: PublishBatch = PublishBatch(),
        expect: (Draft) -> ExpectedDraft,
    ): PublishReport =
        withContext(env.workDispatcher) {
            val ids = drafts.map { it.entityId }
            val store = env.store() ?: return@withContext failAll(ids, ReviewVerdict.NONE, BitbucketError.Unexpected())
            store.whilePublishing(key) {
                env.sessions().withSession(key) { session -> publishWith(store, session, ids, ReviewVerdict.NONE, drafts.associate { it.id to expect(it) }, mayContinue, batch) }
            }
        }

    private suspend fun publishWith(
        store: DraftStoreInternal,
        session: PullRequestSession,
        ids: List<EntityId.Draft>,
        verdict: ReviewVerdict,
        expected: Map<DraftId, ExpectedDraft>?,
        mayContinue: () -> Boolean = { true },
        batch: PublishBatch = PublishBatch(),
    ): PublishReport {
        val key = session.key
        // Nothing is sent, but an earlier attempt may have been.
        suspend fun allFailed(error: BitbucketError) =
            withEarlierAttempts(store, key, failAll(ids, verdict, error), store.interruptedPublishes(key).filter { it.postedComment == null }.map { it.draft }.toSet())
        suspend fun allStopped() = allFailed(refused("refusal.stopped").error)
        if (!mayContinue()) return allStopped()
        var pullRequest = when (val read = detailsNow(session)) {
            is BitbucketResult.Success -> read.value
            is BitbucketResult.Failure -> return allFailed(read.error)
        }
        var behind = false
        if (ids.any { id -> id.pr == key.pr && store.find(key.account, id).let { it?.anchor != null && it.postedComment == null } }) {
            behind = pullRequest.source.commitHash?.let(batch::knownBehind) ?: run {
                var isBehind = isBehindItsBranch(session, pullRequest)
                for (wait in CATCH_UP_WAITS) {
                    if (!isBehind) break
                    if (!mayContinue()) return allStopped()
                    env.sleep(wait)
                    if (!mayContinue()) return allStopped()
                    pullRequest = when (val read = detailsNow(session)) {
                        is BitbucketResult.Success -> read.value
                        is BitbucketResult.Failure -> return allFailed(read.error)
                    }
                    isBehind = isBehindItsBranch(session, pullRequest)
                }
                pullRequest.source.commitHash?.let { batch.found(it, isBehind) }
                isBehind
            }
        }
        // Settling and re-mapping change drafts too.
        if (!mayContinue()) return allStopped()
        val unsettled = reconciler.reconcile(store, session)
        val positionErrors = remapping.remap(store, session, pullRequest)

        val results = HashMap<EntityId.Draft, BitbucketResult<EntityId>>()
        val notes = Notes()
        for (id in postingOrder(store, key, ids)) {
            results[id] = publishOne(store, session, pullRequest, behind, id, positionErrors, unsettled, expected, mayContinue, notes)
        }
        val report = ids.map { it to (results[it] ?: BitbucketResult.Failure(BitbucketError.NotFound())) }
        if (verdict == ReviewVerdict.NONE || report.any { it.second is BitbucketResult.Failure }) {
            return withEarlierAttempts(store, key, notes.on(PublishReport(report, null, verdictNotAttempted = verdict != ReviewVerdict.NONE)), unsettled.keys)
        }
        val verdictResult = when (verdict) {
            ReviewVerdict.APPROVED -> session.approve()
            ReviewVerdict.CHANGES_REQUESTED -> session.requestChanges()
            ReviewVerdict.NONE -> null
        }
        return notes.on(PublishReport(report, verdictResult))
    }

    /**
     * [report] with what earlier attempts left of the drafts that failed now, whatever they failed for: those of
     * [unsettled] may be on Bitbucket, and those posted already are only to become a task.
     */
    private suspend fun withEarlierAttempts(store: DraftStoreInternal, key: ReviewKey, report: PublishReport, unsettled: Set<DraftId>): PublishReport {
        val failed = report.drafts.filter { it.second is BitbucketResult.Failure }.map { it.first }.filter { it.pr == key.pr }
        val unknown = report.unknown + failed.filter { it.draftId in unsettled }
        return report.copy(unknown = unknown, notTaskYet = report.notTaskYet + failed.filter { it !in unknown && store.find(key.account, it)?.postedComment != null })
    }

    /** What a publish has to say about single drafts beside their results; see [PublishReport]. */
    private class Notes {
        val changed = HashSet<EntityId.Draft>()
        val lostLines = HashSet<EntityId.Draft>()
        val behind = HashSet<EntityId.Draft>()
        val elsewhere = HashSet<EntityId.Draft>()
        val uncheckable = HashSet<EntityId.Draft>()
        val notAccepted = HashSet<EntityId.Draft>()
        val parentGone = HashSet<EntityId.Draft>()
        val parentUnlisted = HashSet<EntityId.Draft>()
        val unknown = HashSet<EntityId.Draft>()
        val notTaskYet = HashSet<EntityId.Draft>()

        fun on(report: PublishReport): PublishReport = report.copy(
            changed = changed, lostLines = lostLines, behind = behind, elsewhere = elsewhere, uncheckable = uncheckable, notAccepted = notAccepted,
            parentGone = parentGone, parentUnlisted = parentUnlisted, unknown = unknown, notTaskYet = notTaskYet,
        )
    }

    /** The pull request read after this call; a read already under way may be older than a push the user knows of. */
    private suspend fun detailsNow(session: PullRequestSession): BitbucketResult<PullRequest> {
        session.readAgain(setOf(SessionPart.DETAILS))
        return when (val details = session.details.settled()) {
            is LoadingState.Loaded -> BitbucketResult.Success(details.value)
            is LoadingState.Failed -> BitbucketResult.Failure(details.error)
            is LoadingState.Loading -> BitbucketResult.Failure(BitbucketError.Unexpected())
        }
    }

    private suspend fun isBehindItsBranch(session: PullRequestSession, pullRequest: PullRequest): Boolean {
        val head = pullRequest.source.commitHash ?: return false
        val tip = (session.sourceTip() as? BitbucketResult.Success)?.value ?: return false
        return !CommitHashes.sameCommit(tip, head)
    }

    /** Request order, except that a draft whose parent draft is also requested comes after that parent. */
    private suspend fun postingOrder(store: DraftStoreInternal, key: ReviewKey, ids: List<EntityId.Draft>): List<EntityId.Draft> {
        val requested = ids.distinct()
        val wanted = requested.toSet()
        val parents = requested.associateWith { id ->
            if (id.pr != key.pr) null else (store.find(key.account, id)?.parent as? EntityId.Draft)?.takeIf { it in wanted }
        }
        val ordered = LinkedHashSet<EntityId.Draft>()
        fun visit(id: EntityId.Draft, path: Set<EntityId.Draft>) {
            if (id in ordered || id in path) return
            parents[id]?.let { visit(it, path + id) }
            ordered += id
        }
        requested.forEach { visit(it, emptySet()) }
        return ordered.toList()
    }

    private suspend fun publishOne(
        store: DraftStoreInternal,
        session: PullRequestSession,
        pullRequest: PullRequest,
        behind: Boolean,
        id: EntityId.Draft,
        positionErrors: Map<DraftId, BitbucketError>,
        unsettled: Map<DraftId, BitbucketError>,
        expected: Map<DraftId, ExpectedDraft>?,
        mayContinue: () -> Boolean,
        notes: Notes,
    ): BitbucketResult<EntityId> {
        val key = session.key
        if (!mayContinue()) return refused("refusal.stopped")
        if (id.pr != key.pr) return BitbucketResult.Failure(BitbucketError.NotFound())
        fun changed(): BitbucketResult.Failure = refused("refusal.changed.since.shown").also { notes.changed += id }
        fun notAccepted(): BitbucketResult.Failure = refused("refusal.not.accepted").also { notes.notAccepted += id }
        val draft = store.find(key.account, id)
        val expectation = expected?.let { it[id.draftId] ?: return changed() }
        if (draft == null && expectation is ExpectedDraft.AcceptedExactly) return changed()
        if (draft != null && expectation != null && !expectation.isMetBy(draft)) return changed()
        if (draft == null) {
            // Already published: report what it became, without posting again.
            val resolved = store.resolve(key.account, id)
            return if (resolved != null && resolved !is EntityId.Draft) BitbucketResult.Success(resolved) else BitbucketResult.Failure(BitbucketError.NotFound())
        }
        if (draft.isWithheld) return refused("refusal.rejected")
        if (draft.needsAcceptance) return notAccepted()
        unsettled[draft.id]?.let {
            notes.unknown += id
            return BitbucketResult.Failure(it)
        }
        if (draft.asTask && !session.capabilities.tasksAreComments) return refused("refusal.task.mark")
        // Posted already: its place no longer matters, only that comment is still to become a task.
        val isPosted = draft.postedComment != null
        if (!isPosted && draft.anchorStatus == AnchorStatus.NEEDS_ATTENTION) return refused("refusal.needs.attention").also { notes.lostLines += id }
        if (!isPosted && behind && draft.anchor != null) return refused("refusal.source.behind").also { notes.behind += id }
        if (!isPosted && !isOnCurrentCommit(draft, pullRequest)) {
            val error = positionErrors[draft.id] ?: return refused("refusal.position.unchecked")
            if (error == BaseDiff.uncheckable()) notes.uncheckable += id
            return BitbucketResult.Failure(error)
        }
        val parentComment = when (val parent = draft.parent.takeUnless { isPosted }) {
            null -> null
            is EntityId.Comment -> parent.commentId
            is EntityId.Draft -> commentOf(store, key, parent) ?: return refused("refusal.parent.unpublished")
            else -> return refused("refusal.parent.unpublished")
        }
        if (parentComment != null) {
            when (isThere(session, parentComment)) {
                true -> Unit
                false -> return refused("refusal.parent.gone").also { notes.parentGone += id }
                null -> {
                    if (session.comments.value !is LoadingState.Loaded || !session.commentsCutShort) return refused("refusal.parent.unchecked")
                    return refused("refusal.parent.unlisted").also { notes.parentUnlisted += id }
                }
            }
        }
        val record = PublishMarker(draft.id, env.now(), draft.kind, draft.text, draft.anchor, parentComment, draft.asTask, draft.postedComment)
        if (!mayContinue()) return refused("refusal.stopped")
        when (store.beginPublish(key, record, expectation)) {
            PublishStart.STARTED -> Unit
            PublishStart.UNAVAILABLE -> return refused("refusal.in.progress")
            PublishStart.UNSETTLED -> return refused("refusal.unsettled").also { notes.unknown += id }
            PublishStart.CHANGED -> return if (expectation != null) changed() else refused("refusal.changed")
            PublishStart.WITHHELD -> return refused("refusal.rejected")
            PublishStart.NOT_ACCEPTED -> return notAccepted()
            PublishStart.NOT_RECORDED -> return refused("refusal.not.recorded")
            PublishStart.OPEN_ELSEWHERE -> return refused("storage.open.elsewhere")
        }
        var outcomeKnown = false
        try {
            val result = post(session, record) { comment ->
                // Published all the same: only the user can tell whether it still says the right thing where it is.
                val on = comment.sourceRevision
                val source = pullRequest.source.commitHash
                if (record.anchor != null && (comment.outdated || on != null && source != null && !CommitHashes.sameCommit(on, source))) notes.elsewhere += id
            }
            when (result) {
                is BitbucketResult.Success -> {
                    val posted = result.value
                    if (record.asTask && posted is EntityId.Comment) {
                        // From here on the comment is known: asking again to make it a task is safe, posting it is not.
                        outcomeKnown = store.recordPosted(key.account, id, posted.commentId) != null
                        val marked = session.setTask(posted.commentId, true)
                        if (marked is BitbucketResult.Failure) {
                            notes.notTaskYet += id
                            return marked
                        }
                    }
                    store.markPublished(key.account, id, posted)
                    outcomeKnown = true
                }
                is BitbucketResult.Failure -> {
                    outcomeKnown = !mayHaveReachedBitbucket(result.error)
                    if (!outcomeKnown && (result.error as? BitbucketError.Network)?.neverSent != true) notes.unknown += id
                }
            }
            return result
        } finally {
            withContext(NonCancellable) { store.endPublish(key.account, id, keepRecord = !outcomeKnown) }
        }
    }

    /** Posts exactly what [record] says was sent; the comment it was posted as before, when it was, without sending. */
    private suspend fun post(session: PullRequestSession, record: PublishMarker, onComment: (Comment) -> Unit): BitbucketResult<EntityId> {
        record.postedComment?.let { return BitbucketResult.Success(EntityId.Comment(session.id, it)) }
        return when (record.kind) {
            DraftKind.COMMENT -> session.postComment(record.text, record.anchor, record.parentComment).map { it.also(onComment).entityId }
            DraftKind.TASK -> session.createTask(record.text, record.parentComment).map { it.entityId }
        }
    }

    /** The comment the draft [parent] became, also while that one is still to be made a task; null while it is not posted. */
    private suspend fun commentOf(store: DraftStoreInternal, key: ReviewKey, parent: EntityId.Draft): Long? =
        (store.resolve(key.account, parent) as? EntityId.Comment)?.commentId ?: store.find(key.account, parent)?.postedComment

    /**
     * Whether the published comment [comment] is still there, by the comments as they are loaded, which they are first when
     * need be; null when they cannot be read, or when it is not among them and the server did not give them all. One that
     * is not listed is looked for once more in the comments as they are now.
     */
    private suspend fun isThere(session: PullRequestSession, comment: Long): Boolean? {
        session.settledLoad(SessionPart.COMMENTS)
        val known = (session.comments.value as? LoadingState.Loaded)?.value
        if (known != null) isListedLive(known, comment)?.let { return it }
        session.readAgain(setOf(SessionPart.COMMENTS))
        val now = (session.comments.settled() as? LoadingState.Loaded)?.value ?: return null
        return isListedLive(now, comment) ?: if (session.commentsCutShort) null else false
    }

    /** Whether [comments] list the published comment [comment] as still there, or as deleted; null when they do not list it. */
    private fun isListedLive(comments: List<ReviewComment>, comment: Long): Boolean? =
        comments.firstNotNullOfOrNull { item -> (item as? ReviewComment.Published)?.comment?.takeIf { it.id == comment } }?.let { !it.deleted }

    private fun isOnCurrentCommit(draft: Draft, pullRequest: PullRequest): Boolean {
        if (draft.anchor == null) return true
        val source = pullRequest.source.commitHash ?: return true
        val base = draft.baseCommit ?: return false
        return CommitHashes.sameCommit(base, source)
    }

    private companion object {
        /** How long Bitbucket is given to bring a pull request up to its source branch, before each look at it. */
        val CATCH_UP_WAITS = listOf(2.seconds, 3.seconds)
    }

    /** True for failures after which Bitbucket may still have created the item. */
    private fun mayHaveReachedBitbucket(error: BitbucketError): Boolean =
        error is BitbucketError.Network || error is BitbucketError.Server || error is BitbucketError.Unexpected

    private fun refused(reasonKey: String): BitbucketResult.Failure =
        BitbucketResult.Failure(BitbucketError.Rejected(fieldErrors = mapOf(DRAFT_FIELD to CoreDraftsBundle.message(reasonKey))))

    private fun failAll(ids: List<EntityId.Draft>, verdict: ReviewVerdict, error: BitbucketError): PublishReport =
        PublishReport(ids.map { it to BitbucketResult.Failure(error) }, null, verdictNotAttempted = verdict != ReviewVerdict.NONE)
}

/** What a draft must still be at the moment it is posted. */
internal sealed interface ExpectedDraft {
    /** Whether [current], the draft as the store has it, may be posted. */
    fun isMetBy(current: Draft): Boolean

    /** Accepted, and exactly [shown] down to the commit its position is on. */
    data class AcceptedExactly(val shown: Draft) : ExpectedDraft {
        override fun isMetBy(current: Draft): Boolean = current.triage == TriageState.ACCEPTED && sameContent(current, shown)
    }

    /** Saying what the user saw as [shown] ([Draft.saysSameAs]), with the triage decision they saw, or accepted since. */
    data class AsShown(val shown: Draft) : ExpectedDraft {
        override fun isMetBy(current: Draft): Boolean =
            current.saysSameAs(shown) && (current.triage == shown.triage || current.triage == TriageState.ACCEPTED)
    }
}

/** Whether [a] and [b] say the same thing in the same place: kind, text, position, parent, base commit and whether it is to become a task. */
internal fun sameContent(a: Draft, b: Draft): Boolean =
    a.kind == b.kind && a.text == b.text && a.anchor == b.anchor && a.parent == b.parent && a.baseCommit == b.baseCommit && a.asTask == b.asTask

/** Whether [a] and [b] say the same thing at the same place (kind, text, position and parent), whatever commit the position was last checked on. */
internal fun samePlaceAndText(a: Draft, b: Draft): Boolean =
    a.kind == b.kind && a.text == b.text && a.anchor == b.anchor && a.parent == b.parent

/** The project service. */
internal class DraftPublisherImpl(project: Project) : DraftPublisher by DraftPublishing(PlatformDraftsEnvironment(project))
