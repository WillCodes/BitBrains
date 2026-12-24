package org.willcodes.bitbrains.core.media

import com.intellij.openapi.components.service

/**
 * Public images for the whole IDE (avatars, images in comments), as undecoded image file bytes. An application service.
 *
 * Images are fetched over https without credentials or cookies, only from URLs the caller's [ImageHostPolicy]
 * allows (redirect targets included), only as PNG, JPEG or GIF files, with a byte cap per call and an overall
 * deadline, and are kept in a bounded cache per policy (see [MediaByteCache]). Decoding is left to the caller.
 */
internal interface PublicImages {
    /**
     * The bytes of the image at [url], at most [maxBytes] of them; null when [policy] refuses the URL or the image
     * cannot be had. Fetches off the calling thread.
     */
    suspend fun bytes(url: String?, policy: ImageHostPolicy, maxBytes: Int): ByteArray?

    /**
     * The image at [url] under [policy], at most [maxBytes] long: its bytes, a refusal saying why (a URL the policy or
     * the public-address rules refuse is refused without a request), or a failure that may pass. With [retryFailed]
     * (the user asked again), a remembered failure is fetched again at once. Fetches off the calling thread.
     */
    suspend fun image(url: String?, policy: ImageHostPolicy, maxBytes: Int, retryFailed: Boolean = false): MediaFetch

    companion object {
        /** The largest image file any caller may ask for. */
        const val MAX_BYTES_LIMIT: Int = 5 * 1024 * 1024

        fun getInstance(): PublicImages = service()
    }
}
