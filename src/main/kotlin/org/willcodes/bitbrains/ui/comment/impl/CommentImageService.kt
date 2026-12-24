package org.willcodes.bitbrains.ui.comment.impl

import com.intellij.openapi.components.Service
import org.willcodes.bitbrains.core.media.ImageHostPolicy
import org.willcodes.bitbrains.core.media.MediaFetch
import org.willcodes.bitbrains.core.media.PublicImages
import org.willcodes.bitbrains.ui.comment.CommentImageLoader
import org.willcodes.bitbrains.ui.comment.ImageTransport

/**
 * The image loader shared by every comment view, so an image is fetched and decoded once per IDE session. An
 * application service. Bytes come from the IDE's shared public-image fetcher ([PublicImages]) without credentials:
 * images on Bitbucket's own hosts under the comment-image policy, and an image on another host, once the user chose
 * to load it, under a policy for that image's host alone. Images in private repositories cannot be read without
 * credentials and stay shown as their alt text, as a link to the image.
 */
@Service(Service.Level.APP)
internal class CommentImageService {
    val loader: CommentImageLoader = CommentImageLoaderImpl(publicImageTransport { url, hosts, maxBytes, retry -> PublicImages.getInstance().image(url, hosts, maxBytes, retry) })
}

/**
 * The transport comment views use: each request handed to [images] (the shared public-image fetcher in the IDE) with
 * its address, host policy, byte cap and retry flag, and nothing else.
 */
internal fun publicImageTransport(images: suspend (url: String, hosts: ImageHostPolicy, maxBytes: Int, retry: Boolean) -> MediaFetch): ImageTransport =
    ImageTransport { request -> images(request.url, request.hosts, request.maxBytes, request.retry) }
