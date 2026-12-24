package org.willcodes.bitbrains.ui.comment

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * The rendered body of one comment, as its view shows it. Starts with the first part of a long body (see
 * [MarkdownOptions.DEFAULT_SOURCE_LIMIT]), or the whole of it when [showWhole].
 *
 * Images load in [scope] through [images], and each one that loads replaces its alt text or placeholder:
 * - Images on Bitbucket's own hosts load at once; while one loads, and when it is refused or fails (Bitbucket does not
 *   serve images of private repositories outside its website), its placeholder says so and links to it for the browser.
 * - An image on any other host shows a placeholder and is not fetched at all (no request of any kind reaches its
 *   host) until the user asks for it with [showImage], or while [alwaysLoadOtherHostImages] is true. A click contacts
 *   the image's own host only; a redirect to another host stops the load and the placeholder names both hosts until
 *   the user approves that one too. With the setting, redirects to other hosts are followed.
 * - Once a clicked image has loaded the choice is kept in [viewState], so a view rebuilt for the same image loads it
 *   again, from the cache, without being asked. A load that did not succeed is not remembered: no later view tries
 *   it by itself. A refused image says why in its placeholder.
 *
 * With [loadsImages] false (as for text not yet sent) no image is asked for at all: each shows its placeholder, which
 * offers no link to show it.
 *
 * [textLinks] turns words such as issue keys into links.
 *
 * Rendering never runs on the caller's thread: it runs in [scope] on [renderDispatcher], once at the start and again
 * after "show more", after images load and when [alwaysLoadOtherHostImages] or the [textLinks] change. Requests made while a rendering
 * runs are merged into the next one. [rendered] is null until the first rendering is done.
 */
