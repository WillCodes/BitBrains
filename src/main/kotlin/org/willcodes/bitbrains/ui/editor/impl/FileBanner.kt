package org.willcodes.bitbrains.ui.editor.impl

import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.editor.UiEditorBundle

/**
 * What an editor shows for its file as a whole: the [warnings] across its top (why the review, the file's text or the
 * comments are not shown) and, above the first line, the threads [listed] for the file and those [waiting] to be
 * placed at a line.
 */
internal data class FileBanner(
    val warnings: List<EditorWarning> = emptyList(),
    val listed: List<CommentThreadViewModel> = emptyList(),
    val waiting: List<CommentThreadViewModel> = emptyList(),
) {
    /** Whether there are threads to show above the first line. */
    val hasThreads: Boolean get() = listed.isNotEmpty() || waiting.isNotEmpty()

    companion object {
        val EMPTY: FileBanner = FileBanner()

        /**
         * Why the review is not shown while the local code relates to the pull request's source commit as [relation],
         * with where the [unsent] comments typed here are kept, offering to update the project.
         */
        fun updateNeeded(relation: HeadRelation, unsent: Int): EditorWarning {
            val reason = when (relation) {
                HeadRelation.BEHIND -> UiEditorBundle.message("update.behind")
                HeadRelation.DIVERGED -> UiEditorBundle.message("update.diverged")
                HeadRelation.SAME, HeadRelation.AHEAD, HeadRelation.UNKNOWN -> UiEditorBundle.message("update.unknown")
            }
            val text = if (unsent > 0) reason + " " + UiEditorBundle.message("update.unsent.kept", unsent) else reason
            return EditorWarning(text, WarningRemedy.UPDATE_PROJECT)
        }

        /**
         * Why the file's text is not shown ([fileProblem]) and why its comments are missing ([commentsProblem], offering
         * to read them again), each worded for display or null.
         */
        fun problems(fileProblem: String?, commentsProblem: String?): List<EditorWarning> = listOfNotNull(
            fileProblem?.let { EditorWarning(it) },
            commentsProblem?.let { EditorWarning(UiEditorBundle.message("comments.failed", it), WarningRemedy.RETRY_COMMENTS) },
        )
    }
}
