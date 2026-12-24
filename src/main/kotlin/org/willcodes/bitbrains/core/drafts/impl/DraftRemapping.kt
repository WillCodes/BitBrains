package org.willcodes.bitbrains.core.drafts.impl

import org.willcodes.bitbrains.core.data.LoadingState
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.drafts.AnchorRemapper
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.RemapResult
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.Commit
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.FileDiff
import org.willcodes.bitbrains.core.model.PullRequest

/**
 * Brings the anchors of a pull request's drafts up to its current source commit. Idempotent: drafts already on
 * that commit, and drafts flagged as needing attention, are left alone, and every update applies only while the
 * draft is still as it was read.
 *
 * - A draft with a position but no base commit cannot be placed without guessing and is flagged.
 * - A draft that is being published, was posted already, or has a publish whose outcome is unknown, is left exactly as
 *   it was sent.
 * - New-side anchors move through the diff straight from their base commit to the current source commit; the
 *   file's section is found by the path the anchor had. A file the diff does not mention is unchanged. A base
 *   commit Bitbucket no longer knows (history rewritten and collected) flags the draft.
 * - Old-side anchors sit on the destination's version of the file, which stays the same as long as the source
 *   branch only gained ordinary commits on top of the base commit. When the base commit is no longer among the
 *   pull request's commits, or a merge commit came after it, the destination side may have changed and the draft
 *   is flagged rather than guessed.
 * - An old-side anchor keeps its position, but each of its lines the source branch still had at the base commit is
 *   followed to the current source commit: once such a line is removed or changed there, a comment on it would be
 *   outdated from the start, so the draft is flagged. A line the branch had already removed cannot be removed again.
 * - A diff is believed only once its lines were found in the files of the base commit ([BaseDiff]); a draft is flagged,
 *   never moved, by one that does not hold that commit on the side it was asked for.
 * - Flagging keeps the draft's text, position and base commit as they were, so it can be shown where it was written.
 * - A diff none of whose files can be compared (too large, or not text) says nothing: the draft is left for the next run.
 * - Any other failure leaves the draft untouched for the next run and is returned for that draft.
 * - At most two diffs are read for each base commit, and none while the source commit is the one drafts are on.
 */
internal class DraftRemapping(private val remapper: AnchorRemapper = AnchorRemapperImpl()) {
    /** Re-maps the drafts of [session]'s pull request onto [pullRequest]'s source commit; returns the drafts it could not check. */
    suspend fun remap(store: DraftStoreInternal, session: PullRequestSession, pullRequest: PullRequest): Map<DraftId, BitbucketError> {
        val source = pullRequest.source.commitHash ?: return emptyMap()
        val frozen = store.frozen(session.key)
        val anchored = store.drafts(session.key).value.filter { it.anchor != null && it.anchorStatus != AnchorStatus.NEEDS_ATTENTION && it.id !in frozen && it.postedComment == null }
        val errors = HashMap<DraftId, BitbucketError>()
        for (draft in anchored.filter { it.baseCommit == null }) {
            store.updateAnchorIfUnchanged(draft, draft.anchor, AnchorStatus.NEEDS_ATTENTION, null)
        }
        val stale = anchored.filter { val base = it.baseCommit; base != null && !CommitHashes.sameCommit(base, source) }
        for ((base, group) in stale.groupBy { it.baseCommit.orEmpty() }) {
            val diffs = Diffs(session, base, source, pullRequest.destination.commitHash)
            for (draft in group) {
                val anchor = draft.anchor ?: continue
                when (val checked = if (anchor.side == DiffSide.NEW) newSide(diffs, anchor) else oldSide(diffs, anchor)) {
                    is Checked.At -> apply(store, draft, checked.result, source)
                    is Checked.Unknown -> errors[draft.id] = checked.error
                }
            }
        }
        return errors
    }

    /** Where a draft's lines are now, or why that is not known yet. */
    private sealed interface Checked {
        data class At(val result: RemapResult) : Checked

        data class Unknown(val error: BitbucketError) : Checked
    }

