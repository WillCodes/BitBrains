package org.willcodes.bitbrains.ui.comment

import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.drafts.DraftStore
import org.willcodes.bitbrains.ui.comment.impl.SuggestionActions
import org.willcodes.bitbrains.ui.comment.impl.CombinedCommentActions
import org.willcodes.bitbrains.ui.comment.impl.CommentEditorComponent
import org.willcodes.bitbrains.ui.comment.impl.CommentWritingActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.willcodes.bitbrains.core.settings.BitBrainsSettings
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.ui.comment.impl.CommentComponentsImpl
import org.willcodes.bitbrains.ui.comment.impl.CommentImageService
import org.willcodes.bitbrains.ui.comment.impl.CommentViewStateService
import javax.swing.JComponent

/**
 * The places in comment and thread views where owners add controls. Those of a comment's header come first, in the
 * order they show there, which is the same on every comment and draft whatever its state: [EDIT], [DELETE], [ADD_TASK],
 * [PUBLISH] and [MORE], shown while the pointer is over the comment, then [RESOLVE], for the whole thread and always
 * shown, at the right end of its first comment's header. [BELOW_BODY] is below each comment's body (for rows that
 * belong to that one comment, such as its tasks): as wide as a field, so what is not one leaves
 * [CommentLook.FIELD_FRAME] free at both sides to line up with the text. [REPLY] is below a thread. All are empty unless
 * a [CommentActions] fills them.
 */
internal enum class CommentActionSlot {
    EDIT, DELETE, ADD_TASK, PUBLISH, MORE, RESOLVE, BELOW_BODY, REPLY;

    companion object {
        /** The controls of a comment's header, in order, without the thread's own. */
        val HEADER: List<CommentActionSlot> = listOf(EDIT, DELETE, ADD_TASK, PUBLISH, MORE)
    }
}

/**
 * Adds controls to the comment action slots of every view that writes comments ([CommentComponents.writingActions]),
 * next to the comment writing controls. Registered by other components.
 */
internal interface CommentActionsContributor {
    /** The controls to add for the pull request [writing] writes on, or null for none. */
    fun actions(project: Project, writing: CommentWriting): CommentActions?

    companion object {
        val EP_NAME: ExtensionPointName<CommentActionsContributor> = ExtensionPointName("org.willcodes.BitBrains.commentActions")
    }
}

/** What can be done with one comment, or with its thread. */
internal enum class CommentOperation { REPLY, EDIT, DELETE, RESOLVE, REOPEN, PUBLISH, ADD_TASK }

/** The comment the keyboard focus is in, as its view shows it, and what can be done with it. */
internal class CommentInView(
    private val actions: CommentActions,
    private val scope: CoroutineScope,
    val thread: CommentThreadViewModel?,
    val comment: CommentViewModel,
) {
    /** Does [operation], or null when it cannot be done now. */
    fun operation(operation: CommentOperation): (() -> Unit)? = actions.operation(operation, scope, thread, comment)
}

/** Data the comment actions read from their context. */
internal object CommentDataKeys {
    /** The comment the focus is in; on a thread's own controls, the thread's first comment. */
    val COMMENT: DataKey<CommentInView> = DataKey.create("BitBrains.CommentInView")

    /** The comment controls of a view that also takes new comments on the pull request. */
    val ACTIONS: DataKey<CommentActions> = DataKey.create("BitBrains.CommentActions")
}

