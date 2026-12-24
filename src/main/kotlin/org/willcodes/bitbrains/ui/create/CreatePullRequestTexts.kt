package org.willcodes.bitbrains.ui.create

import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.comment.fullTextTooltip
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.labelText

/**
 * The texts of the create view. Branch names, user names, titles and commit subjects come from outside the IDE:
 * each is shown literally (one line, never read as markup), whatever characters it holds.
 */
internal object CreatePullRequestTexts {
    /** [user]'s name as the whole text of a label. */
    fun user(user: User): String = labelText(userName(user))

    /** [user]'s name as one line of plain text, for renderers that append text literally: the nickname when there is no name. */
    fun userName(user: User): String = OutsideText.line(user.displayName.ifBlank { plainText(user.nickname) })

    /** A line of outside text, such as a commit subject or a pull request title, as the whole text of a label. */
    fun line(text: String): String = labelText(OutsideText.line(text))

    /** Why creating is not possible, or null for a reason the view shows elsewhere. */
    @Nls
    fun problem(problem: CreateProblem): String? = when (problem) {
        CreateProblem.LOADING -> null
        CreateProblem.NO_SOURCE -> UiCreateBundle.message("problem.no.source")
        CreateProblem.SOURCE_NOT_PUSHED -> UiCreateBundle.message("problem.not.pushed")
        CreateProblem.NO_TARGET -> UiCreateBundle.message("problem.no.target")
        CreateProblem.SAME_BRANCH -> UiCreateBundle.message("problem.same.branch")
        CreateProblem.NO_TITLE -> UiCreateBundle.message("problem.no.title")
        CreateProblem.ALREADY_EXISTS -> UiCreateBundle.message("problem.exists")
        CreateProblem.EXISTING_UNKNOWN -> UiCreateBundle.message("problem.existing.unknown")
    }

    /** What the view says about the source branch, or null when there is nothing to say. Plain text. */
    @Nls
    fun sourceStatus(status: SourceStatus): String? = when (status) {
        SourceStatus.Unknown -> UiCreateBundle.message("source.reading")
        SourceStatus.NoBranch -> UiCreateBundle.message("source.none")
        SourceStatus.Pushed -> null
        is SourceStatus.NotPushed -> UiCreateBundle.message("source.not.pushed", OutsideText.line(status.branch.name))
        is SourceStatus.Differs -> UiCreateBundle.message("source.differs", OutsideText.line(status.branch.name))
    }

    /** [sourceStatus] in full for a tooltip, with what pushing the branch does where it has to be pushed. */
    fun sourceStatusTooltip(status: SourceStatus): String? = fullTextTooltip(
        sourceStatus(status).orEmpty(),
        if (status is SourceStatus.NotPushed) UiCreateBundle.message("source.not.pushed.details") else null,
    )
}
