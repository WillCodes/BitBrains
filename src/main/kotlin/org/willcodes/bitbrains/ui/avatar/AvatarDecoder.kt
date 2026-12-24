package org.willcodes.bitbrains.ui.avatar


import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.MemoryCacheImageInputStream

/**
 * Turns avatar file bytes into a small image, with bounded memory: only PNG, JPEG and GIF are read; the size is
 * read from the file header first and anything wider or taller than [MAX_SOURCE_SIDE] is refused before its pixels
 * are decoded; the result is scaled down to fit [maxSide]. The bytes are read from memory, never through a temporary
 * file.
 */
internal object AvatarDecoder {
    /** The widest and tallest avatar file that is decoded at all. */
    const val MAX_SOURCE_SIDE: Int = 1024

    private val FORMATS = setOf("png", "jpeg", "gif")

    /** The image in [bytes], at most [maxSide] pixels wide and tall; null when it is refused or cannot be read. */
    fun decode(bytes: ByteArray, maxSide: Int): BufferedImage? {
        val stream: ImageInputStream = MemoryCacheImageInputStream(ByteArrayInputStream(bytes))
        var reader: ImageReader? = null
        return try {
            reader = readerFor(stream) ?: return null
            reader.setInput(stream, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            if (width <= 0 || height <= 0 || width > MAX_SOURCE_SIDE || height > MAX_SOURCE_SIDE) return null
            val param = reader.defaultReadParam
            // Skip pixels while reading when the file is much larger than needed.
            val step = maxOf(1, minOf(width, height) / (maxSide * 2))
            if (step > 1) param.setSourceSubsampling(step, step, 0, 0)
            scaledToFit(reader.read(0, param), maxSide)
        } catch (_: Exception) {
            null
        } finally {
            reader?.dispose()
            stream.close()
        }
    }

    private fun readerFor(stream: ImageInputStream): ImageReader? {
        val readers = ImageIO.getImageReaders(stream)
        while (readers.hasNext()) {
            val candidate = readers.next()
            if (candidate.formatName.lowercase() in FORMATS) return candidate
            candidate.dispose()
        }
        return null
    }

    private fun scaledToFit(image: BufferedImage, maxSide: Int): BufferedImage {
        val largest = maxOf(image.width, image.height)
        val scale = if (largest > maxSide) maxSide.toDouble() / largest else 1.0
        val width = maxOf(1, Math.round(image.width * scale).toInt())
        val height = maxOf(1, Math.round(image.height * scale).toInt())
        val out = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val graphics = out.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            graphics.drawImage(image, 0, 0, width, height, null)
        } finally {
            graphics.dispose()
        }
        return out
    }

    /**
     * [image] as a round avatar: the circle inside it as the picture has it (its transparent pixels stay transparent, so
     * the view's own background shows through them in any theme), transparent outside the circle.
     */
    fun round(image: BufferedImage): BufferedImage {
        val out = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
        val graphics = out.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val circle = Ellipse2D.Double(0.0, 0.0, image.width.toDouble(), image.height.toDouble())
            graphics.clip = circle
            graphics.drawImage(image, 0, 0, null)
        } finally {
            graphics.dispose()
        }
        return out
    }
}