internal class CommentBodyModel(
    private val scope: CoroutineScope,
    private val markdown: String,
    private val mentions: MentionDirectory,
    private val images: CommentImageLoader,
    private val imageFallbackText: String = UiCommentBundle.message("comment.image.fallback"),
    showWhole: Boolean = false,
    renderDispatcher: CoroutineDispatcher = Dispatchers.Default,
    alwaysLoadOtherHostImages: Flow<Boolean> = flowOf(false),
    private val viewState: CommentViewState = CommentViewState(),
    private val placeholderTexts: ImagePlaceholderTexts = CommentImageTexts.PLACEHOLDERS,
    private val loadsImages: Boolean = true,
    private val textLinks: CommentTextLinks = CommentTextLinks.NONE,
    private val ownImages: OwnImages = OwnImages.CLOUD,
    /** Reads the lines a suggestion in the body replaces; they show above it once read. */
    private val replacedLines: (suspend () -> String?)? = null,
) {
    private data class Request(
        val sourceLimit: Int,
        val shown: Set<String>,
        val placeholders: Map<String, ImagePlaceholder>,
        val replacedLines: String? = null,
    )

    private val requests = MutableStateFlow(
        Request(if (showWhole) MarkdownOptions.MAX_SOURCE_LIMIT else MarkdownOptions.DEFAULT_SOURCE_LIMIT, emptySet(), emptyMap()),
    )

    // Addresses whose load has been started; guarded by itself.
    private val requested = HashSet<String>()

    // Redirects to another host the user may approve, and the route of the user's latest approval, by image address.
    private val redirects = ConcurrentHashMap<String, ImageRoute>()
    private val approvedRoutes: MutableMap<String, ImageRoute?> = Collections.synchronizedMap(HashMap())
    private val loads = Semaphore(PARALLEL_LOADS)
    private val state = MutableStateFlow<RenderedMarkdown?>(null)

    /** The current rendering, null until the first is done; replaced when images load or more of the body is shown. */
    val rendered: StateFlow<RenderedMarkdown?> = state.asStateFlow()

    /** True when part of the body is left out and [showMore] would show more of it. */
    val canShowMore: Boolean
        get() = state.value?.let { it.truncated && !it.cutForSize } == true &&
            requests.value.sourceLimit < MarkdownOptions.MAX_SOURCE_LIMIT

    init {
        replacedLines?.let { read -> scope.launch { read()?.let { lines -> requests.update { it.copy(replacedLines = lines) } } } }
        scope.launch(renderDispatcher) {
            // Only the latest request matters, so a burst of image loads costs one rendering.
            combine(requests, alwaysLoadOtherHostImages.distinctUntilChanged(), textLinks.changes) { request, always, _ -> request to always }
                .conflate()
                .collect { (request, always) ->
                    val options = MarkdownOptions(
                        sourceLimit = request.sourceLimit,
                        mentions = mentions,
                        shownImages = request.shown,
                        imageFallbackText = imageFallbackText,
                        placeholders = request.placeholders,
                        placeholderTexts = placeholderTexts,
                        textLinks = textLinks,
                        ownImages = ownImages,
                        offersImages = loadsImages,
                        replacedLines = request.replacedLines,
                    )
                    val rendering = CommentMarkdown.render(markdown, options)
                    state.value = rendering
                    if (loadsImages) loadImages(rendering.images, always)
                }
        }
    }

    /** Renders the body up to the largest size ever shown. */
    fun showMore() {
        if (!canShowMore) return
        requests.update { it.copy(sourceLimit = MarkdownOptions.MAX_SOURCE_LIMIT) }
    }

    /**
     * Loads the image at [url] on a host other than Bitbucket's, as the user asked from its placeholder. A click is an
     * explicit request: an image that could not be read is fetched again at once, and when the placeholder reports a
     * redirect to another host the click approves that host for this image and the image is fetched from there. Does
     * nothing for an address that is not an image of the current rendering, for an image loading or loaded, or for one
     * refused for good. Once the image has loaded, the choice is remembered in the view state.
     */
    fun showImage(url: String) {
        if (!loadsImages || url !in state.value?.images.orEmpty() || ownImages.isOwn(url)) return
        val current = requests.value
        if (url in current.shown) return
        val approval = when (val placeholder = current.placeholders[url]) {
            null, ImagePlaceholder.NotLoaded -> ImageApproval.Clicked(viewState.shownImageRoute(url))
            ImagePlaceholder.Loading -> return
            is ImagePlaceholder.RedirectsElsewhere -> ImageApproval.Clicked(redirects[url] ?: return)
            is ImagePlaceholder.Refused ->
                if (placeholder.reason == ImageRefusal.UNAVAILABLE) ImageApproval.Clicked(approvedRoutes[url]) else return
        }
        synchronized(requested) { requested.add(url) }
        start(url, approval, retry = true)
    }

    /**
     * The address a click on the "show" link of the image at [url] fetches it from: the target of the redirect its
     * placeholder asks the user to approve, while it does, and otherwise [url] itself.
     */
    fun showLinkTarget(url: String): String =
        if (requests.value.placeholders[url] is ImagePlaceholder.RedirectsElsewhere) redirects[url]?.target ?: url else url

    private fun loadImages(urls: List<String>, alwaysLoadOtherHosts: Boolean) {
        val fresh = synchronized(requested) {
            urls.mapNotNull { url ->
                val approval = when {
                    // The loader knows only Cloud's hosts: an own server's image is asked for as from its host alone.
                    ownImages.isOwn(url) -> if (ImagePolicy.isBitbucketImage(url)) ImageApproval.None else ImageApproval.Clicked()
                    alwaysLoadOtherHosts -> ImageApproval.AnyHost
                    viewState.isImageShown(url) -> ImageApproval.Clicked(viewState.shownImageRoute(url))
                    else -> return@mapNotNull null
                }
                if (requested.add(url)) url to approval else null
            }
        }
        fresh.forEach { (url, approval) -> start(url, approval, retry = false) }
    }

    /** Loads [url] under [approval]; its placeholder shows that it is loading. */
    private fun start(url: String, approval: ImageApproval, retry: Boolean) {
        val otherHost = !ownImages.isOwn(url)
        if (approval is ImageApproval.Clicked) approvedRoutes[url] = approval.via
        if (images.cached(url) == null) {
            requests.update { it.copy(placeholders = it.placeholders + (url to ImagePlaceholder.Loading)) }
        }
        scope.launch {
            when (val result = loads.withPermit { images.load(url, approval, retry) }) {
                is ImageLoadResult.Loaded -> {
                    if (otherHost && approval is ImageApproval.Clicked) viewState.imageShown(url, approval.via)
                    requests.update { it.copy(shown = it.shown + url, placeholders = it.placeholders - url) }
                }
                is ImageLoadResult.Refused -> if (!otherHost) {
                    requests.update { it.copy(placeholders = it.placeholders + (url to ImagePlaceholder.Refused(result.reason))) }
                } else {
                    val route = result.route
                    val placeholder = if (result.reason == ImageRefusal.REDIRECTS_ELSEWHERE && route != null) {
                        redirects[url] = route
                        SafeLinks.hostOf(route.target)?.let { ImagePlaceholder.RedirectsElsewhere(it) } ?: ImagePlaceholder.Refused(ImageRefusal.HOST_NOT_ALLOWED)
                    } else {
                        ImagePlaceholder.Refused(result.reason)
                    }
                    requests.update { it.copy(placeholders = it.placeholders + (url to placeholder)) }
                }
            }
        }
    }

    private companion object {
        const val PARALLEL_LOADS = 4
    }
}
