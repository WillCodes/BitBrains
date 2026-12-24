package org.willcodes.bitbrains.ui.diff

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.willcodes.bitbrains.ui.comment.CommentThreadViewModel
import org.willcodes.bitbrains.ui.comment.CommentViewContext
import org.willcodes.bitbrains.ui.diff.impl.ThreadViews
import javax.swing.JComponent

/** Thread views that follow live updates of their thread, as the diff shows them, for other views of the code. */
internal object LiveThreadViews {
    /**
     * A view of [thread] rebuilt only when what it shows changes ([signature]); expanded replies and bodies shown whole
     * stay so across rebuilds. Built on the UI thread; its coroutines run in [scope].
     */
    fun live(scope: CoroutineScope, thread: StateFlow<CommentThreadViewModel>, context: CommentViewContext): JComponent =
        ThreadViews.live(scope, thread, context)

    /** What a thread view shows: two threads with equal signatures look the same, so a view need not be rebuilt. */
    fun signature(thread: CommentThreadViewModel): List<Any?> = ThreadViews.signature(thread)
}
