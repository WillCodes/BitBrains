package org.willcodes.bitbrains.ui.avatar

import com.intellij.collaboration.ui.icon.AsyncImageIconsProvider
import com.intellij.collaboration.ui.icon.CachingIconsProvider
import com.intellij.collaboration.ui.icon.IconsProvider
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.media.AvatarHostPolicy
import org.willcodes.bitbrains.core.media.AvatarSources
import org.willcodes.bitbrains.core.media.PublicImages
import org.willcodes.bitbrains.core.model.User
import java.awt.Image

/**
 * Avatar icons of Bitbucket users, for every view of the plugin. An application service.
 *
 * Icons show a placeholder until the avatar has loaded, and keep it when the avatar cannot be had. Images are
 * fetched through [PublicImages] from Bitbucket's avatar hosts ([AvatarHostPolicy]), trying the addresses
 * [AvatarSources] gives, made round, decoded off the UI thread by [AvatarDecoder], and stored at most [STORED_SIDE]
 * pixels wide and tall, so the review framework's icon cache stays small whatever the avatar files are.
 */
@Service(Service.Level.APP)
internal class AvatarIcons(private val scope: CoroutineScope) {
    /** Icons by user, at any size up to [LARGEST_SIZE]; larger ones are scaled up from the stored image. */
    val provider: IconsProvider<User> by lazy {
        val loader = object : AsyncImageIconsProvider.AsyncImageLoader<User> {
            override suspend fun load(key: User): Image? {
                val images = PublicImages.getInstance()
                val bytes = AvatarSources.bytes(key.avatarUrl) { images.bytes(it, AvatarHostPolicy, AvatarHostPolicy.MAX_BYTES) } ?: return null
                return withContext(Dispatchers.Default) { AvatarDecoder.decode(bytes, STORED_SIDE)?.let(AvatarDecoder::round) }
            }
        }
        CachingIconsProvider(AsyncImageIconsProvider(scope, loader))
    }

    companion object {
        /** The largest avatar size the plugin's views ask for, in unscaled pixels. */
        const val LARGEST_SIZE: Int = 32

        /** The side of stored avatar images: twice the largest size, enough for high-density screens. */
        const val STORED_SIDE: Int = LARGEST_SIZE * 2

        fun getInstance(): AvatarIcons = service()
    }
}
