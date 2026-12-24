package org.willcodes.bitbrains.ui.comment

import org.willcodes.bitbrains.ui.comment.impl.Html
import org.willcodes.bitbrains.ui.comment.impl.FormattingCheck
import org.willcodes.bitbrains.ui.comment.impl.MarkdownRenderer

/**
 * How a comment body is rendered.
 *
 * - [sourceLimit]: at most this many characters of the body are rendered; a longer body is cut (at a line break
 *   when one is near) and the result says so, so the view can offer to show more. Never above [MAX_SOURCE_LIMIT].
 * - [mentions]: names for mentions (`@{account id}`, `@{uuid}`, `@nickname`).
 * - [unknownMentionText]: shown, after an `@`, for an `@{…}` mention of someone [mentions] does not know.
 * - [shownImages]: `https` image addresses (as listed in [RenderedMarkdown.images]) whose image has loaded and may
 *   be shown inline. Every other image is shown as a placeholder (see [placeholders]): on Bitbucket's own hosts
 *   ([ImagePolicy.isBitbucketImage]) "Image on Bitbucket" with its alt text and a link that opens the image in the
 *   browser (Bitbucket serves images of private repositories to its website's sessions only); on another host one
 *   naming that host, with a link that shows it.
 * - [imageFallbackText]: shown for an image whose address is not an `https` address and has no alt text.
 * - [placeholders]: the state of each image that is not shown inline, by address; an image missing from it has not
 *   been asked for ([ImagePlaceholder.NotLoaded]).
 * - [placeholderTexts]: the words placeholders are written with; read only when a placeholder is written.
 * - [imagesAsAltText]: every image as its alt text alone, for plain-text summaries.
 * - [textLinks]: words in ordinary text that become links, such as issue keys ([CommentTextLinks]).
 * - [ownImages]: which images are on the account's own server.
 * - [offersImages]: whether an image's placeholder has the link that shows it; false where images are never loaded.
 */
internal data class MarkdownOptions(
    val sourceLimit: Int = DEFAULT_SOURCE_LIMIT,
    val mentions: MentionDirectory = MentionDirectory.NONE,
    val unknownMentionText: String = UiCommentBundle.message("comment.mention.unknown"),
    val shownImages: Set<String> = emptySet(),
    val imageFallbackText: String = "image",
    val placeholders: Map<String, ImagePlaceholder> = emptyMap(),
    val placeholderTexts: ImagePlaceholderTexts = CommentImageTexts.PLACEHOLDERS,
    val imagesAsAltText: Boolean = false,
    val textLinks: CommentTextLinks = CommentTextLinks.NONE,
    val ownImages: OwnImages = OwnImages.CLOUD,
    val offersImages: Boolean = true,
    /** The lines of code the text's suggestions replace, shown above each; null when not known. */
    val replacedLines: String? = null,
) {
    init {
        require(sourceLimit > 0) { "The source limit must be positive" }
    }

    companion object {
        /** The part of a body rendered before "show more". */
        const val DEFAULT_SOURCE_LIMIT: Int = 20_000

        /**
         * The most of a body ever rendered, even after "show more": ordinary text of this length, with the usual
         * escapes and markup, stays under [CommentMarkdown.MAX_HTML_LENGTH], so "show more" shows all of it.
         */
        const val MAX_SOURCE_LIMIT: Int = 36_000
    }
}

/**
 * How an image on a host other than Bitbucket's is shown while it is not shown inline: first the host it is on
 * ("Image from …", the address's real host), then its alt text (if any) in quotation marks, so the alt text can never
 * pose as the host line, and either a link that shows it or what became of it.
 */
internal sealed interface ImagePlaceholder {
    /** Not asked for: nothing has been fetched; the placeholder offers to show it. */
    data object NotLoaded : ImagePlaceholder

    /** Being fetched. */
    data object Loading : ImagePlaceholder

    /** Not shown, for [reason]; when trying again may help ([ImageRefusal.UNAVAILABLE]) the placeholder offers it. */
    data class Refused(val reason: ImageRefusal) : ImagePlaceholder

    /**
     * The image's host redirects to [toHost], another host, which the user has not approved: the placeholder names
     * both hosts and offers to show the image from there.
     */
    data class RedirectsElsewhere(val toHost: String) : ImagePlaceholder
}

