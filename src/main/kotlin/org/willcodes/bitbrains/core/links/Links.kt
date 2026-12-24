package org.willcodes.bitbrains.core.links

import com.intellij.openapi.components.service
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.model.DiffSide
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.ServerAddress

/**
 * A place in a review that a link opens. Links only navigate: following one never changes any state, because
 * any web page can make the browser request a localhost URL.
 */
internal sealed interface BitBrainsLink {
    val pr: PrId

    /** The pull request's tab. */
    data class PullRequest(override val pr: PrId) : BitBrainsLink

    /** A line of a changed file in the diff; [line] null opens the file at its first change. */
    data class FilePosition(override val pr: PrId, val path: String, val line: Int? = null, val side: DiffSide = DiffSide.NEW) : BitBrainsLink {
        init {
            require(path.isNotBlank()) { "A file position needs a path" }
            require(line == null || line >= 1) { "Lines start at 1" }
        }
    }

    /** A comment thread, task or draft, by its stable id. */
    data class Item(val id: EntityId) : BitBrainsLink {
        override val pr: PrId get() = id.pr
    }
}

/** The two link forms: served by the IDE's built-in web server, or handled through the `jetbrains://` scheme. */
internal enum class LinkForm { HTTP_LOCALHOST, JETBRAINS_PROTOCOL }

/**
 * The text form of links, shared by the formatter, the parser and the handlers that receive links.
 *
 * - `http://localhost:<port>/api/bitbrains/open?<query>`, served by the IDE's built-in web server;
 * - `jetbrains://<product>/bitbrains/open?<query>`, through the IDE's `jetbrains://` command handling.
 *
 * The query always names the repository and the pull request, then at most one place within it:
 * `repo=workspace/slug&pr=12`, followed by `file=path` (with optional `line=9` and `side=old`), `comment=N`,
 * `task=N` or `draft=<uuid>`. A link to a pull request on a Bitbucket Data Center server also names that server's
 * address, `server=https://host/context`; one without it is on Bitbucket Cloud. Values are percent-encoded; `/` is left
 * as is.
 */
internal object LinkText {
    /** The only action a link can name: open a place. */
    const val ACTION_OPEN: String = "open"

    /** The built-in server path the HTTP form is served under, without leading or trailing slash. */
    const val HTTP_PREFIX: String = "api/bitbrains"

    /** The `jetbrains://` command the protocol form is handled by. */
    const val PROTOCOL_COMMAND: String = "bitbrains"

    /** The scheme of the protocol form. */
    const val PROTOCOL_SCHEME: String = "jetbrains"

    const val REPO: String = "repo"
    const val PR: String = "pr"
    const val FILE: String = "file"
    const val LINE: String = "line"
    const val SIDE: String = "side"
    const val COMMENT: String = "comment"
    const val TASK: String = "task"
    const val DRAFT: String = "draft"
    const val SERVER: String = "server"

    /** Every parameter a link may carry. */
    val PARAMETERS: Set<String> = setOf(REPO, PR, FILE, LINE, SIDE, COMMENT, TASK, DRAFT, SERVER)

    /** The longest link accepted, in characters, whole URL included. */
    const val MAX_LINK_LENGTH: Int = 4096

    /** The longest file path accepted, in characters. */
    const val MAX_PATH_LENGTH: Int = 1024

    /** The highest line number accepted. */
    const val MAX_LINE: Int = 10_000_000
}

/** Turns navigation targets into links. An application service. */
internal interface LinkFormatter {
    /**
     * Formats [link], to a place on [server], in [form]. Returns null for [LinkForm.HTTP_LOCALHOST] when the built-in
     * server is not running, since a link with a guessed port could open another IDE, and in either form when the link
     * could not be read back (a file path too long once encoded, or one the parser refuses).
     */
    fun format(link: BitBrainsLink, form: LinkForm, server: ServerAddress = ServerAddress.Cloud): String?

    /**
     * Formats [link], to a place on [server], in the form chosen in the settings; when that is the HTTP form and the
     * built-in server is not running, in the `jetbrains://` form instead, so an item always has a link. A file
     * position no link can carry is linked by its pull request.
     */
    fun format(link: BitBrainsLink, server: ServerAddress = ServerAddress.Cloud): String

    companion object {
        fun getInstance(): LinkFormatter = service()
    }
}