/** Supplies the controls for [CommentActionSlot]s; the views stay read-only without one. */
internal fun interface CommentActions {
    /**
     * The control for [slot], or null for none. [thread] is the thread being shown, if any; [comment] is the comment
     * for the slots of one comment, and the root comment for those of the thread.
     */
    fun create(slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent?

    /** Like the other [create], for controls that follow state in [scope] (the view's, ending when it is rebuilt). */
    fun create(scope: CoroutineScope, slot: CommentActionSlot, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? =
        create(slot, thread, comment)

    /**
     * The control for [CommentActionSlot.REPLY] of [thread] with [source], a link to what the thread is about, always in
     * view in it at one place, whether an editor is open or not; null (the default) when these have none of their own.
     */
    fun reply(scope: CoroutineScope, thread: CommentThreadViewModel, source: JComponent): JComponent? = null

    /**
     * Whether [comment] is being edited, for actions that edit comments in place; null (the default) when they never
     * do, and the body is shown as it is.
     */
    fun editing(comment: CommentViewModel): Flow<Boolean>? = null

    /** The editor shown in place of [comment]'s body while [editing] says so; its coroutines run in [scope]. */
    fun editor(scope: CoroutineScope, thread: CommentThreadViewModel?, comment: CommentViewModel): JComponent? = null

    /**
     * Does [operation] on [comment] (or [thread]) as its control would, for actions run by a shortcut or by name; null
     * when it cannot be done now. [scope] is the comment's view, which takes the focus of an editor this opens.
     */
    fun operation(operation: CommentOperation, scope: CoroutineScope, thread: CommentThreadViewModel?, comment: CommentViewModel): (() -> Unit)? = null

    /** Reads the lines of code a suggestion in [comment] replaces, for its body to show them; null when it holds none, or none known. */
    fun replacedLines(thread: CommentThreadViewModel?, comment: CommentViewModel): (suspend () -> String?)? = null

    /** Opens the editor of a new comment on the pull request; null when none can be written now. */
    fun newComment(): (() -> Unit)? = null

    companion object {
        val NONE: CommentActions = CommentActions { _, _, _ -> null }
    }
}

/**
 * What the comment views need besides the view models. [state] remembers which threads the user expanded, which
 * bodies they showed whole and which images on other hosts they chose to show, so views rebuilt with new view models
 * (after a live update) open the same way. [alwaysLoadOtherHostImages] tells whether images on hosts other than
 * Bitbucket's load without being asked for; while it is false, nothing is fetched from those hosts until the user
 * asks for an image; [ownImages] tells which are on the account's own server. With [loadsImages] false no image is asked for at all (for text not yet sent).
 */
internal class CommentViewContext(
    val avatars: CommentAvatars = CommentAvatars.INITIALS,
    val images: CommentImageLoader,
    val time: CommentTimeFormatter = CommentTimeFormatter(),
    val actions: CommentActions = CommentActions.NONE,
    val state: CommentViewState = CommentViewState(),
    val alwaysLoadOtherHostImages: Flow<Boolean> = flowOf(false),
    val loadsImages: Boolean = true,
    val ownImages: OwnImages = OwnImages.CLOUD,
) {
    /** This context with [actions] in place of its own. */
    fun withActions(actions: CommentActions): CommentViewContext =
        CommentViewContext(avatars, images, time, actions, state, alwaysLoadOtherHostImages, loadsImages, ownImages)

    companion object {
        /**
         * The application's image loader, avatar pictures, view state and setting for images on other hosts, the
         * system clock and no actions. Images on the server of [account] count as its own; Cloud's without one.
         */
        fun default(actions: CommentActions = CommentActions.NONE, account: AccountId? = null): CommentViewContext =
            CommentViewContext(
                avatars = CommentAvatars.PICTURES,
                images = service<CommentImageService>().loader,
                actions = actions,
                state = service<CommentViewStateService>().state,
                alwaysLoadOtherHostImages = BitBrainsSettings.getInstance().stateFlow.map { it.loadImagesFromOtherHosts },
                ownImages = account?.let { service<AccountRegistry>().find(it) }?.let { OwnImages.of(it.server) } ?: OwnImages.CLOUD,
            )
    }
}

/**
 * Swing views of comments for the timeline, the diff and the editor, built on the review framework's chat-item
 * layout. Views are created on the UI thread and live as long as [scope] does; image loading and updates run in it.
 * Emoji reactions are not shown anywhere: Bitbucket has none.
 */
internal object CommentComponents {
    /**
     * One comment: avatar, author, relative time (absolute in the tooltip), an edited marker, the marker slot (draft,
     * Bitbucket draft, agent), the [CommentActionSlot.HEADER] slots, and the rendered body,
     * or a placeholder for a deleted comment. [thread] is passed to the action slots.
     */
    fun comment(scope: CoroutineScope, comment: CommentViewModel, context: CommentViewContext, thread: CommentThreadViewModel? = null): JComponent =
        CommentComponentsImpl.comment(scope, comment, context, thread, reply = false)

    /**
     * A thread: its status line (outdated), the root comment with the
     * [CommentActionSlot.RESOLVE] slot at the end of its header, the replies indented below it (a long thread collapsed
     * behind "show n more"), who resolved it, and the [CommentActionSlot.REPLY] slot. [statusTrailing], when given, sits at the right end of the status line (which is
     * then shown even when the thread has no status). [source], a link to what the thread is about, is always in view at
     * the left end of the row under the reply field, before the editor's own controls while one is open.
     */
    fun thread(
        scope: CoroutineScope,
        thread: CommentThreadViewModel,
        context: CommentViewContext,
        statusTrailing: JComponent? = null,
        source: JComponent? = null,
    ): JComponent = CommentComponentsImpl.thread(scope, thread, context, statusTrailing, source)

    /**
     * [thread] folded to one line: the avatar and name of who started it, where it is ([location], secondary text;
     * from outside, shown literally), the first words of its first comment (shortened with an ellipsis when the line is
     * narrow), its states ("Resolved", "Outdated"), its reply count and an unfold arrow at the end. A click on the
     * line, or on the arrow (also with Enter or Space while it has the focus), calls [expand]. The avatar sits where a
     * whole comment's avatar sits.
     */
    fun foldedThread(thread: CommentThreadViewModel, context: CommentViewContext, location: String? = null, expand: () -> Unit): JComponent =
        CommentComponentsImpl.folded(thread, context, location, expand)

    /** A small fold arrow that calls [fold], for the header of a thread that can be folded to one line. */
    fun foldControl(fold: () -> Unit): JComponent = CommentComponentsImpl.foldControl(fold)

    /**
     * A comment editor for [editor]: the markdown field (Escape cancels at once, asking nothing), under it at the
     * right "Cancel" and the buttons, the main action last, a preview that fetches nothing, `@`
     * completion from the people already loaded, the text shown as a comment marked "Sending" while it is sent, and a
     * failure under the kept text with "Try Again".
     * [author] is who is writing, for the sending view. It takes the focus on requests from [focusOwner] only (the code
     * that opened the editor in this view), or on any when null.
     */
    fun editor(
        scope: CoroutineScope,
        project: Project,
        editor: CommentEditorViewModel,
        author: User?,
        avatars: CommentAvatars = CommentAvatars.PICTURES,
        focusOwner: Any? = null,
    ): JComponent = CommentEditorComponent.create(scope, project, editor, avatars, author, focusOwner = focusOwner)

    /**
     * The controls [writing] offers in the comment action slots, as icons ([IconControls]): edit and delete (or discard) on the
     * comments the user may change, publish on drafts, resolve or reopen on threads (at the end of the first comment's
     * header, always shown), and the reply field at the end of each thread. Edits happen in place of the comment's body. Controls the
     * pull request's state rules out are disabled with the reason as their tooltip; deleting asks once. The controls of
     * every registered [CommentActionsContributor] follow these in each slot.
     */
    fun writingActions(project: Project, writing: CommentWriting, avatars: CommentAvatars = CommentAvatars.PICTURES): CommentActions =
        CombinedCommentActions.of(
            CommentWritingActions(project, writing, avatars),
            listOf(suggestionActions(project, writing.key)) + CombinedCommentActions.contributed { contributor -> contributor.actions(project, writing) },
        )

    /**
     * "Apply locally" below each comment holding a code suggestion on new lines of the pull request [key]; the code the
     * comment was written on is read through the pull request's session.
     */
    private fun suggestionActions(project: Project, key: ReviewKey): CommentActions = SuggestionActions.of(
        project,
        key.pr,
        became = { draft -> service<DraftStore>().resolve(key.account, draft) },
    ) { revision, path -> project.service<PullRequestSessions>().withSession(key) { it.fileContent(revision, path) } }

    /**
     * [component], a comment editor shown below a line of code, with space around it, so the field and its buttons
     * keep clear of the inlay's edges.
     */
    fun inEditorInlay(component: JComponent): JComponent = javax.swing.JPanel(java.awt.BorderLayout()).apply {
        isOpaque = false
        border = com.intellij.util.ui.JBUI.Borders.empty(INLAY_PADDING)
        add(component, java.awt.BorderLayout.CENTER)
    }

    private const val INLAY_PADDING = 12

    /**
     * A field inviting a new comment on the pull request itself, which opens the editor for it when clicked, or on Enter
     * or Space once focused; the editor while it is open. Nothing while the pull request is closed.
     */
    fun newCommentField(scope: CoroutineScope, project: Project, writing: CommentWriting, avatars: CommentAvatars = CommentAvatars.PICTURES): JComponent =
        CommentWritingActions(project, writing, avatars).newCommentField(scope)

    /**
     * The editors holding changed text of comments and drafts that are gone ([CommentWriting.orphaned]), each saying so,
     * for the user to copy the text and close it; hidden while there are none.
     */
    fun orphanedEditors(scope: CoroutineScope, project: Project, writing: CommentWriting, avatars: CommentAvatars = CommentAvatars.PICTURES): JComponent =
        CommentWritingActions(project, writing, avatars).orphanedEditors(scope)

    /** A one-line summary of a thread for gutters and lists: participants, comment count, state; the start of its text as tooltip. */
    fun threadSummary(summary: CommentThreadSummary, context: CommentViewContext): JComponent =
        CommentComponentsImpl.summary(summary, context)

    /**
     * A rendered markdown body on its own, with "show more" for a long one; for descriptions and other bodies. Images
     * on hosts other than Bitbucket's show a placeholder with a link that loads that one image. When
     * [key] is given (the id of what the body belongs to, for example the pull request's for its description), a body shown whole stays whole when
     * the view is rebuilt. [onRendered] is called on the UI thread each time the body has been put on show: until the first
     * time it is empty.
     */
    fun body(
        scope: CoroutineScope,
        markdown: String,
        mentions: MentionDirectory,
        context: CommentViewContext,
        key: EntityId? = null,
        onRendered: () -> Unit = {},
    ): JComponent = CommentComponentsImpl.body(scope, markdown, mentions, context, key, onRendered = onRendered)

    /**
     * The client property on the text pane of a body built with a key: the key's [EntityId.asString], so what the body
     * shows can be told apart from other text near it (find marks a comment's words only in its own body).
     */
    const val BODY_OF: String = "BitBrains.CommentBodyOf"
}
