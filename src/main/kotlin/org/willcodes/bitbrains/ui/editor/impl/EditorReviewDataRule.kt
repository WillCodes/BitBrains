package org.willcodes.bitbrains.ui.editor.impl

import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DataSnapshot
import com.intellij.openapi.actionSystem.UiDataRule
import com.intellij.openapi.components.serviceIfCreated
import org.willcodes.bitbrains.git.GitDataKeys

/** Names the pull request to actions run in an editor that shows its review. */
internal class EditorReviewDataRule : UiDataRule {
    override fun uiDataSnapshot(sink: DataSink, snapshot: DataSnapshot) {
        if (snapshot[GitDataKeys.REVIEW_KEY] != null) return
        val editor = snapshot[CommonDataKeys.EDITOR] ?: return
        val key = snapshot[CommonDataKeys.PROJECT]?.serviceIfCreated<EditorReviewService>()?.modelOf(editor)?.key ?: return
        sink[GitDataKeys.REVIEW_KEY] = key
    }
}
