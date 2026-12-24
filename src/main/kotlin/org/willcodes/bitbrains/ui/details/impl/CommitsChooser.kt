package org.willcodes.bitbrains.ui.details.impl

import com.intellij.icons.AllIcons
import com.intellij.openapi.util.IconLoader
import com.intellij.util.ui.InlineIconButton
import java.awt.event.ActionListener
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.core.model.CommitHashes
import org.willcodes.bitbrains.ui.details.CommitRow
import org.willcodes.bitbrains.ui.details.CommitSelection
import org.willcodes.bitbrains.ui.details.LastReviewOffer
import org.willcodes.bitbrains.ui.details.PullRequestDetailsViewModel
import org.willcodes.bitbrains.ui.details.UiDetailsBundle
import org.willcodes.bitbrains.ui.list.FilterChooser
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import java.util.Date
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/** One choice of the commit chooser: all the pull request's commits, the changes since the last review, or one commit by its index. */
internal sealed interface CommitChoice {
    data class All(val count: Int) : CommitChoice

    data class One(val index: Int, val row: CommitRow) : CommitChoice

    /** The changes pushed after the user's last review. */
    data class SinceLastReview(val offer: LastReviewOffer) : CommitChoice
}

/**
 * The line above the changed files that says which commits they come from: "Changes from" and a drop-down link that
 * opens a searchable chooser of all commits, the changes since the user's last review (when it is known and the source
 * moved on since) or one commit, and, while one commit is shown, buttons to the previous and next commit.
 */
internal object CommitsChooser {
    fun create(cs: CoroutineScope, model: CommitsModel, vm: PullRequestDetailsViewModel): JComponent {
        val link = ActionLink("").withHtmlDisabled().apply { setDropDownLinkIcon() }
        link.addActionListener {
            val choices = choices(model.reviewCommits.value, vm.lastReview.value)
            val chooser = chooser(choices, model.selectedCommitIndex.value, isSinceReview(vm.commitSelection.value, vm.lastReview.value))
            cs.launch {
                when (val chosen = FilterChooser.show(RelativePoint.getSouthWestOf(link), chooser)) {
                    is CommitChoice.All -> model.selectCommit(-1)
                    is CommitChoice.One -> model.selectCommit(chosen.index)
                    is CommitChoice.SinceLastReview -> vm.selectCommit(CommitSelection.Since(chosen.offer.commit))
                    null -> Unit
                }
            }
        }
        // Buttons that show the pointer over them and are drawn greyed out when there is no commit that way.
        val previous = InlineIconButton(AllIcons.Chooser.Top, disabledIcon = IconLoader.getDisabledIcon(AllIcons.Chooser.Top)).apply {
            tooltip = UiDetailsBundle.message("commits.previous")
            accessibleContext?.accessibleName = tooltip
            withBackgroundHover = true
            actionListener = ActionListener { model.selectPreviousCommit() }
        }
        val next = InlineIconButton(AllIcons.Chooser.Bottom, disabledIcon = IconLoader.getDisabledIcon(AllIcons.Chooser.Bottom)).apply {
            tooltip = UiDetailsBundle.message("commits.next")
            accessibleContext?.accessibleName = tooltip
            withBackgroundHover = true
            actionListener = ActionListener { model.selectNextCommit() }
        }
        val gone = JBLabel(UiDetailsBundle.message("commits.since.review.gone")).apply {
            foreground = UIUtil.getContextHelpForeground()
            isVisible = false
        }
        cs.bind(vm.lastReviewGone) { gone.isVisible = it }
        val shown = combine(model.reviewCommits, model.selectedCommitIndex, vm.commitSelection, vm.lastReview) { commits, index, selection, review ->
            Triple(commits, index, isSinceReview(selection, review))
        }
        cs.bind(shown) { (commits, index, sinceReview) ->
            link.text = linkText(commits, index, sinceReview)
            val one = index in commits.indices
            previous.isVisible = one
            next.isVisible = one
            previous.isEnabled = one && index > 0
            next.isEnabled = one && index < commits.lastIndex
        }
        return JPanel(HorizontalLayout(4, SwingConstants.CENTER)).apply {
            isOpaque = false
            add(JBLabel(UiDetailsBundle.message("commits.changes.from")))
            add(link)
            add(previous)
            add(next)
            add(gone)
        }
    }

    /** True when [selection] shows the changes since the last review [review]. */
    fun isSinceReview(selection: CommitSelection, review: LastReviewOffer?): Boolean =
        selection is CommitSelection.Since && review != null && CommitHashes.sameCommit(selection.hash, review.commit)

    /** What the drop-down link says: the changes since the last review, how many commits, or the short hash of the one shown. */
    @Nls
    fun linkText(commits: List<CommitRow>, index: Int, sinceReview: Boolean = false): String = when {
        sinceReview -> UiDetailsBundle.message("commits.since.review.link")
        else -> commits.getOrNull(index)?.shortHash ?: UiDetailsBundle.message("commits.count", commits.size)
    }

    /**
     * All commits first, then the changes since the last review [review] when the source moved on since it, then each
     * commit, newest last as the pull request lists them.
     */
    fun choices(commits: List<CommitRow>, review: LastReviewOffer? = null): List<CommitChoice> =
        listOf(CommitChoice.All(commits.size)) +
            listOfNotNull(review?.takeIf { it.hasChanges }?.let { CommitChoice.SinceLastReview(it) }) +
            commits.mapIndexed { index, row -> CommitChoice.One(index, row) }

    /**
     * The chooser over [choices]; the choice shown is checked and selected: the changes since the last review when
     * [sinceReview], otherwise commit [selectedIndex], or all commits.
     */
    fun chooser(choices: List<CommitChoice>, selectedIndex: Int, sinceReview: Boolean = false): FilterChooser<CommitChoice> = FilterChooser(
        name = UiDetailsBundle.message("commits.chooser.name"),
        items = choices,
        text = ::choiceText,
        searchText = { choice -> if (choice is CommitChoice.One) listOf(choice.row.summary, choice.row.hash, choice.row.author).joinToString(" ") else choiceText(choice) },
        detail = { choice ->
            when (choice) {
                is CommitChoice.One -> detailText(choice.row)
                is CommitChoice.SinceLastReview -> UiDetailsBundle.message("commits.since.review.detail", DateFormatUtil.formatPrettyDateTime(Date.from(choice.offer.at)))
                is CommitChoice.All -> null
            }
        },
        isCurrent = { choice ->
            when (choice) {
                is CommitChoice.One -> !sinceReview && choice.index == selectedIndex
                is CommitChoice.SinceLastReview -> sinceReview
                is CommitChoice.All -> !sinceReview && selectedIndex !in 0 until choices.count { it is CommitChoice.One }
            }
        },
    )

    @Nls
    private fun choiceText(choice: CommitChoice): String = when (choice) {
        is CommitChoice.All -> UiDetailsBundle.message("commits.all", choice.count)
        is CommitChoice.One -> choice.row.summary.ifBlank { choice.row.shortHash }
        is CommitChoice.SinceLastReview -> UiDetailsBundle.message("commits.since.review", choice.offer.shortHash)
    }

    /** The short hash, author and date of [row], shown greyed after its summary; the author is shown literally. */
    @Nls
    private fun detailText(row: CommitRow): String =
        UiDetailsBundle.message("commits.detail", row.shortHash, row.author, DateFormatUtil.formatPrettyDateTime(Date.from(row.date)))
}
