package org.willcodes.bitbrains.core.media.impl

import com.intellij.openapi.Disposable
import org.willcodes.bitbrains.core.media.ImageHostPolicy
import org.willcodes.bitbrains.core.media.MediaByteCache
import org.willcodes.bitbrains.core.media.MediaFetch
import org.willcodes.bitbrains.core.media.PublicImages

/** The application service: one HTTP client and one cache for the IDE; the client stops when the plugin unloads. */
internal class PublicImagesImpl : PublicImages, Disposable {
    private val fetcher = HttpMediaFetcher()
    private val cache = MediaByteCache(fetcher)

    override suspend fun bytes(url: String?, policy: ImageHostPolicy, maxBytes: Int): ByteArray? = cache.load(url, policy, maxBytes)

    override suspend fun image(url: String?, policy: ImageHostPolicy, maxBytes: Int, retryFailed: Boolean): MediaFetch =
        cache.fetch(url, policy, maxBytes, retryFailed)

    override fun dispose() = fetcher.close()
}
