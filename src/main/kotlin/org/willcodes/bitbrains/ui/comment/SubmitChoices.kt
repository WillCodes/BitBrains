package org.willcodes.bitbrains.ui.comment

/** What an editor writes, as its buttons name it. */
internal enum class WrittenKind { COMMENT, REPLY, TASK }

/**
 * The ways an editor of a comment, reply or task can send its text and what its buttons say, for every place that has
 * one. The first way is the editor's main button; the other, if any, is offered beside it. With drafts first the main
 * button keeps the text as a draft and the other sends it now; otherwise the main button sends and the other keeps it.
 */
internal object SubmitChoices {
    /** The ways a new comment, reply or task can be sent. */
    fun ofNew(draftsFirst: Boolean): List<SubmitMode> =
        if (draftsFirst) listOf(SubmitMode.DRAFT, SubmitMode.POST) else listOf(SubmitMode.POST, SubmitMode.DRAFT)

    /** The one way for something new on a draft, which can only wait with it. */
    fun ofNewOnDraft(): List<SubmitMode> = listOf(SubmitMode.DRAFT)

    /** The ways a draft's changed text can go; it can be sent now unless [waits] for another draft. None is only saving. */
    fun ofDraftEdit(draftsFirst: Boolean, waits: Boolean): List<SubmitMode> = when {
        !draftsFirst -> ofEdit()
        waits -> listOf(SubmitMode.DRAFT)
        else -> ofNew(draftsFirst = true)
    }

    /** Something on Bitbucket already is only saved. */
    fun ofEdit(): List<SubmitMode> = emptyList()

    /** What the button that sends [kind] as [mode], one of [modes], says; null is saving an edit. */
    fun label(kind: WrittenKind, modes: List<SubmitMode>, mode: SubmitMode?): String {
        val now = modes.firstOrNull() == SubmitMode.DRAFT
        return UiCommentBundle.message(
            when (mode) {
                null -> "editor.save"
                SubmitMode.DRAFT -> "editor.save.draft"
                SubmitMode.POST -> when (kind) {
                    WrittenKind.COMMENT -> if (now) "editor.comment.now" else "editor.comment"
                    WrittenKind.REPLY -> if (now) "editor.reply.now" else "editor.reply"
                    WrittenKind.TASK -> if (now) "editor.task.now" else "editor.task"
                }
            },
        )
    }
}
