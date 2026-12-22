package com.fidelis.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.fidelis.codec.flac.ByteSource
import com.fidelis.playback.ArtPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.Collections
import javax.imageio.ImageIO

/** A cover: the image plus its accent colour. */
class Cover(val image: ImageBitmap, val accent: Color)

/** Embedded FLAC cover art, decoded off the UI thread, downscaled and cached in memory. */
/**
 * Small (96 px) covers for blurred backdrops, by track key, in an LRU bounded by a byte budget
 * (8 MB); the least recently used are dropped. Filled off the UI thread when a cover loads.
 */
object BackdropCache {
    private const val BUDGET = 8L * 1024 * 1024
    private val map = LinkedHashMap<String, Pair<ImageBitmap, Long>>(16, 0.75f, true)
    private var bytes = 0L
    @Synchronized fun put(key: String, img: BufferedImage) {
        val b = img.width.toLong() * img.height * 4
        map.remove(key)?.let { bytes -= it.second }
        map[key] = img.toComposeImageBitmap() to b; bytes += b
        val it = map.entries.iterator()
        while (bytes > BUDGET && it.hasNext()) { val e = it.next(); bytes -= e.value.second; it.remove() }
    }
    @Synchronized fun get(key: String): ImageBitmap? = map[key]?.first
    @Synchronized fun bytesUsed() = bytes
}

object ArtCache {
    private object None
    private val cache: MutableMap<String, Any> = Collections.synchronizedMap(object : LinkedHashMap<String, Any>(128, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Any>) = size > 160
    })

    fun cached(key: String): Cover? = cache[key] as? Cover

    suspend fun load(key: String, maxPx: Int = 720, open: () -> ByteSource): Cover? {
        cache[key]?.let { return it as? Cover }
        val c = withContext(Dispatchers.IO) {
            runCatching {
                val pic = com.fidelis.codec.flac.Decoders.open(open()).use { d -> d.pictures.firstOrNull { it.isFrontCover } ?: d.pictures.firstOrNull() } ?: return@runCatching null
                val src = ImageIO.read(ByteArrayInputStream(pic.data)) ?: return@runCatching null
                val scale = minOf(1.0, maxPx.toDouble() / maxOf(src.width, src.height))
                val img = if (scale < 1.0) resize(src, (src.width * scale).toInt(), (src.height * scale).toInt()) else src
                val small = resize(src, 48, 48)
                val k = 96.0 / maxOf(src.width, src.height)
                BackdropCache.put(key, resize(src, (src.width * k).toInt(), (src.height * k).toInt()))
                Cover(img.toComposeImageBitmap(), Color(ArtPalette.accent(small.getRGB(0, 0, 48, 48, null, 0, 48))))
            }.getOrNull()
        }
        cache[key] = c ?: None
        return c
    }

    private fun resize(src: BufferedImage, w: Int, h: Int): BufferedImage = BufferedImage(w.coerceAtLeast(1), h.coerceAtLeast(1), BufferedImage.TYPE_INT_ARGB).also { out ->
        out.createGraphics().apply { setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR); drawImage(src, 0, 0, out.width, out.height, null); dispose() }
    }
}

@Composable
fun Artwork(key: String?, seed: String, shape: Shape, modifier: Modifier = Modifier, open: (() -> ByteSource)? = null) {
    val cover by produceState(key?.let { ArtCache.cached(it) }, key) {
        if (key != null && open != null) value = ArtCache.load(key, open = open)
    }
    Box(modifier.clip(shape), contentAlignment = Alignment.Center) {
        val c = cover
        if (c != null) Image(c.image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Placeholder(seed)
    }
}

@Composable
fun Placeholder(seed: String) {
    val h = (seed.hashCode().toLong() and 0xFFFF) / 65535.0
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(ArtPalette.fromHsl(h, 0.35, 0.22)), Color(ArtPalette.fromHsl((h + 0.08) % 1.0, 0.45, 0.10))))),
        contentAlignment = Alignment.Center) {
        Icon(FIcons.Disc, null, tint = Color.White.copy(alpha = 0.22f), modifier = Modifier.fillMaxWidth(0.36f))
    }
}

private val remoteArt: MutableMap<String, ImageBitmap> = Collections.synchronizedMap(object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
    override fun removeEldestEntry(e: MutableMap.MutableEntry<String, ImageBitmap>) = size > 96
})

/** An album cover found by name (Soulseek results, downloads), looked up only while visible. */
@Composable
fun AlbumArt(lookup: com.fidelis.acquisition.AlbumArtLookup, artist: String?, album: String?, seed: String, shape: Shape, modifier: Modifier = Modifier) {
    val img by produceState<ImageBitmap?>(null, artist, album) {
        if (artist.isNullOrBlank() || album.isNullOrBlank()) return@produceState
        val url = lookup.cached(artist, album)?.ifEmpty { null } ?: withContext(Dispatchers.IO) { lookup.thumbnailUrl(artist, album) } ?: return@produceState
        remoteArt[url]?.let { value = it; return@produceState }
        value = withContext(Dispatchers.IO) { lookup.image(url)?.let { b -> runCatching { ImageIO.read(ByteArrayInputStream(b))?.toComposeImageBitmap() }.getOrNull() } }
            ?.also { remoteArt[url] = it }
    }
    Box(modifier.clip(shape), contentAlignment = Alignment.Center) {
        val i = img
        if (i != null) Image(i, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Placeholder(seed)
    }
}