    /** What the drafts written on commit [base] are checked against, each read once and only when one of them needs it. */
    private inner class Diffs(private val session: PullRequestSession, private val base: String, private val source: String, private val destination: String?) {
        private var sinceBase: BitbucketResult<BaseDiff?>? = null
        private var asOfBase: BitbucketResult<BaseDiff?>? = null
        private var destinationSide: BitbucketResult<Boolean>? = null

        /** From [base] to the current source commit; null when Bitbucket no longer knows one of them. */
        suspend fun sinceBase(): BitbucketResult<BaseDiff?> = sinceBase ?: read(baseIsOld = true) { session.diffBetween(base, source) }.also { sinceBase = it }

        /** What the pull request showed at [base], from the destination's version; null as for [sinceBase]. */
        suspend fun asOfBase(): BitbucketResult<BaseDiff?> = asOfBase ?: when (destination) {
            null -> BitbucketResult.Failure(BitbucketError.Unexpected())
            else -> read(baseIsOld = false) { session.diffAsOf(base, destination) }
        }.also { asOfBase = it }

        /** Whether the destination's version of the files is still the one the drafts were written against. */
        suspend fun destinationSideStays(): BitbucketResult<Boolean> = destinationSide ?: when (val commits = commitsUpTo(session, source)) {
            is BitbucketResult.Failure -> commits
            is BitbucketResult.Success -> {
                val index = commits.value.indexOfFirst { CommitHashes.sameCommit(it.hash, base) }
                BitbucketResult.Success(index >= 0 && commits.value.take(index).all { it.parents.size <= 1 })
            }
        }.also { destinationSide = it }

        private suspend fun read(baseIsOld: Boolean, diff: suspend () -> BitbucketResult<String>): BitbucketResult<BaseDiff?> = when (val text = diff()) {
            is BitbucketResult.Success -> BitbucketResult.Success(BaseDiff(session, base, baseIsOld, text.value))
            is BitbucketResult.Failure -> if (text.error is BitbucketError.NotFound) BitbucketResult.Success(null) else text
        }
    }

    private val lost = Checked.At(RemapResult.Lost)

    private suspend fun newSide(diffs: Diffs, anchor: CommentAnchor): Checked = section(diffs.sinceBase(), anchor.path) { file ->
        Checked.At(if (file == null) RemapResult.Placed(anchor) else remapper.remap(anchor, file.text))
    }

    private suspend fun oldSide(diffs: Diffs, anchor: CommentAnchor): Checked {
        when (val stays = diffs.destinationSideStays()) {
            is BitbucketResult.Failure -> return Checked.Unknown(stays.error)
            is BitbucketResult.Success -> if (!stays.value) return lost
        }
        val kept = Checked.At(RemapResult.Placed(anchor))
        return section(diffs.asOfBase(), anchor.path, orRenamedTo = true) { atBase ->
            // The path and lines the branch still had when the draft was written.
            val path = if (atBase == null) anchor.path else atBase.newPath ?: return@section kept
            val lines = anchor.lines.start..anchor.lines.end
            val still = when {
                atBase == null -> lines.toList()
                atBase.binary || !HunkLines.inOrder(atBase.hunks) -> return@section lost
                else -> lines.mapNotNull { HunkLines.mapLine(it, atBase.hunks) }
            }
            if (still.isEmpty()) return@section kept
            section(diffs.sinceBase(), path) { since ->
                val remain = since == null ||
                    since.newPath != null && !since.binary && HunkLines.inOrder(since.hunks) && still.all { HunkLines.mapLine(it, since.hunks) != null }
                if (remain) kept else lost
            }
        }
    }

    /** What [block] makes of the file that is at [path] on the diff's old side: null when the diff does not change it. */
    private suspend fun section(diff: BitbucketResult<BaseDiff?>, path: String, orRenamedTo: Boolean = false, block: suspend (FileDiff?) -> Checked): Checked = when (diff) {
        is BitbucketResult.Failure -> Checked.Unknown(diff.error)
        is BitbucketResult.Success -> when (val section = diff.value?.of(path, orRenamedTo)) {
            null, BaseDiff.Section.Unusable -> lost
            BaseDiff.Section.Same -> block(null)
            is BaseDiff.Section.Changed -> block(section.file)
            is BaseDiff.Section.Unread -> Checked.Unknown(section.error)
        }
    }

    /** The pull request's commits, newest first, read again when the loaded list does not reach [source] yet. */
    private suspend fun commitsUpTo(session: PullRequestSession, source: String): BitbucketResult<List<Commit>> {
        session.settledLoad(SessionPart.CHANGES)
        suspend fun current(): List<Commit>? =
            session.changes.settled().lastValue?.commits?.takeIf { CommitHashes.sameCommit(it.firstOrNull()?.hash, source) }
        current()?.let { return BitbucketResult.Success(it) }
        session.refresh(setOf(SessionPart.CHANGES), bypassCache = false)
        current()?.let { return BitbucketResult.Success(it) }
        val error = (session.changes.settled() as? LoadingState.Failed)?.error ?: BitbucketError.Unexpected()
        return BitbucketResult.Failure(error)
    }

    private suspend fun apply(store: DraftStoreInternal, draft: Draft, result: RemapResult, source: String) {
        when (result) {
            is RemapResult.Lost -> store.updateAnchorIfUnchanged(draft, draft.anchor, AnchorStatus.NEEDS_ATTENTION, draft.baseCommit)
            is RemapResult.Placed -> {
                val status = if (result.anchor == draft.anchor) draft.anchorStatus else AnchorStatus.REMAPPED
                store.updateAnchorIfUnchanged(draft, result.anchor, status, source)
            }
        }
    }
}
