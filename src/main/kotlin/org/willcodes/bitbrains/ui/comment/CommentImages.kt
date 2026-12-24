package org.willcodes.bitbrains.ui.comment

import org.willcodes.bitbrains.core.media.ApprovedImageHosts
import org.willcodes.bitbrains.core.media.ImageHostPolicy
import org.willcodes.bitbrains.core.media.MediaFetch
import org.willcodes.bitbrains.core.model.ServerAddress
import java.awt.image.BufferedImage
import java.net.URI
import java.time.Duration

/**
 * Reads image bytes for the comment views. Implementations send no credentials and no cookies, honour the IDE's
 * proxy settings, and obey the [ImageRequest] they are given: every address they contact, the first and each redirect,
 * must be one [ImageRequest.hosts] allows; they stop reading after [ImageRequest.maxBytes] and give up after
 * [ImageRequest.timeout]. Decoding is not their business: they return bytes. The installed transport is the IDE's
 * shared public-image fetcher.
 */
internal fun interface ImageTransport {
    /**
     * The image file at [request]'s address, a refusal saying why (a redirect the request refuses, too large, not an
     * image file, nothing there), or [MediaFetch.Failed] or null when it cannot be read now (network failure, a server
     * error, the time running out). With [ImageRequest.retry], a failure remembered from earlier is not answered: the
     * image is fetched again.
     */
    suspend fun fetch(request: ImageRequest): MediaFetch?
}

/**
 * One image fetch, carrying the rules from the [ImagePolicy] it was made under, so a transport has no rules of its
 * own: [url] is the `https` address, [hosts] decides every address contacted (redirects included), and the read
 * stops after [maxBytes] bytes or [timeout]. [retry] is set for a user's explicit request to try a failed image again.
 */
internal data class ImageRequest(
    val url: String,
    val hosts: ImageHostPolicy,
    val maxBytes: Int,
    val timeout: Duration,
    val retry: Boolean = false,
)

/**
 * A redirect the user may approve: the image's host sent the request to [target], on another host, with
 * [redirectsLeft] more redirects allowed after it.
 */
internal data class ImageRoute(val target: String, val redirectsLeft: Int)

/** Who allowed loading an image on a host other than Bitbucket's. Images on Bitbucket's hosts need no approval. */
internal sealed interface ImageApproval {
    /** No one: the image is not fetched. */
    data object None : ImageApproval

    /**
     * The user clicked the image: its own host is contacted and nothing else. With [via], the user also approved a
     * redirect the image's host made, and the image is fetched from that redirect's target instead.
     */
    data class Clicked(val via: ImageRoute? = null) : ImageApproval

    /** The setting that loads all such images: every allowed address, redirects to other hosts included. */
    data object AnyHost : ImageApproval
}

/**
 * Which images comment views may load, and how large they may be. Images come only over `https`, from addresses
 * [hosts] allows (Bitbucket's own), or, once the user chose to load an image from another host, under the policy
 * [otherHosts] gives for that image and the redirects left (or [anyHost] while the setting loads all such images);
 * within [timeout]; and are refused above [maxBytes] or above [maxPixels] pixels or [maxSide] pixels on either side,
 * before they are decoded in full. Only PNG, JPEG and GIF images are decoded.
 */
internal data class ImagePolicy(
    val hosts: ImageHostPolicy = COMMENT_IMAGE_HOSTS,
    val otherHosts: (url: String, redirectsLeft: Int) -> ImageHostPolicy? = ApprovedImageHosts::forImage,
    val anyHost: ImageHostPolicy = ApprovedImageHosts.ANY_HOST,
    val maxBytes: Int = 5 * 1024 * 1024,
    val maxPixels: Long = 4L * 1024 * 1024,
    val maxSide: Int = 4_096,
    val timeout: Duration = Duration.ofSeconds(20),
) {
    /** The request a transport is given for [url] under this policy, with [hostPolicy] deciding the addresses contacted. */
    fun request(url: String, hostPolicy: ImageHostPolicy = hosts, retry: Boolean = false): ImageRequest =
        ImageRequest(url, hostPolicy, maxBytes, timeout, retry)

    companion object {
        private val BITBUCKET_HOSTS = setOf("bitbucket.org", "bbuseruploads.s3.amazonaws.com")

        /** Bitbucket's own hosts, exactly: `bitbucket.org` and the store Bitbucket serves uploads from. */
        fun isBitbucketImageHost(host: String): Boolean = host.lowercase().removeSuffix(".") in BITBUCKET_HOSTS

        /**
         * True when [url] is an `https` image address on one of Bitbucket's own hosts ([isBitbucketImageHost]): such
         * images load without asking. Images on any other host load only when the user asks for them.
         */
        fun isBitbucketImage(url: String): Boolean =
            SafeLinks.httpsUrl(url)?.let(SafeLinks::hostOf)?.let(::isBitbucketImageHost) == true

        /**
         * The shared fetcher's policy for images in comments: Bitbucket's own hosts ([isBitbucketImageHost]), under its
         * public-address rules (https on the default port, never a local or numeric address). The only place these
         * hosts are named.
         */
        val COMMENT_IMAGE_HOSTS: ImageHostPolicy = ImageHostPolicy.https("comment-images") { host, _ -> isBitbucketImageHost(host) }
    }
}

