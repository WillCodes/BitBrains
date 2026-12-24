package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DataSnapshot
import com.intellij.openapi.actionSystem.UiDataRule
import org.willcodes.bitbrains.git.GitDataKeys

/** Names the pull request to actions run in its diff. */
internal class DiffReviewDataRule : UiDataRule {
    override fun uiDataSnapshot(sink: DataSink, snapshot: DataSnapshot) {
        if (snapshot[GitDataKeys.REVIEW_KEY] != null) return
        val vm = snapshot[DiffDataKeys.DIFF_CONTEXT]?.getUserData(PullRequestDiffKeys.VIEW_MODEL) ?: return
        sink[GitDataKeys.REVIEW_KEY] = vm.session.key
    }
}
