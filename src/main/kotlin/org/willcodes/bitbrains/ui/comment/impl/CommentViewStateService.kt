package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.openapi.components.Service
import org.willcodes.bitbrains.ui.comment.CommentViewState

/**
 * The comment view state shared by every comment view in the IDE, so expanded threads and bodies shown whole stay
 * that way when a view is rebuilt, whichever tool window or editor rebuilds it. An application service; ids include
 * the pull request, so views of different pull requests never share an entry.
 */
@Service(Service.Level.APP)
internal class CommentViewStateService {
    val state: CommentViewState = CommentViewState()
}
