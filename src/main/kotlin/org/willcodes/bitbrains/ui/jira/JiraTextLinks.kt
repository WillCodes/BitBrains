package org.willcodes.bitbrains.ui.jira

import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.willcodes.bitbrains.core.jira.IssueKey
import org.willcodes.bitbrains.core.jira.IssueKeyDetector
import org.willcodes.bitbrains.core.jira.IssueKeyMatch
import org.willcodes.bitbrains.core.jira.IssueLookup
import org.willcodes.bitbrains.core.jira.JiraError
import org.willcodes.bitbrains.core.jira.JiraConnectionState
import org.willcodes.bitbrains.core.jira.JiraIssueCache
import org.willcodes.bitbrains.core.jira.JiraSite
import org.willcodes.bitbrains.ui.comment.CommentTextLinks
import org.willcodes.bitbrains.ui.comment.TextLink

/**
 * Issue keys as links to the configured Jira site, and their hover cards. While Jira is not set up ([state] is not
 * configured) no key is a link, no card is offered and nothing is requested.
 *
 * [state] is read for every word, so it must be cheap; [cache] is looked up only when a card is shown. [states] tells
 * when the connection changed, and with it what is a link.
 */
internal class JiraTextLinks(
    private val state: () -> JiraConnectionState,
    private val cache: () -> JiraIssueCache,
    private val states: () -> Flow<JiraConnectionState> = { flowOf(state()) },
) : CommentTextLinks {
    override fun linkAt(text: String, start: Int): TextLink? {
        // Asked for every upper-case letter: the word start is checked before the settings are read.
        if (!IssueKeyDetector.mayStartAt(text, start)) return null
        val configured = configured() ?: return null
        val match = configured.detector.keyAt(text, start) ?: return null
        return TextLink(match.range.last - match.range.first + 1, configured.site.issueAddress(match.key))
    }

    override fun hover(address: String): Flow<List<String>>? {
        val configured = configured() ?: return null
        val key = configured.site.issueKeyOf(address) ?: return null
        return card(key)
    }

    override val changes: Flow<Unit> get() = flow { emitAll(states().map { }) }

    /** The keys in the plain texts [texts] (titles, branch names), each once, in order; empty while Jira is off. */
    fun keysIn(vararg texts: String, limit: Int = MAX_KEYS): List<IssueKey> {
        val configured = configured() ?: return emptyList()
        return texts.asSequence().flatMap { configured.detector.findIn(it).asSequence().map(IssueKeyMatch::key) }.distinct().take(limit).toList()
    }

    /** The configured site, or null while Jira is off. */
    fun site(): JiraSite? = (configured())?.site

    /**
     * The card of [key]: at once from the cache when it is known, otherwise "loading" first and then what the site
     * said. The request is made in the cache, off the collecting thread, and stops when collection is cancelled.
     */
    fun card(key: IssueKey): Flow<List<String>> = flow {
        val issues = quietly { cache() } ?: run {
            emit(IssueCardText.of(key, IssueLookup.Unavailable(JiraError.Unexpected)))
            return@flow
        }
        val known = issues.cached(key)
        if (known != null) {
            emit(IssueCardText.of(key, known))
            return@flow
        }
        emit(IssueCardText.loading(key))
        emit(IssueCardText.of(key, issues.lookup(key)))
    }

    /** The configured connection, or null while Jira is off or its settings cannot be read. */
    private fun configured(): JiraConnectionState.Configured? = quietly { state() as? JiraConnectionState.Configured }

    private inline fun <T> quietly(block: () -> T?): T? = try {
        block()
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        /** The most keys shown beside a pull request's branches. */
        const val MAX_KEYS: Int = 5
    }
}
