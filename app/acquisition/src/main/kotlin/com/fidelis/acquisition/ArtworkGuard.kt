package com.fidelis.acquisition

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.concurrent.Semaphore
import javax.imageio.ImageIO
import javax.imageio.ImageReader

/**
 * Artwork from untrusted sources (torrent payloads, sharers' folders, the Cover Art Archive).
 * - The type comes from the file signature (JPEG, PNG, WebP), never the declared MIME type or name.
 * - At most 10 MB; dimensions are read from the header without decoding, at most 4096 × 4096.
 * - A decode (for display) is downsampled so its output buffer is at most 16 MiB, runs one at a
 *   time, and is skipped on any error or OutOfMemoryError. Malformed images are skipped, never fatal.
 */
object ArtworkGuard {
    const val MAX_BYTES = 10 * 1024 * 1024
    const val MAX_SIDE = 4096
    const val MAX_OUTPUT_BYTES = 16L * 1024 * 1024

    enum class Type(val mime: String) { JPEG("image/jpeg"), PNG("image/png"), WEBP("image/webp") }
    data class Checked(val type: Type, val width: Int, val height: Int)

    fun sniff(b: ByteArray): Type? = when {
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> Type.JPEG
        b.size >= 8 && b.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)) -> Type.PNG
        b.size >= 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> Type.WEBP
        else -> null
    }

    /** Null when the artwork must be skipped (unknown type, too large, malformed header, too many pixels). */
    fun check(b: ByteArray): Checked? {
        if (b.isEmpty() || b.size > MAX_BYTES) return null
        val t = sniff(b) ?: return null
        val (w, h) = runCatching { dimensions(t, b) }.getOrNull() ?: return null
        if (w <= 0 || h <= 0 || w > MAX_SIDE || h > MAX_SIDE) return null
        return Checked(t, w, h)
    }

    private fun u16be(b: ByteArray, i: Int) = ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
    private fun u32be(b: ByteArray, i: Int) = (u16be(b, i).toLong() shl 16 or u16be(b, i + 2).toLong()).toInt()
    private fun u16le(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8)
    private fun u24le(b: ByteArray, i: Int) = u16le(b, i) or ((b[i + 2].toInt() and 0xff) shl 16)

    private fun dimensions(t: Type, b: ByteArray): Pair<Int, Int>? { return when (t) {
        Type.PNG -> if (b.size >= 24 && String(b, 12, 4, Charsets.ISO_8859_1) == "IHDR") u32be(b, 16) to u32be(b, 20) else null
        Type.JPEG -> {
            var i = 2; var r: Pair<Int, Int>? = null
            while (i + 9 < b.size && r == null) {
                if (b[i] != 0xFF.toByte()) return null
                val m = b[i + 1].toInt() and 0xff
                if (m == 0xD8 || m in 0xD0..0xD7 || m == 0x01) { i += 2; continue }
                val len = u16be(b, i + 2)
                if (len < 2) return null
                if (m in 0xC0..0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC) r = u16be(b, i + 7) to u16be(b, i + 5)
                i += 2 + len
            }
            r
        }
        Type.WEBP -> {
            if (b.size < 30) null else when (String(b, 12, 4, Charsets.ISO_8859_1)) {
                "VP8 " -> (u16le(b, 26) and 0x3fff) to (u16le(b, 28) and 0x3fff)
                "VP8L" -> { val v = u32le(b, 21); ((v and 0x3fff) + 1) to (((v ushr 14) and 0x3fff) + 1) }
                "VP8X" -> (u24le(b, 24) + 1) to (u24le(b, 27) + 1)
                else -> null
            }
        }
    } }

    private fun u32le(b: ByteArray, i: Int) = u16le(b, i) or (u16le(b, i + 2) shl 16)

    /** The power-of-two subsampling that keeps a 4-byte-per-pixel output at most [MAX_OUTPUT_BYTES]. */
    fun sampleSize(w: Int, h: Int): Int {
        var s = 1
        while ((w.toLong() / s) * (h.toLong() / s) * 4 > MAX_OUTPUT_BYTES) s *= 2
        return s
    }

    private val oneAtATime = Semaphore(1)

    /**
     * Desktop decode for display (Android uses ImageDecoder with a target size). Bounded output,
     * one decode at a time, interruptible while waiting; every exit path disposes the reader.
     */
    fun decodeBounded(b: ByteArray): BufferedImage? {
        val c = check(b) ?: return null
        oneAtATime.acquire()
        var reader: ImageReader? = null
        try {
            val iis = ImageIO.createImageInputStream(ByteArrayInputStream(b)) ?: return null
            iis.use {
                reader = ImageIO.getImageReaders(it).asSequence().firstOrNull() ?: return null
                val r = reader!!
                r.input = it
                if (r.getWidth(0) != c.width || r.getHeight(0) != c.height) return null
                if (Thread.interrupted()) throw InterruptedException()
                val s = sampleSize(c.width, c.height)
                val p = r.defaultReadParam.apply { setSourceSubsampling(s, s, 0, 0) }
                return r.read(0, p)
            }
        } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return null
        } catch (e: OutOfMemoryError) { return null
        } catch (e: Exception) { return null
        } finally { reader?.dispose(); oneAtATime.release() }
    }
}
