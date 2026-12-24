package org.willcodes.bitbrains.ui.create.impl

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.create.CreatePullRequestTexts
import org.willcodes.bitbrains.ui.create.ReviewerSearch
import org.willcodes.bitbrains.ui.create.UiCreateBundle
import org.willcodes.bitbrains.ui.list.FilterChooser

/**
 * Finds a reviewer by name in a [chooser] where the server is asked for the people whose name contains what is typed.
 * Typing asks again once it pauses; the people found before stay listed until the answer, but none can be chosen.
 * Searches run in [scope].
 */
internal class ReviewerFinder(private val scope: CoroutineScope, private val find: suspend (query: String) -> ReviewerSearch) {
    private var searching: Job? = null

    val chooser: FilterChooser<User> = FilterChooser(
        name = UiCreateBundle.message("choose.reviewer"),
        items = emptyList(),
        text = CreatePullRequestTexts::userName,
        fixedWidth = WIDTH,
        filters = false,
    )

    init {
        chooser.mayChoose = { searching?.isActive != true }
        chooser.onQuery = { search(it, SEARCH_PAUSE_MILLIS) }
        search("", 0)
    }

    private fun search(query: String, pauseMillis: Long) {
        searching?.cancel()
        chooser.settled = false
        chooser.say(UiCreateBundle.message("reviewers.searching"), busy = true)
        searching = scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
            delay(pauseMillis)
            val found = find(query)
            chooser.replaceItems((found as? ReviewerSearch.Available)?.members.orEmpty())
            if (found is ReviewerSearch.Unavailable) {
                chooser.say(found.error.message, failed = true) { search(query, 0) }
                return@launch
            }
            chooser.settled = true
            chooser.say(if ((found as? ReviewerSearch.Available)?.complete == false) UiCreateBundle.message("reviewers.first") else "")
        }
    }

    companion object {
        /** How wide a chooser of reviewers is, wherever its people come from. */
        const val WIDTH = 320

        /** How long typing must pause before the server is asked. */
        private const val SEARCH_PAUSE_MILLIS = 300L
    }
}
