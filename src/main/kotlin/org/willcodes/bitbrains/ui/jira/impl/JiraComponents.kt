package org.willcodes.bitbrains.ui.jira.impl

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.CancellationException
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.jira.IssueKey
import org.willcodes.bitbrains.core.jira.JiraConnection
import org.willcodes.bitbrains.core.jira.JiraIssueCache
import org.willcodes.bitbrains.core.jira.JiraSite
import org.willcodes.bitbrains.ui.comment.CommentTextLinks
import org.willcodes.bitbrains.ui.details.DetailsSlot
import org.willcodes.bitbrains.ui.details.DetailsSlotContext
import org.willcodes.bitbrains.ui.details.PullRequestDetailsSlotProvider
import org.willcodes.bitbrains.ui.jira.JiraTextLinks
import org.willcodes.bitbrains.ui.jira.UiJiraBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.plainLabel
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.swing.JComponent
import javax.swing.JPanel

/** Issue keys and cards from the application's Jira connection and issue cache. */
private fun applicationLinks() = JiraTextLinks({ service<JiraConnection>().state }, { service<JiraIssueCache>() }, { service<JiraConnection>().states })

/** Issue keys in comment bodies and descriptions as links to the configured Jira site, with their cards on hover. */
internal class JiraCommentTextLinks : CommentTextLinks by applicationLinks()

/** A coroutine scope for Jira work that outlives one settings page, such as storing a token. */
@Service(Service.Level.APP)
internal class JiraUiScope(val scope: CoroutineScope)

/** Runs [block]; a failure other than cancellation ends it quietly, so Jira can never break the view it is shown in. */
internal suspend fun quietly(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
    }
}

/** A tooltip showing [lines] of text from outside literally, one per line. */
internal fun cardTooltip(lines: List<String>): String {
    val builder = HtmlBuilder()
    lines.forEachIndexed { index, line ->
        if (index > 0) builder.br()
        builder.append(OutsideText.line(line))
    }
    return builder.wrapWithHtmlBody().toString()
}

/**
 * The issue keys of a pull request's title and branch names, on their own line below the details view's branches
 * line ("Issues: SAMP-123 SAMP-124"): text only, one link per key, opening the issue in the browser, with the
 * issue's card as its tooltip, read when the pointer or the keyboard focus reaches the link and stopped when they
 * leave it. Shows nothing while Jira is off or when there are no keys.
 */
internal class JiraDetailsSlotProvider : PullRequestDetailsSlotProvider {
    override fun create(slot: DetailsSlot, scope: CoroutineScope, context: DetailsSlotContext): JComponent? {
        if (slot != DetailsSlot.ISSUES) return null
        val links = applicationLinks()
        val panel = JPanel(HorizontalLayout(LINK_GAP)).apply {
            isOpaque = false
            isVisible = false
            accessibleContext.accessibleName = UiJiraBundle.message("links.accessible.name")
        }
        val label = plainLabel(UiJiraBundle.message("links.row.label")).apply { foreground = UIUtil.getContextHelpForeground() }
        val texts = context.viewModel.header.map { part -> part.value?.let { listOf(it.title, it.sourceBranch, it.targetBranch) } }
        scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
            quietly {
            combine(texts, service<JiraConnection>().states) { shown, _ -> shown }
                .map { shown -> shown?.let { links.keysIn(*it.toTypedArray()) }.orEmpty() to links.site() }
                .distinctUntilChanged()
                .collect { (keys, site) ->
                    panel.removeAll()
                    panel.add(label)
                    if (site != null) keys.forEach { panel.add(keyLink(scope, links, site, it)) }
                    panel.isVisible = site != null && keys.isNotEmpty()
                    panel.revalidate()
                    panel.repaint()
                }
            }
        }
        return panel
    }

    private fun keyLink(scope: CoroutineScope, links: JiraTextLinks, site: JiraSite, key: IssueKey): ActionLink {
        val address = site.issueAddress(key)
        val link = ActionLink(key.value) { BrowserUtil.browse(address) }
        link.toolTipText = cardTooltip(listOf(key.value, UiJiraBundle.message("links.open.tooltip", key.value)))
        link.accessibleContext.accessibleDescription = UiJiraBundle.message("links.open.tooltip", key.value)
        var card: Job? = null
        fun readCard() {
            // Read again on a later visit, from the cache while it is fresh.
            if (card?.isActive == true) return
            card = scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                quietly { links.card(key).collect { lines -> link.toolTipText = cardTooltip(lines) } }
            }
        }
        fun stopCard() {
            card?.cancel()
            card = null
        }
        link.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) = readCard()

            override fun mouseExited(e: MouseEvent) = stopCard()
        })
        link.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) = readCard()

            override fun focusLost(e: FocusEvent) = stopCard()
        })
        return link
    }

    private companion object {
        const val LINK_GAP = 6
    }
}
