package org.willcodes.bitbrains.ui.comment

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.lookup.LookupEvent
import com.intellij.codeInsight.lookup.LookupFocusDegree
import com.intellij.codeInsight.lookup.LookupListener
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.codeInsight.lookup.impl.LookupImpl
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.ui.ScreenUtil
import com.intellij.ui.awt.RelativePoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.text.OutsideText
import java.awt.Point
import java.awt.Rectangle
import javax.swing.SwingUtilities

/** The `@` completion of an editor of a comment or a task: the platform's completion list over a [MentionSource]. */
internal object MentionOffers {
    /**
     * Offers the people already loaded when `@` is typed: a list that narrows as the user types, and inserts the chosen
     * person's mention in place of the `@`. With [onlyPeople], nothing else is completed by itself in this editor.
     */
    fun attach(scope: CoroutineScope, project: Project, source: MentionSource, editor: Editor, avatars: CommentAvatars, onlyPeople: Boolean = false) {
        val disposable = Disposer.newDisposable("Editor mentions")
        editor.putUserData(ONLY_PEOPLE, onlyPeople)
        // Only the people: no row of tips and settings of code completion under them.
        editor.putUserData(AutoPopupController.SHOW_BOTTOM_PANEL_IN_LOOKUP_UI, false)
        editor.putUserData(AutoPopupController.NO_ADS, true)
        scope.coroutineContext.job.invokeOnCompletion { Disposer.dispose(disposable) }
        var search: Job? = null
        editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                search?.cancel()
                if (source.searchesPeople) search = scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { searchMentions(project, source, editor, avatars) }
                if (event.newFragment.toString() != "@") return
                SwingUtilities.invokeLater { show(project, source, editor, avatars) }
            }
        }, disposable)
    }

    /**
     * Once typing pauses in a mention, asks the server for the people it may name, and shows the list again with those
     * found when the mention is still the one asked for. Runs on the UI thread, waiting without blocking it.
     */
    private suspend fun searchMentions(project: Project, source: MentionSource, editor: Editor, avatars: CommentAvatars) {
        delay(SEARCH_PAUSE_MILLIS)
        fun typed() = if (editor.isDisposed) null else MentionCompletion.query(editor.document.text, editor.caretModel.offset)
        val query = typed()?.takeIf { it.prefix.length >= SEARCH_FROM } ?: return
        if (!source.findPeople(query.prefix) || typed() != query) return
        LookupManager.getInstance(project).hideActiveLookup()
        show(project, source, editor, avatars)
    }

    /**
     * Shows the platform's completion list of the people a mention may name, narrowing as the user types; choosing one
     * writes [MentionSource.mentionInsertion] and a space in place of the `@` and what was typed after it.
     */
    fun show(project: Project, source: MentionSource, editor: Editor, avatars: CommentAvatars) {
        if (editor.isDisposed || LookupManager.getActiveLookup(editor) != null) return
        val caret = editor.caretModel.offset
        val query = MentionCompletion.query(editor.document.text, caret) ?: return
        val people = source.mentionPeople()
        if (people.isEmpty()) return
        val items = people.map { user -> mentionItem(user, avatars) }
        val lookup = LookupManager.getInstance(project).showLookup(editor, items.toTypedArray(), query.prefix) ?: return
        // Enter and Tab choose a person; a space after a lone "@" is only a space.
        (lookup as? LookupImpl)?.lookupFocusDegree = LookupFocusDegree.SEMI_FOCUSED
        val at = editor.document.createRangeMarker(query.start, query.start + 1)
        (lookup as? LookupImpl)?.let { lineUp(it, editor, at) }
        lookup.addLookupListener(object : LookupListener {
            override fun uiRefreshed() {
                (lookup as? LookupImpl)?.let { lineUp(it, editor, at) }
            }

            override fun itemSelected(event: LookupEvent) {
                val user = event.item?.`object` as? User
                if (user != null) writeMention(project, source, editor, at.takeIf { it.isValid }?.startOffset, user)
                at.dispose()
            }

            override fun lookupCanceled(event: LookupEvent) = at.dispose()
        })
    }

    /**
     * Moves [lookup] sideways so its left edge is at the `@` at [at]: of itself it has the names, after their avatars,
     * under the text being typed. The height it is at stays.
     */
    private fun lineUp(lookup: LookupImpl, editor: Editor, at: RangeMarker) {
        val list = lookup.component
        if (editor.isDisposed || !at.isValid || !lookup.isVisible || !list.isShowing || !editor.contentComponent.isShowing) return
        val sign = editor.offsetToXY(at.startOffset).also { SwingUtilities.convertPointToScreen(it, editor.contentComponent) }
        val now = list.locationOnScreen
        val shift = leftEdge(sign.x, list.width, ScreenUtil.getScreenRectangle(sign)) - now.x
        if (shift == 0) return
        // A list in a window of its own is moved with that window, which may have a border around it.
        val moved = if (lookup.isRealPopup) SwingUtilities.getWindowAncestor(list)?.locationOnScreen ?: return else now
        lookup.setLocation(RelativePoint(Point(moved.x + shift, moved.y)))
    }

    /** Where a list [width] wide starts for an `@` at [sign]: there, or as far left as it takes to be whole on [screen]. */
    fun leftEdge(sign: Int, width: Int, screen: Rectangle): Int = minOf(sign, screen.x + screen.width - width).coerceAtLeast(screen.x)

    /**
     * Whether [editor] keeps other completion from starting by itself now: one that offers people does so while a
     * mention is typed, one that offers only people always.
     */
    fun keepsOthersOut(editor: Editor): Boolean {
        val onlyPeople = editor.getUserData(ONLY_PEOPLE) ?: return false
        return onlyPeople || MentionCompletion.query(editor.document.text, editor.caretModel.offset) != null
    }

    /** Replaces the `@` at [at] and what follows it up to the caret with [user]'s mention and a space. */
    private fun writeMention(project: Project, source: MentionSource, editor: Editor, at: Int?, user: User) {
        if (editor.isDisposed || at == null) return
        val document = editor.document
        val end = editor.caretModel.offset
        if (end <= at || document.charsSequence.getOrNull(at) != '@') return
        val inserted = source.mentionInsertion(user, document.charsSequence.removeRange(at, end).toString()) + " "
        WriteCommandAction.runWriteCommandAction(project) {
            // Only the mention is replaced, so the rest of the text, its undo history and markers stay.
            document.replaceString(at, end, inserted)
            editor.caretModel.moveToOffset(at + inserted.length)
        }
    }

    private fun mentionItem(user: User, avatars: CommentAvatars): LookupElement {
        val name = OutsideText.line(user.displayName).trim().take(MAX_NAME)
        val nickname = OutsideText.line(user.nickname.orEmpty()).trim().take(MAX_NAME)
        val words = name.split(' ', '-', '.', '_').filter { it.isNotEmpty() && it != name }
        // Matched ignoring case, on the name, each of its words and the nickname; what is written is set on choosing.
        return LookupElementBuilder.create(user, name)
            .withLookupStrings(words + listOfNotNull(nickname.takeIf { it.isNotEmpty() }))
            .withCaseSensitivity(false)
            .withIcon(avatars.icon(user, MENTION_AVATAR_SIZE))
            .withTypeText(nickname.takeIf { it.isNotEmpty() && !it.equals(name, ignoreCase = true) })
    }

    /** How a person is listed for a mention: display name and nickname, as one line shown literally. */
    fun mentionLabel(user: User): String {
        val name = OutsideText.line(user.displayName).trim().take(MAX_NAME)
        val nickname = OutsideText.line(user.nickname.orEmpty()).trim().take(MAX_NAME)
        return if (nickname.isEmpty() || nickname.equals(name, ignoreCase = true)) name else "$name ($nickname)"
    }

    /** Set on an editor that offers people: whether it completes nothing else by itself. */
    private val ONLY_PEOPLE = Key.create<Boolean>("BitBrains.CompletesOnlyPeople")

    /** How long typing pauses before the server is asked for people, and from how many letters on. */
    private const val SEARCH_PAUSE_MILLIS = 300L
    private const val SEARCH_FROM = 2

    private const val MENTION_AVATAR_SIZE = 16
    private const val MAX_NAME = 60
}
