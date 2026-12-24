package org.willcodes.bitbrains.ui.create.impl

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.data.RepositoryPageToken
import org.willcodes.bitbrains.ui.create.BranchSearch
import org.willcodes.bitbrains.ui.create.SourceChoice
import org.willcodes.bitbrains.ui.create.UiCreateBundle
import org.willcodes.bitbrains.ui.create.UnlistedBranches
import org.willcodes.bitbrains.ui.list.FilterChooser
import org.willcodes.bitbrains.ui.text.OutsideText

/**
 * Finds a branch by name in a [chooser] called [name]. The [known] branches are filtered as the user types; once typing
 * pauses, [find] asks the server for the others, page after page while the end of the list is in view. What the server
 * finds is added below what is listed, so nothing listed moves, and is filtered with the known ones from then on; a
 * listed branch can be chosen while more are looked for. Searches run in [scope].
 */
internal class BranchFinder(
    private val scope: CoroutineScope,
    name: String,
    known: List<SourceChoice>,
    private val unlisted: (query: String) -> UnlistedBranches,
    private val find: suspend (query: String, after: RepositoryPageToken?) -> BranchSearch,
) {
    /** What tells the branches apart that the chooser has. */
    private val keys = HashSet<Any>()
    private var searching: Job? = null

    /** True while the end of the list is in view, or close: only then is another page asked for. */
    private val endInView = MutableStateFlow(true)

    val chooser: FilterChooser<SourceChoice> = FilterChooser(
        name = name,
        items = known.filter { keys.add(key(it)) },
        text = { OutsideText.line(it.branch.name) },
        searchText = { it.branch.name },
        detail = { if (it.pushed) null else UiCreateBundle.message("branch.not.on.bitbucket") },
        fixedWidth = WIDTH,
    )

    init {
        chooser.onQuery = { search(it, SEARCH_PAUSE_MILLIS) }
        chooser.scroll.viewport.addChangeListener { lookForTheEnd() }
        search("", 0)
    }

    private fun lookForTheEnd() {
        // Judged by the rows listed, as the list itself is laid out only later.
        val shown = chooser.scroll.viewport.viewRect
        endInView.value = shown.y + shown.height >= chooser.list.model.size * chooser.list.fixedCellHeight - shown.height / 2
    }

    private fun search(query: String, pauseMillis: Long) {
        searching?.cancel()
        when (unlisted(query)) {
            UnlistedBranches.NONE -> settle()
            UnlistedBranches.TYPE_TO_FIND -> {
                chooser.settled = false
                chooser.say(UiCreateBundle.message("branches.type.for.more"))
            }
            UnlistedBranches.ON_SERVER -> {
                sayLooking()
                searching = scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    delay(pauseMillis)
                    askServer(query, null)
                }
            }
        }
    }

    private suspend fun askServer(query: String, from: RepositoryPageToken?) {
        var after = from
        while (true) {
            sayLooking()
            when (val found = find(query, after)) {
                is BranchSearch.Failed -> {
                    // Goes on where it stopped, so what is listed and selected stays.
                    chooser.say(found.error.message, failed = true) {
                        searching?.cancel()
                        sayLooking()
                        searching = scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { askServer(query, after) }
                    }
                    return
                }
                is BranchSearch.Found -> {
                    chooser.add(found.branches.map(SourceChoice::onServer).filter { keys.add(key(it)) })
                    lookForTheEnd()
                    after = found.next ?: return settle()
                }
            }
            chooser.say(UiCreateBundle.message("branches.scroll.for.more"))
            endInView.first { it }
        }
    }

    private fun sayLooking() {
        chooser.settled = false
        chooser.say(UiCreateBundle.message("branches.searching"), busy = true)
    }

    /** Every branch there is for what is typed is listed. */
    private fun settle() {
        chooser.settled = true
        chooser.say("")
    }

    private companion object {
        const val WIDTH = 380

        /** How long typing must pause before the server is asked. */
        const val SEARCH_PAUSE_MILLIS = 300L

        /** What tells branches apart: the name on the server, or the local name of one the server does not have. */
        fun key(choice: SourceChoice): Any = choice.pushed to if (choice.pushed) choice.branch.remoteName else choice.branch.name
    }
}
