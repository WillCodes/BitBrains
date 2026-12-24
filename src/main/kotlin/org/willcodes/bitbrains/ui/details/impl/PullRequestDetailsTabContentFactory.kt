package org.willcodes.bitbrains.ui.details.impl

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import com.intellij.ui.components.panels.Wrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.data.PullRequestSession
import org.willcodes.bitbrains.core.data.PullRequestSessions
import org.willcodes.bitbrains.core.data.SessionHolder
import org.willcodes.bitbrains.core.data.supervisedChildScope
import org.willcodes.bitbrains.core.data.usable
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.model.LoggedFailure
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.ui.details.ChangedFileMarkers
import org.willcodes.bitbrains.ui.details.ChangedFileMarkersProvider
import org.willcodes.bitbrains.ui.details.DetailsSlotContext
import org.willcodes.bitbrains.ui.details.PullRequestCommentOpener
import org.willcodes.bitbrains.ui.details.PullRequestDiffOpener
import org.willcodes.bitbrains.ui.toolwindow.PullRequestTabContentFactory
import org.willcodes.bitbrains.ui.toolwindow.PullRequestTabViewModel
import javax.swing.JComponent

/**
 * The content of a pull request tab: the details view. The tab holds the pull request's session for as long as it
 * is open, through a [SessionHolder]; closing the tab cancels [CoroutineScope] and so lets the session go. When the
 * session is replaced (closed by signing out, and signed in again), the view is built anew over the new one.
 */
internal class PullRequestDetailsTabContentFactory : PullRequestTabContentFactory {
    override fun createContent(project: Project, scope: CoroutineScope, tab: PullRequestTabViewModel): JComponent =
        create(project, scope, tab, null)

    companion object {
        /** The details view of [tab]; [context] replaces the default avatars, comment rendering and markers when given. */
        fun create(project: Project, scope: CoroutineScope, tab: PullRequestTabViewModel, context: DetailsViewContext?): JComponent {
            val sessions = project.service<PullRequestSessions>()
            val holder = SessionHolder(
                scope,
                tab.key,
                { owner -> sessions.acquire(tab.key, owner) },
                sessions.open,
                service<AccountRegistry>().usable(tab.key.account),
            )
            val content = Wrapper()
            var shown = scope.supervisedChildScope()
            var shownSession = holder.session.value
            content.setContent(view(project, shown, shownSession, context, tab))
            scope.launch(Dispatchers.EDT) {
                // Compared by identity with the session on show, so a replacement made before this starts is not missed.
                holder.session.collect { session ->
                    if (session === shownSession) return@collect
                    shownSession = session
                    shown.cancel()
                    shown = scope.supervisedChildScope()
                    content.setContent(view(project, shown, session, context, tab))
                    content.revalidate()
                    content.repaint()
                }
            }
            return content
        }

        private fun view(project: Project, scope: CoroutineScope, session: PullRequestSession, context: DetailsViewContext?, tab: PullRequestTabViewModel): JComponent {
            val vm = PullRequestDetailsViewModelImpl(
                scope,
                session,
                ProjectTreeModeStore.getInstance(project),
                localState = service<LocalStateStore>(),
                server = service<AccountRegistry>().find(session.key.account)?.server ?: ServerAddress.Cloud,
            ) { request, focus ->
                PullRequestDiffOpener.get().open(project, request, focus)
            }
            // The tab's caption follows the title as read, so a tab opened from a link gets its title too.
            scope.launch {
                vm.header.mapNotNull { it.value?.title }.distinctUntilChanged().collect(tab::titleKnown)
            }
            // A link or a task asks the tab to go to a line of the diff or a comment: shown once, by the view shown then.
            DetailsNavigation(
                session,
                openDiff = { request -> PullRequestDiffOpener.get().open(project, request, true) },
                openComment = { comment -> PullRequestCommentOpener.get().open(project, tab.key, comment) },
            ).follow(scope, tab)
            val slots = DetailsSlotContext(project, session, vm)
            return DetailsPanel.create(project, scope, slots, context ?: DetailsViewContext.default(session.key.account, markers(scope, slots)))
        }

        /** The markers of the first provider that gives some; a provider that fails is skipped, so the tab still opens. */
        fun markers(scope: CoroutineScope, context: DetailsSlotContext): ChangedFileMarkers =
            ChangedFileMarkersProvider.EP_NAME.extensionList.firstNotNullOfOrNull { provider ->
                try {
                    provider.create(scope, context)
                } catch (e: Exception) {
                    if (e is ControlFlowException || e is CancellationException) throw e
                    LOG.warn("A changed-file markers provider failed", LoggedFailure(e))
                    null
                }
            } ?: ChangedFileMarkers.NONE

        private val LOG = Logger.getInstance("bitbrains.ui.details")
    }
}
