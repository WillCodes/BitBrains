package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.codeInsight.completion.CompletionConfidence
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.util.ThreeState
import org.willcodes.bitbrains.ui.comment.MentionOffers

/**
 * Keeps the platform's own completion from starting by itself while a mention is typed in a comment or a task: an
 * editor has one completion list at a time, so it would replace the list of people, and close when it finds nothing.
 */
internal class MentionCompletionConfidence : CompletionConfidence() {
    override fun shouldSkipAutopopup(editor: Editor, contextElement: PsiElement, psiFile: PsiFile, offset: Int): ThreeState =
        if (MentionOffers.keepsOthersOut(editor)) ThreeState.YES else ThreeState.UNSURE
}