/**
 * The words image placeholders are written with: [fromHost] names the host, [redirects] the host and the host it
 * redirects to, [alt] quotes the alt text, [show] is the link that loads the image ([showNamed] and [showNumbered]
 * label it when several images share one link, by alt text or by position), [loading] is shown while it loads,
 * and [refused] says why it is not shown. [onBitbucket] heads the placeholder of an image on Bitbucket's own hosts
 * that is not shown, and [openInBrowser] is its link to the image. The views take them from the bundle
 * ([CommentImageTexts.PLACEHOLDERS]).
 */
internal class ImagePlaceholderTexts(
    val fromHost: (host: String) -> String,
    val redirects: (host: String, target: String) -> String,
    val alt: (alt: String) -> String,
    val show: () -> String,
    val loading: () -> String,
    val refused: (ImageRefusal) -> String,
    val onBitbucket: () -> String = { UiCommentBundle.message("comment.image.on.bitbucket") },
    val openInBrowser: () -> String = { UiCommentBundle.message("comment.image.open.in.browser") },
    val showNamed: (alt: String) -> String = { alt -> UiCommentBundle.message("comment.image.show.named", alt) },
    val showNumbered: (number: Int) -> String = { number -> UiCommentBundle.message("comment.image.show.numbered", number) },
)

/** The bundle's words for image placeholders. */
internal object CommentImageTexts {
    val PLACEHOLDERS: ImagePlaceholderTexts = ImagePlaceholderTexts(
        fromHost = { host -> UiCommentBundle.message("comment.image.from.host", host) },
        redirects = { host, target -> UiCommentBundle.message("comment.image.redirects", host, target) },
        alt = { alt -> UiCommentBundle.message("comment.image.alt", alt) },
        show = { UiCommentBundle.message("comment.image.show") },
        loading = { UiCommentBundle.message("comment.image.loading") },
        refused = ::refusal,
    )

    /** Why an image is not shown, for its placeholder. */
    fun refusal(reason: ImageRefusal): String = UiCommentBundle.message(
        when (reason) {
            ImageRefusal.NOT_HTTPS -> "comment.image.refused.not.https"
            ImageRefusal.HOST_NOT_ALLOWED -> "comment.image.refused.host"
            ImageRefusal.UNAVAILABLE -> "comment.image.refused.unavailable"
            ImageRefusal.TOO_MANY_BYTES -> "comment.image.refused.too.large"
            ImageRefusal.TOO_MANY_PIXELS -> "comment.image.refused.too.many.pixels"
            ImageRefusal.NOT_AN_IMAGE -> "comment.image.refused.not.image"
            ImageRefusal.NOT_FOUND -> "comment.image.refused.not.found"
            ImageRefusal.REDIRECTS_ELSEWHERE -> "comment.image.refused.redirect"
        },
    )
}

/**
 * A rendered comment body: [html] is a fragment for the IDE's HTML pane (the content of `<body>`); [images] are the
 * distinct `https` image addresses in it, in order, for loading; [truncated] is true when part of the body was left out,
 * and [cutForSize] when it was left out because the HTML would have been longer than [CommentMarkdown.MAX_HTML_LENGTH]
 * (so rendering more of the body would show no more).
 */
internal data class RenderedMarkdown(
    val html: String,
    val images: List<String>,
    val truncated: Boolean,
    val cutForSize: Boolean = false,
    /** The suggestion blocks shown, in order, as the comment's raw text has them ([Suggestions.find]). */
    val suggestions: List<Suggestion> = emptyList(),
)

/**
 * Renders Bitbucket comment markdown, written by other people and therefore untrusted, to the small HTML subset the
 * IDE's HTML pane shows: paragraphs, emphasis, strike-through, headings, block quotes, lists, tables, inline code,
 * fenced and indented code blocks (monospaced, with their language as a label), links, images and mentions.
 *
 * Every element and attribute in the output is written by the renderer; nothing from the body is passed through as
 * markup:
 * - HTML written in the body is shown as text.
 * - Only `http` and `https` links become clickable ([SafeLinks.httpUrl]); any other link shows its text only. When
 *   a link's text looks like an address on another host or with another scheme, the real host is shown beside it.
 * - Images are only ever `https`. Until loaded, and when they fail, an image on Bitbucket's own hosts shows a
 *   placeholder with a link that opens it in the browser; an image on another host shows a placeholder naming its
 *   real host, with a link whose address is
 *   [SHOW_IMAGE_LINK_PREFIX] followed by the image's address (the only links not to an `http` or `https` address,
 *   and only ever written by the renderer). The view loads the image when it is followed ([imageToShow]).
 * - A kramdown attribute list (`{: … }`) written right after an image or a link is layout for Bitbucket's website and
 *   is not shown.
 * - Nesting depth and length are bounded, and rendering takes time in proportion to the body, so very large, deeply
 *   nested or deliberately awkward bodies render quickly.
 * - The HTML is never longer than [MAX_HTML_LENGTH]: a body whose HTML would be longer is cut further, so the
 *   result is marked truncated.
 */
