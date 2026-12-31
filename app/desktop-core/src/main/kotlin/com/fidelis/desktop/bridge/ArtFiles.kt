package com.fidelis.desktop.bridge

import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.playback.ArtPalette
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import javax.imageio.ImageIO

/**
 * Covers for the Windows front end as files: each is decoded once, scaled to at most [maxPx], written to [dir] as
 * PNG with its accent colour beside it, and served by path (the front end loads the file itself).
 * Embedded pictures for library tracks; looked-up covers ([remote]) for search results and downloads.
 */
class ArtFiles(private val dir: File, private val remote: com.fidelis.acquisition.AlbumArtLookup? = null, private val maxPx: Int = 720) {
    /** A cover: the file and its accent colour (ARGB). */
    data class Art(val path: String, val accent: Int)

    private object None
    private val memo: MutableMap<String, Any> = Collections.synchronizedMap(object : LinkedHashMap<String, Any>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Any>) = size > 2000
    })

    /** The embedded cover of a library track (front cover first), or null. */
    fun track(t: DesktopTrack): Art? = cached("t|${t.album}|${t.artist}|${t.key}") {
        com.fidelis.codec.flac.Decoders.open(t.open()).use { d -> (d.pictures.firstOrNull { it.isFrontCover } ?: d.pictures.firstOrNull())?.data }
    }

    /** A cover found by artist and album name (Cover Art Archive), or null. */
    fun album(artist: String, album: String): Art? {
        val r = remote ?: return null
        if (artist.isBlank() || album.isBlank()) return null
        return cached("a|$artist|$album") {
            val url = r.cached(artist, album)?.ifEmpty { null } ?: r.thumbnailUrl(artist, album) ?: return@cached null
            r.image(url)
        }
    }

    private fun cached(id: String, bytes: () -> ByteArray?): Art? {
        memo[id]?.let { return it as? Art }
        val name = sha1(id)
        val png = File(dir, "$name.png"); val acc = File(dir, "$name.accent")
        val art = if (png.isFile && acc.isFile) acc.readText().trim().toLongOrNull(16)?.let { Art(png.absolutePath, it.toInt()) }
        else runCatching { bytes()?.let { write(it, png, acc) } }.getOrNull()
        memo[id] = art ?: None
        return art
    }

    private fun write(data: ByteArray, png: File, acc: File): Art? {
        val src = ImageIO.read(ByteArrayInputStream(data)) ?: return null
        val scale = minOf(1.0, maxPx.toDouble() / maxOf(src.width, src.height))
        val img = if (scale < 1.0) resize(src, (src.width * scale).toInt(), (src.height * scale).toInt()) else src
        val accent = ArtPalette.accent(resize(src, 48, 48).getRGB(0, 0, 48, 48, null, 0, 48))
        dir.mkdirs()
        // Written beside, then moved: the front end never sees half a file.
        val tmp = File(dir, png.name + ".tmp")
        ImageIO.write(img, "png", tmp)
        if (!tmp.renameTo(png)) { png.delete(); tmp.renameTo(png) }
        acc.writeText(Integer.toHexString(accent))
        return Art(png.absolutePath, accent)
    }

    private fun resize(src: BufferedImage, w: Int, h: Int) = BufferedImage(w.coerceAtLeast(1), h.coerceAtLeast(1), BufferedImage.TYPE_INT_RGB).also { out ->
        out.createGraphics().apply { setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR); drawImage(src, 0, 0, out.width, out.height, null); dispose() }
    }

    private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
