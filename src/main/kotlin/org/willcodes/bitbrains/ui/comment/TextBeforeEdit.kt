package org.willcodes.bitbrains.ui.comment

import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.BitbucketResult
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import javax.swing.JComponent

/**
 * The text a user knows a comment (or a task that is one) to have while editing it: [known] is what the edit began from,
 * and once told that it changed elsewhere, exactly the text shown then. An edit is only ever sent as a change of that,
 * so a text the user has not seen is never replaced.
 */
internal class TextBeforeEdit(begun: String) {
    @Volatile
    var known: String = begun
        private set

    /**
     * After [error] refused the edit of comment [commentId]: the text the comment has now, to show to the user, which
     * counts as known from here on; null when it was refused for another reason, or that text cannot be read.
     */
    suspend fun changedTo(session: PullRequestSession, commentId: Long, error: BitbucketError): String? {
        if (error !is BitbucketError.Conflict || !session.capabilities.tasksAreComments) return null
        val now = (session.commentText(commentId) as? BitbucketResult.Success)?.value ?: return null
        if (now == known) return null
        known = now
        return now
    }

    companion object {
        private const val MOST_ROWS = 6

        /** The [newer] text, from outside, literally, a few lines high; a longer one scrolls. */
        fun shown(newer: String): JComponent {
            val text = OutsideText.block(newer)
            val area = JBTextArea(text).withHtmlDisabled().apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                isOpaque = false
                rows = text.lines().size.coerceIn(1, MOST_ROWS)
                columns = COLUMNS
            }
            return JBScrollPane(area).apply {
                border = JBUI.Borders.empty()
                isOpaque = false
                viewport.isOpaque = false
            }
        }

        private const val COLUMNS = 40
    }
}