internal object CommentMarkdown {
    /**
     * The longest HTML [render] returns. The IDE's HTML pane writes the start and end of any longer text to its log,
     * and comment text from other people must not reach the log.
     */
    const val MAX_HTML_LENGTH: Int = 40_000

    /** How the address of a placeholder's "show" link starts; the image's `https` address follows. */
    const val SHOW_IMAGE_LINK_PREFIX: String = "bitbrains-show-image:"

    private const val MIN_SOURCE_LIMIT = 500
    private const val FALLBACK_TEXT_LENGTH = 1_000

    /** Renders [markdown] with [options]. Never throws for any input. */
    fun render(markdown: String, options: MarkdownOptions = MarkdownOptions()): RenderedMarkdown {
        var limit = options.sourceLimit.coerceAtMost(MarkdownOptions.MAX_SOURCE_LIMIT)
        var rendered = MarkdownRenderer(options.copy(sourceLimit = limit)).render(markdown)
        // Each retry at least halves the source, so all retries together cost less than the first render.
        while (rendered.html.length > MAX_HTML_LENGTH && limit > MIN_SOURCE_LIMIT) {
            val fitting = (limit.toLong() * MAX_HTML_LENGTH / rendered.html.length * 9 / 10).toInt()
            limit = minOf(limit / 2, fitting).coerceAtLeast(MIN_SOURCE_LIMIT)
            rendered = MarkdownRenderer(options.copy(sourceLimit = limit)).render(markdown).copy(truncated = true, cutForSize = true)
        }
        if (rendered.html.length > MAX_HTML_LENGTH) {
            val text = StringBuilder("<p>")
            Html.escapeTo(markdown.take(FALLBACK_TEXT_LENGTH).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }, text)
            rendered = RenderedMarkdown(text.append("</p>").toString(), emptyList(), truncated = true, cutForSize = true)
        }
        // The replaced lines never cost any of the comment itself: they are left out where not both fit.
        if (rendered.cutForSize && options.replacedLines != null) return render(markdown, options.copy(replacedLines = null))
        return rendered
    }

    /**
     * The image address a placeholder's "show" link at [href] stands for, or null when [href] is not such a link (any
     * other address, or one whose image address is not a normalised `https` address).
     */
    fun imageToShow(href: String?): String? {
        if (href == null || !href.startsWith(SHOW_IMAGE_LINK_PREFIX)) return null
        val address = href.substring(SHOW_IMAGE_LINK_PREFIX.length)
        return SafeLinks.httpsUrl(address)?.takeIf { it == address }
    }

    /**
     * [markdown] as plain one-line text for summaries and tooltips: markup removed, mentions by name when known,
     * at most [maxLength] characters. The result is text, not HTML; it still has to be escaped where shown as HTML.
     */
    fun toPlainText(markdown: String, maxLength: Int, mentions: MentionDirectory = MentionDirectory.NONE): String =
        MarkdownRenderer(MarkdownOptions(sourceLimit = (maxLength * 4).coerceIn(1, MarkdownOptions.MAX_SOURCE_LIMIT), mentions = mentions, imagesAsAltText = true))
            .plainText(markdown, maxLength)

    /** How much of [markdown] can be read once it is formatted, with images as their placeholders. */
    fun formattingOf(markdown: String, mentions: MentionDirectory = MentionDirectory.NONE): Formatting =
        FormattingCheck.of(markdown, render(markdown, MarkdownOptions(sourceLimit = MarkdownOptions.MAX_SOURCE_LIMIT, mentions = mentions, offersImages = false)), mentions)
}
