package org.willcodes.bitbrains.ui.toolwindow

import com.intellij.collaboration.ui.toolwindow.ReviewTab
import com.intellij.collaboration.ui.toolwindow.ReviewTabViewModel
import com.intellij.collaboration.ui.toolwindow.ReviewToolwindowTabs
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.links.BitBrainsLink
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.tooltipFragment
import java.text.BreakIterator
import javax.swing.JComponent

/** A tab of the pull requests tool window besides the list: a pull request's, or one another component contributes. */
internal sealed interface ToolWindowTab : ReviewTab {
    /** The account the tab reads through. */
    val account: AccountId

    /** The repository the tab belongs to. */
    val repository: RepoRef
}

/** The tab of one pull request, as seen through one account. Tabs with the same key are the same tab. */
internal data class PullRequestTab(val key: ReviewKey) : ToolWindowTab {
    override val id: String get() = key.toString()

    override val account: AccountId get() = key.account

    override val repository: RepoRef get() = key.repo

    /** Opening a pull request that already has a tab selects that tab. */
    override val reuseTabOnRequest: Boolean get() = true
}

/**
 * A tab another component contributes, such as the create view: one per [kind], account and repository, so opening it
 * again selects the open one.
 */
internal data class ContributedTab(val kind: String, override val account: AccountId, override val repository: RepoRef) : ToolWindowTab {
    override val id: String get() = "$kind:${account.value}:${repository.fullName}"

    override val reuseTabOnRequest: Boolean get() = true
}

/** What a tab of the tool window shows, without Swing. */
internal sealed interface ToolWindowTabViewModel : ReviewTabViewModel {
    /** The tab this view model is shown in. */
    val tab: ToolWindowTab
}

/**
 * What a contributed tab shows: its caption and tooltip (plain text, made by the contributing component), and its
 * content, built on the UI thread when the tab is shown; the content's coroutines run in the scope it is given,
 * cancelled when the tab closes.
 */
internal class ContributedTabViewModel(
    override val tab: ContributedTab,
    @Nls override val displayName: String,
    @Nls override val description: String,
    val content: (CoroutineScope) -> JComponent,
) : ToolWindowTabViewModel

/** One request to show [link]'s place in a pull request tab; [serial] grows with each request of the tab. */
internal data class TabNavigation(val link: BitBrainsLink, val serial: Long)

/**
 * What a pull request tab shows, without Swing: the key, the title when known, and where a link asked the tab to
 * go. [navigation] holds the latest such request; the tab's content shows that place when it can.
 *
 * The title can arrive after the tab opened (a tab opened from a link knows only the number); [titleKnown] passes it
 * in, and [titles] tells the tab's caption to follow.
 */
internal class PullRequestTabViewModel(val key: ReviewKey, title: String?, link: BitBrainsLink? = null) : ToolWindowTabViewModel {
    override val tab: PullRequestTab get() = PullRequestTab(key)

    private val requested = MutableStateFlow(link)
    private val currentTitle = MutableStateFlow(title?.takeIf { it.isNotBlank() })

    /** The pull request's title as Bitbucket gives it, when known. */
    val title: String? get() = currentTitle.value

    /** The title as it becomes known or changes. */
    val titles: StateFlow<String?> = currentTitle.asStateFlow()

    /**
     * The tab's caption: the number, then the title on one line, shortened with an ellipsis after [CAPTION_TITLE_LENGTH]
     * characters. It always starts with the number, so a title that looks like markup is never read as such.
     */
    override val displayName: String
        get() = title?.let { UiToolwindowBundle.message("tab.pull.request.titled", key.pr.number.toString(), captionTitle(it)) }
            ?: UiToolwindowBundle.message("tab.pull.request", key.pr.number.toString())

    /**
     * The tooltip: number and full title when known, the title shown literally (the IDE renders tooltips as HTML). A
     * fragment, not a document: the review framework puts the repository's name in front of it.
     */
    override val description: String
        get() = title?.let { tooltipFragment(it) { (shown) -> UiToolwindowBundle.message("tab.pull.request.description", key.pr.number.toString(), shown) } }
            ?: UiToolwindowBundle.message("tab.pull.request", key.pr.number.toString())

    /** The latest place within the pull request a link asked to show; null when none was asked for. */
    val navigation: StateFlow<BitBrainsLink?> = requested.asStateFlow()

    private val requests = MutableStateFlow(link?.let { TabNavigation(it, 1) })
    private val handledSerial = java.util.concurrent.atomic.AtomicLong()

    /**
     * Each request to show a place, the same place asked for again included; null before the first. The tab's content
     * shows a request once ([take]), so content built again later does not go back to it.
     */
    val navigationRequests: StateFlow<TabNavigation?> = requests.asStateFlow()

    /** Asks the tab to show [link]'s place. */
    fun navigateTo(link: BitBrainsLink?) {
        if (link == null) return
        requested.value = link
        requests.update { TabNavigation(link, (it?.serial ?: 0) + 1) }
    }

    /** True the first time [request] is taken to be shown; false when it, or a later one, was shown already. */
    fun take(request: TabNavigation): Boolean {
        while (true) {
            val handled = handledSerial.get()
            if (request.serial <= handled) return false
            if (handledSerial.compareAndSet(handled, request.serial)) return true
        }
    }

    /** Passes in the pull request's title, read after the tab opened or changed since; a blank title is ignored. */
    fun titleKnown(title: String) {
        if (title.isNotBlank()) currentTitle.value = title
    }