/** Why a link was refused. Reasons never echo the link's values. */
internal enum class LinkRejection {
    /** Not a link of this plugin: another scheme, path or command, a fragment, or text that is not a URL. */
    NOT_A_LINK,

    /** An HTTP link to a host other than this machine. */
    WRONG_HOST,

    /** The action is not one links can name. */
    UNKNOWN_ACTION,

    /** A parameter links never carry. */
    UNKNOWN_PARAMETER,

    /** A parameter given more than once. */
    REPEATED_PARAMETER,

    /** The repository or the pull request is not named. */
    MISSING_PARAMETER,

    /** Parameters that cannot go together: two places, or a line or side without a file. */
    CONFLICTING_PARAMETERS,

    /** A value of the wrong form: repository, number, side, draft id, or a file path that is empty or unsafe. */
    INVALID_VALUE,

    /** The link or one of its values is longer than any link this plugin makes. */
    TOO_LONG,
    ;

    /** A sentence saying what is wrong, for the user; it never contains the link's values. */
    @Nls
    fun message(): String = when (this) {
        NOT_A_LINK -> CoreLinksBundle.message("rejection.not.a.link")
        WRONG_HOST -> CoreLinksBundle.message("rejection.wrong.host")
        UNKNOWN_ACTION -> CoreLinksBundle.message("rejection.unknown.action")
        UNKNOWN_PARAMETER -> CoreLinksBundle.message("rejection.unknown.parameter")
        REPEATED_PARAMETER -> CoreLinksBundle.message("rejection.repeated.parameter")
        MISSING_PARAMETER -> CoreLinksBundle.message("rejection.missing.parameter")
        CONFLICTING_PARAMETERS -> CoreLinksBundle.message("rejection.conflicting.parameters")
        INVALID_VALUE -> CoreLinksBundle.message("rejection.invalid.value")
        TOO_LONG -> CoreLinksBundle.message("rejection.too.long")
    }
}

/** The outcome of parsing a link. */
internal sealed interface LinkParseResult {
    /** A place, and the server it is on. */
    data class Parsed(val link: BitBrainsLink, val server: ServerAddress = ServerAddress.Cloud) : LinkParseResult

    data class Rejected(val reason: LinkRejection) : LinkParseResult
}

/** Parses incoming links strictly: known action and parameters only, bounded lengths. Pure, no I/O. An application service. */
internal interface LinkParser {
    /**
     * Parses a link given as its [action] (the single path segment after the plugin prefix) and its query
     * [parameters], already decoded, each name with every value it was given, so repeated parameters can be refused.
     */
    fun parse(action: String?, parameters: Map<String, List<String>>): LinkParseResult

    /**
     * Parses a whole link in either form, as [LinkFormatter] writes it. An HTTP link must name this machine
     * (`localhost` or `127.0.0.1`), on any port; the product token of a `jetbrains://` link is not checked.
     */
    fun parseUrl(text: String): LinkParseResult

    companion object {
        fun getInstance(): LinkParser = service()
    }
}

/** What following a link did. */
internal enum class NavigationOutcome {
    /** The target was opened. */
    OPENED,

    /** The pull request was opened but the item within it no longer exists; the view says what is missing. */
    OPENED_ITEM_MISSING,

    /**
     * This project shows the link's repository, but its account must sign in (or none was added) before the pull request
     * can be read; the project says so and offers to sign in.
     */
    SIGN_IN_NEEDED,

    /** This project does not show the link's repository; another project may. */
    NOT_THIS_PROJECT,
}

/**
 * Opens link targets in a project's window and focuses it. A project service implemented by the tool window;
 * link handlers find the project whose repository matches and call this.
 *
 * Items are looked for through the project's account: a draft another account wrote, like an item that was deleted,
 * opens the pull request and is reported missing ([NavigationOutcome.OPENED_ITEM_MISSING]).
 */
internal interface ReviewNavigator {
    /** Opens [link] and brings the project window to the front; never changes review state. */
    suspend fun navigate(link: BitBrainsLink): NavigationOutcome

    /**
     * Like [navigate], for a link to a place on [server]: a project that shows the repository on another server is not
     * this one.
     */
    suspend fun navigate(link: BitBrainsLink, server: ServerAddress): NavigationOutcome = navigate(link)
}
