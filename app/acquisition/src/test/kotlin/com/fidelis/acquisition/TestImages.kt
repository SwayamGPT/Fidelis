package com.fidelis.acquisition

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/** Real, tiny images (artwork is checked by signature and header). */
object TestImages {
    fun jpeg(w: Int = 8, h: Int = 8, shade: Int = 0x336699): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply { for (x in 0 until w) for (y in 0 until h) setRGB(x, y, shade + x + y) }
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
    }
    fun png(w: Int = 8, h: Int = 8): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }
}