/**
 * Which image addresses are on the account's own server: those load without asking, and are named as Bitbucket's when
 * they cannot be shown. Images anywhere else wait for the user to ask.
 */
internal fun interface OwnImages {
    fun isOwn(url: String): Boolean

    companion object {
        /** Bitbucket Cloud's hosts ([ImagePolicy.isBitbucketImage]). */
        val CLOUD: OwnImages = OwnImages(ImagePolicy::isBitbucketImage)

        /**
         * The images of [server]; for a server of one's own, `https` addresses with its host and port under its context
         * path. They are fetched without credentials, as every image.
         */
        fun of(server: ServerAddress): OwnImages = when (server) {
            ServerAddress.Cloud -> CLOUD
            is ServerAddress.DataCenter -> OwnImages { url ->
                SafeLinks.httpsUrl(url)?.let { address ->
                    val uri = URI(address)
                    val port = if (uri.port == HTTPS_PORT) -1 else uri.port
                    val origin = "https://" + uri.host.orEmpty().lowercase() + if (port == -1) "" else ":$port"
                    origin == server.origin && uri.rawPath.orEmpty().startsWith(server.contextPath + "/") && uri.normalize().rawPath == uri.rawPath
                } == true
            }
        }

        private const val HTTPS_PORT = 443
    }
}

/** Why an image is not shown. */
internal enum class ImageRefusal {
    /** Not a plain `https` address (another scheme, or a user name or password before the host). */
    NOT_HTTPS,

    /** Not on a host the plugin may contact. */
    HOST_NOT_ALLOWED,

    /** Could not be read: no transport, a network failure, an error status, a refused redirect, or too slow. */
    UNAVAILABLE,

    /** Larger than the byte limit. */
    TOO_MANY_BYTES,

    /** Larger than the pixel limits. */
    TOO_MANY_PIXELS,

    /** Not a PNG, JPEG or GIF image. */
    NOT_AN_IMAGE,

    /** The host has no image at that address. */
    NOT_FOUND,

    /** The host redirects to another host, which the user has not approved; the refusal carries the redirect. */
    REDIRECTS_ELSEWHERE,
}

/** The outcome of loading an image. */
internal sealed interface ImageLoadResult {
    data class Loaded(val image: BufferedImage) : ImageLoadResult
    /** Not shown, for [reason]; for [ImageRefusal.REDIRECTS_ELSEWHERE], [route] is the redirect to approve. */
    data class Refused(val reason: ImageRefusal, val route: ImageRoute? = null) : ImageLoadResult
}

/** Loads and caches the images shown inside comment bodies. Safe to call from any thread; never blocks the caller. */
internal interface CommentImageLoader {
    /** The image already loaded for [url], or null. Never starts a load. */
    fun cached(url: String): BufferedImage?

    /**
     * Loads [url] under the policy, off the caller's thread. Images on Bitbucket's own hosts are fetched under
     * [ImagePolicy.hosts] whatever [approval] says. An image on another host is fetched only under an approval other than
     * [ImageApproval.None] (otherwise it is refused as [ImageRefusal.HOST_NOT_ALLOWED] without any request): for a click,
     * under the policy [ImagePolicy.otherHosts] gives for its host (or for the approved redirect's target), and under
     * [ImagePolicy.anyHost] for the setting. With [retry] (the user asked again), a remembered failure to read is not
     * answered: the image is fetched again. Callers asking for the same image the same way at once share one fetch.
     * Loaded images and lasting refusals from fetching are cached; an image that could not be read is tried again after
     * a while.
     */
    suspend fun load(url: String, approval: ImageApproval = ImageApproval.None, retry: Boolean = false): ImageLoadResult
}

/** Loads nothing: every image is refused without a request. For previews of text not yet sent. */
internal object NoImages : CommentImageLoader {
    override fun cached(url: String): BufferedImage? = null

    override suspend fun load(url: String, approval: ImageApproval, retry: Boolean): ImageLoadResult =
        ImageLoadResult.Refused(ImageRefusal.HOST_NOT_ALLOWED)
}
