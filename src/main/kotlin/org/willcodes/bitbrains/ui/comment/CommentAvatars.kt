package org.willcodes.bitbrains.ui.comment

import com.intellij.util.ui.AvatarIcon
import com.intellij.util.ui.ColorPalette
import com.intellij.util.ui.UIUtil
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.avatar.AvatarIcons
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.awt.geom.Ellipse2D
import javax.swing.Icon
import javax.swing.Timer

/**
 * Avatars for comment authors. Implementations return at once, loading pictures in the background, and never send
 * credentials with a picture request ([User.avatarUrl] points at a third-party host).
 */
internal fun interface CommentAvatars {
    /** An icon [size] pixels square (before scaling) for [user]; a placeholder when [user] is null or not loaded. */
    fun icon(user: User?, size: Int): Icon

    companion object {
        /**
         * The plugin's avatar pictures ([AvatarIcons]) for users whose avatar address Bitbucket gave, drawn over their
         * [INITIALS] so an avatar shows while its picture loads and when it cannot be had; [INITIALS] alone for the others.
         */
        val PICTURES: CommentAvatars = CommentAvatars { user, size ->
            val initials = INITIALS.icon(user, size)
            if (user?.avatarUrl.isNullOrBlank()) initials else PictureOverInitials(initials, AvatarIcons.getInstance().provider.getIcon(user, size))
        }

        /** Initials on a colour derived from the user, loading nothing. */
        val INITIALS: CommentAvatars = CommentAvatars { user, size ->
            val name = plainText(user?.displayName).ifEmpty { "?" }
            AvatarIcon(size, 1.0, user?.uuid ?: name, name, InitialsPalette)
        }
    }
}

/**
 * An avatar picture painted over the user's initials, within the circle of the icon: the picture paints nothing until
 * it has loaded, and nothing at all when it cannot be loaded, so the initials show then. Once the picture paints
 * something it replaces the initials, on the background of the view it is painted in ([UIUtil.findNearestOpaque]), so
 * a picture with transparent parts shows the view's own background there in every theme, never the initials or white.
 * Both icons are the same size.
 */
internal class PictureOverInitials(
    val initials: Icon,
    val picture: Icon,
    /** Milliseconds now; for tests. */
    private val clock: () -> Long = System::currentTimeMillis,
) : Icon {
    @Volatile
    private var loaded = false

    /** When the picture is next checked for having loaded; checks in between paint the initials only. */
    @Volatile
    private var nextProbe = 0L

    @Volatile
    private var probes = 0

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        if (!loaded) probe(c)
        if (!loaded) {
            initials.paintIcon(c, g, x, y)
            return
        }
        val round = g.create() as Graphics2D
        try {
            round.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val circle = Ellipse2D.Double(x.toDouble(), y.toDouble(), iconWidth.toDouble(), iconHeight.toDouble())
            round.color = c?.let { UIUtil.findNearestOpaque(it)?.background } ?: UIUtil.getPanelBackground()
            round.fill(circle)
            round.clip(circle)
            picture.paintIcon(c, round, x, y)
        } finally {
            round.dispose()
        }
    }

    /**
     * Checks whether the picture has loaded, at most once per [PROBE_PAUSE_MS]: checking paints the picture off screen,
     * too costly for every paint. While it has not, the view is painted again after the pause, for a limited time, so a
     * picture that loads in between still shows.
     */
    private fun probe(c: Component?) {
        val now = clock()
        if (now < nextProbe) return
        loaded = paintsSomething(c)
        if (loaded) return
        nextProbe = now + PROBE_PAUSE_MS
        if (c != null && probes++ < MAX_REPAINTS) {
            Timer(PROBE_PAUSE_MS.toInt()) { if (c.isShowing) c.repaint() }.apply {
                isRepeats = false
                start()
            }
        }
    }

    /** True when [picture] paints any pixel yet, that is, once it has loaded. */
    private fun paintsSomething(c: Component?): Boolean {
        if (iconWidth <= 0 || iconHeight <= 0) return false
        val probe = BufferedImage(iconWidth, iconHeight, BufferedImage.TYPE_INT_ARGB)
        val graphics = probe.createGraphics()
        try {
            picture.paintIcon(c, graphics, 0, 0)
        } finally {
            graphics.dispose()
        }
        for (py in 0 until probe.height) for (px in 0 until probe.width) if (probe.getRGB(px, py) ushr 24 != 0) return true
        return false
    }

    override fun getIconWidth(): Int = initials.iconWidth

    override fun getIconHeight(): Int = initials.iconHeight

    private companion object {
        const val PROBE_PAUSE_MS = 500L

        /** Repaints asked for while waiting for the picture: about half a minute. */
        const val MAX_REPAINTS = 60
    }
}

/** Background gradients for initials avatars, chosen per user. */
private object InitialsPalette : ColorPalette {
    override val gradients: Array<Pair<Color, Color>> = arrayOf(
        Color(0x60A5FA) to Color(0x2563EB),
        Color(0x34D399) to Color(0x059669),
        Color(0xFBBF24) to Color(0xD97706),
        Color(0xF87171) to Color(0xDC2626),
        Color(0xA78BFA) to Color(0x7C3AED),
        Color(0xF472B6) to Color(0xDB2777),
        Color(0x2DD4BF) to Color(0x0D9488),
    )
}