    companion object {
        /** The most characters of the title a tab's caption shows. */
        const val CAPTION_TITLE_LENGTH: Int = 24

        /**
         * [title] as one line of at most [CAPTION_TITLE_LENGTH] characters, ending with an ellipsis when cut. A
         * character is what the reader sees as one: an emoji joined from several, or a letter with its accents, is
         * counted once and never cut apart.
         */
        fun captionTitle(title: String): String {
            val line = OutsideText.line(title).trim()
            val characters = BreakIterator.getCharacterInstance().apply { setText(line) }
            // The end of each character seen, up to one past the most shown.
            val ends = generateSequence { characters.next().takeIf { it != BreakIterator.DONE } }.take(CAPTION_TITLE_LENGTH + 1).toList()
            if (ends.size <= CAPTION_TITLE_LENGTH) return line
            return line.substring(0, ends[CAPTION_TITLE_LENGTH - 2]).trimEnd() + ELLIPSIS
        }

        private const val ELLIPSIS = "\u2026"
    }
}

/**
 * Supplies the content of pull request tabs. The first registered factory is used; without one, a tab shows a
 * plain summary of the pull request.
 */
internal interface PullRequestTabContentFactory {
    /** The content of [tab], built on the UI thread; its coroutines run in [scope], cancelled when the tab closes. */
    fun createContent(project: Project, scope: CoroutineScope, tab: PullRequestTabViewModel): JComponent

    companion object {
        val EP_NAME: ExtensionPointName<PullRequestTabContentFactory> = ExtensionPointName("org.willcodes.BitBrains.pullRequestTabContent")
    }
}

/**
 * The open tabs and the selected one (null: the list): pull request tabs keyed by [ReviewKey], and contributed tabs.
 * Safe for concurrent use.
 */
internal class PullRequestTabsModel {
    private val state = MutableStateFlow(ReviewToolwindowTabs<ToolWindowTab, ToolWindowTabViewModel>(emptyMap(), null))

    val tabs: StateFlow<ReviewToolwindowTabs<ToolWindowTab, ToolWindowTabViewModel>> = state.asStateFlow()

    /**
     * Opens the tab of [key] and selects it; an existing tab is selected again, not duplicated. [link] is passed
     * to the tab as the place to show.
     */
    fun open(key: ReviewKey, title: String?, link: BitBrainsLink? = null) {
        val tab = PullRequestTab(key)
        var existing: PullRequestTabViewModel? = null
        // The update may run more than once when another races it; what it tells the tab is done once, after.
        state.update { current ->
            existing = current.tabs[tab] as? PullRequestTabViewModel
            if (existing != null) current.copy(selectedTab = tab)
            else current.copy(tabs = current.tabs + (tab to PullRequestTabViewModel(key, title, link)), selectedTab = tab)
        }
        existing?.let { shown ->
            shown.navigateTo(link)
            title?.let(shown::titleKnown)
        }
    }

    /** Opens the contributed tab [tab] and selects it; when its tab is open already, that one is selected and kept. */
    fun open(tab: ContributedTabViewModel) {
        state.update { current ->
            if (tab.tab in current.tabs) current.copy(selectedTab = tab.tab)
            else current.copy(tabs = current.tabs + (tab.tab to tab), selectedTab = tab.tab)
        }
    }

    /** Selects [tab], or the list when null or not open. */
    fun select(tab: ToolWindowTab?) {
        state.update { current -> current.copy(selectedTab = tab?.takeIf { it in current.tabs }) }
    }

    /** Closes [tab]; the list is selected when it was the selected one. */
    fun close(tab: ToolWindowTab) {
        state.update { current ->
            if (tab !in current.tabs) current
            else ReviewToolwindowTabs(current.tabs - tab, current.selectedTab.takeIf { it != tab })
        }
    }

    /** Closes every tab whose account and repository do not satisfy [keep]. */
    fun retain(keep: (AccountId, RepoRef) -> Boolean) {
        state.update { current ->
            val kept = current.tabs.filterKeys { keep(it.account, it.repository) }
            if (kept.size == current.tabs.size) current else ReviewToolwindowTabs(kept, current.selectedTab?.takeIf { it in kept })
        }
    }
}

/** What [ToolWindowTabs.selectedPullRequest] gives where no tab is ever selected. */
private val NO_SELECTED_PULL_REQUEST: StateFlow<ReviewKey?> = MutableStateFlow<ReviewKey?>(null).asStateFlow()

/**
 * Opens and closes contributed tabs in the project's pull requests tool window. A project service.
 */
internal interface ToolWindowTabs {
    /**
     * Opens (or selects again) [tab] and brings the tool window forward. Returns false, opening nothing, when the tool
     * window shows no list for the tab's account and repository. On the UI thread.
     */
    fun open(tab: ContributedTabViewModel): Boolean

    /** Closes [tab] when it is open. */
    fun close(tab: ContributedTab)

    /** The tabs open now. */
    val openTabs: StateFlow<Set<ToolWindowTab>>

    /** The pull request whose tab is selected now; null while the list or a contributed tab is (and, by default, always). */
    val selectedPullRequest: StateFlow<ReviewKey?>
        get() = NO_SELECTED_PULL_REQUEST

    companion object {
        fun getInstance(project: Project): ToolWindowTabs = project.service()
    }
}
