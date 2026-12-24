package org.willcodes.bitbrains.ui.review.impl

import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.SessionPart
import org.willcodes.bitbrains.core.data.loaded
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.FileContent
import org.willcodes.bitbrains.ui.diff.PullRequestFileText
import org.willcodes.bitbrains.ui.diff.PullRequestFileTexts
import org.willcodes.bitbrains.ui.review.UiReviewBundle

/**
 * Reads the code a draft is on through the pull request's session. The new side is the file at the draft's commit.
 * The old side is the pull request's own old text of the file (the merge base), which is known only for the current
 * source commit, so it is shown only while the draft is on that commit.
 */
internal object SessionCodeReader : DraftCodeReader {
    override suspend fun read(session: PullRequestSession, anchor: CommentAnchor, revision: String?): CodeRead {
        val head = session.details.value.lastValue?.source?.commitHash
        val commit = revision ?: head ?: return CodeRead.Unavailable(UiReviewBundle.message("triage.code.no.commit"))
        return when (anchor.side) {
            DiffSide.NEW -> when (val result = session.fileContent(commit, anchor.path)) {
                is BitbucketResult.Success -> when (val content = result.value) {
                    is FileContent.Text -> CodeRead.Text(content.text.replace("\r\n", "\n").replace('\r', '\n'))
                    FileContent.Binary -> CodeRead.Unavailable(UiReviewBundle.message("triage.code.binary"))
                    is FileContent.TooLarge -> CodeRead.Unavailable(UiReviewBundle.message("triage.code.too.large"))
                }
                is BitbucketResult.Failure ->
                    if (result.error is BitbucketError.NotFound) CodeRead.Unavailable(UiReviewBundle.message("triage.code.not.there"))
                    else CodeRead.Failed(ErrorText.message(result.error), ErrorText.details(result.error))
            }
            DiffSide.OLD -> oldSide(session, anchor, commit, head)
        }
    }

    private suspend fun oldSide(session: PullRequestSession, anchor: CommentAnchor, commit: String, head: String?): CodeRead {
        if (head == null || !CommitHashes.sameCommit(head, commit)) return CodeRead.Unavailable(UiReviewBundle.message("triage.code.old.side"))
        session.loaded(SessionPart.CHANGES)
        val file = session.changes.value.lastValue?.files?.firstOrNull { it.oldPath == anchor.path || it.newPath == anchor.path }
            ?: return CodeRead.Unavailable(UiReviewBundle.message("triage.code.not.changed"))
        return when (val text = PullRequestFileTexts.load(session, file, head) { session.details.value.lastValue?.destination?.commitHash }) {
            is PullRequestFileText.Read -> CodeRead.Text(text.before)
            PullRequestFileText.Binary -> CodeRead.Unavailable(UiReviewBundle.message("triage.code.binary"))
            PullRequestFileText.TooLarge -> CodeRead.Unavailable(UiReviewBundle.message("triage.code.too.large"))
            PullRequestFileText.Mismatch, PullRequestFileText.Unavailable -> CodeRead.Unavailable(UiReviewBundle.message("triage.code.not.changed"))
            is PullRequestFileText.Failed -> CodeRead.Failed(ErrorText.message(text.error), ErrorText.details(text.error))
        }
    }
}
