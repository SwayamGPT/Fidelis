package com.fidelis.acquisition

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArtworkGuardTest {
    @Test fun typeComesFromTheSignatureNotTheName() {
        assertEquals(ArtworkGuard.Type.JPEG, ArtworkGuard.check(TestImages.jpeg())!!.type)
        assertEquals(ArtworkGuard.Type.PNG, ArtworkGuard.check(TestImages.png())!!.type)
        assertNull(ArtworkGuard.check("<html>not an image</html>".toByteArray()), "a 'cover.jpg' that is HTML is skipped")
        assertNull(ArtworkGuard.check(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())), "a malformed header is skipped")
    }

    @Test fun dimensionsAreReadWithoutDecodingAndCapped() {
        val c = ArtworkGuard.check(TestImages.jpeg(300, 200))!!
        assertEquals(300, c.width); assertEquals(200, c.height)
        // A PNG header claiming 50,000 × 50,000 (a decompression bomb) is refused before any decode.
        val bomb = TestImages.png().copyOf().also { b -> java.nio.ByteBuffer.wrap(b, 16, 8).putInt(50_000).putInt(50_000) }
        assertNull(ArtworkGuard.check(bomb))
        assertNull(ArtworkGuard.check(ByteArray(ArtworkGuard.MAX_BYTES + 1) { 0 }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte() }))
    }

    @Test fun webpHeaders() {
        // VP8X canvas 999 × 499 (stored minus one, 24-bit little-endian).
        val b = ByteArray(30)
        "RIFF".toByteArray().copyInto(b, 0); "WEBP".toByteArray().copyInto(b, 8); "VP8X".toByteArray().copyInto(b, 12)
        b[24] = (998 and 0xff).toByte(); b[25] = (998 shr 8).toByte(); b[27] = (498 and 0xff).toByte(); b[28] = (498 shr 8).toByte()
        val c = ArtworkGuard.check(b)!!
        assertEquals(999, c.width); assertEquals(499, c.height)
    }

    @Test fun decodesAreDownsampledToTheOutputBudget() {
        assertEquals(1, ArtworkGuard.sampleSize(2000, 2000))
        assertEquals(2, ArtworkGuard.sampleSize(4096, 4096))
        val img = ArtworkGuard.decodeBounded(TestImages.jpeg(4096, 4096))
        assertNotNull(img)
        assertTrue(img.width.toLong() * img.height * 4 <= ArtworkGuard.MAX_OUTPUT_BYTES)
        assertNull(ArtworkGuard.decodeBounded("x".toByteArray()))
    }

    @Test fun aProgressiveJpegStillDecodesWithinBudget() {
        val img = BufferedImage(1024, 1024, BufferedImage.TYPE_INT_RGB)
        val w = ImageIO.getImageWritersByFormatName("jpg").next()
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use { ios ->
            w.output = ios
            val p = w.defaultWriteParam.apply { progressiveMode = javax.imageio.ImageWriteParam.MODE_DEFAULT }
            w.write(null, javax.imageio.IIOImage(img, null, null), p)
        }
        w.dispose()
        assertNotNull(ArtworkGuard.decodeBounded(out.toByteArray()))
    }
}
