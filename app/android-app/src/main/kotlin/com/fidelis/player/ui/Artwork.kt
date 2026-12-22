package com.fidelis.player.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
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
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import com.fidelis.codec.flac.ByteSource
import com.fidelis.player.library.openSource
import com.fidelis.playback.ArtPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Embedded cover art (FLAC picture block, or ID3 APIC in DSF/DFF), decoded off the main thread and cached (null = no cover). */
object ArtCache {
    /** Covers by size, not count: at most an eighth of the heap, never over 48 MB (KB units). */
    private val cache = object : LruCache<String, Any>(budgetKb()) {
        override fun sizeOf(key: String, value: Any) = (value as? ImageBitmap)?.let { it.asAndroidBitmap().byteCount / 1024 } ?: 1
    }
    private fun budgetKb() = (minOf(48L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8) / 1024).toInt()

    /** Android asked for memory back: drop half (running low) or all (critical, or app hidden). */
    fun trim(all: Boolean) { if (all) cache.evictAll() else cache.trimToSize(cache.size() / 2); accents.trimToSize(64) }
    private object None

    fun cached(key: String): ImageBitmap? = cache.get(key) as? ImageBitmap

    suspend fun load(key: String, maxPx: Int = 640, open: () -> ByteSource): ImageBitmap? {
        cache.get(key)?.let { return it as? ImageBitmap }
        val img = withContext(Dispatchers.IO) {
            runCatching {
                val pic = com.fidelis.codec.flac.Decoders.open(open()).use { d -> d.pictures.firstOrNull { it.isFrontCover } ?: d.pictures.firstOrNull() } ?: return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(pic.data, 0, pic.data.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= maxPx && bounds.outHeight / (sample * 2) >= maxPx) sample *= 2
                BitmapFactory.decodeByteArray(pic.data, 0, pic.data.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
            }.getOrNull()
        }
        cache.put(key, img ?: None)
        return img
    }

    private val accents = LruCache<String, Int>(256)

    /** The cover accent for a track, computed once per track id and cached. */
    fun accentFor(trackId: String, img: ImageBitmap): Int = accents.get(trackId) ?: run {
        val small = android.graphics.Bitmap.createScaledBitmap(img.asAndroidBitmap(), 48, 48, true)
        val px = IntArray(48 * 48); small.getPixels(px, 0, 48, 0, 0, 48, 48)
        ArtPalette.accent(px).also { accents.put(trackId, it) }
    }

    fun accentOf(img: ImageBitmap?): Color {
        if (img == null) return Color(ArtPalette.FALLBACK)
        val small = android.graphics.Bitmap.createScaledBitmap(img.asAndroidBitmap(), 48, 48, true)
        val px = IntArray(48 * 48); small.getPixels(px, 0, 48, 0, 0, 48, 48)
        return Color(ArtPalette.accent(px))
    }
}

/**
 * Small (96 px) copies of covers for blurred backdrops, keyed by track id, in an LRU bounded by a
 * byte budget (8 MB); evicted bitmaps are recycled. Built off the main thread.
 */
object BackdropCache {
    fun trim() = cache.evictAll()
    private const val PX = 96
    private val cache = object : LruCache<String, android.graphics.Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.byteCount
        override fun entryRemoved(evicted: Boolean, key: String, old: android.graphics.Bitmap, new: android.graphics.Bitmap?) { if (evicted) old.recycle() }
    }

    fun get(trackId: String, img: ImageBitmap): ImageBitmap {
        cache.get(trackId)?.takeIf { !it.isRecycled }?.let { return it.asImageBitmap() }
        val src = img.asAndroidBitmap()
        val k = PX.toFloat() / maxOf(src.width, src.height)
        val small = android.graphics.Bitmap.createScaledBitmap(src, maxOf(1, (src.width * k).toInt()), maxOf(1, (src.height * k).toInt()), true)
        cache.put(trackId, small)
        return small.asImageBitmap()
    }
}

fun localOpener(ctx: Context, path: String): () -> ByteSource = { openSource(ctx, Uri.parse(path)) }

/** Square-ish cover with a generated placeholder (colour from the [seed]) when there is none. */
@Composable
fun Artwork(key: String?, seed: String, shape: Shape, modifier: Modifier = Modifier, open: (() -> ByteSource)? = null) {
    val ctx = LocalContext.current
    val img by produceState(key?.let { ArtCache.cached(it) }, key) {
        if (key != null) value = ArtCache.load(key) { open?.invoke() ?: openSource(ctx, Uri.parse(key)) }
    }
    Box(modifier.clip(shape), contentAlignment = Alignment.Center) {
        val i = img
        if (i != null) Image(i, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Placeholder(seed)
    }
}

@Composable
fun Placeholder(seed: String) {
    val h = (seed.hashCode().toLong() and 0xFFFF) / 65535.0
    val c1 = Color(ArtPalette.fromHsl(h, 0.35, 0.22)); val c2 = Color(ArtPalette.fromHsl((h + 0.08) % 1.0, 0.45, 0.10))
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(c1, c2))), contentAlignment = Alignment.Center) {
        Icon(FIcons.Disc, null, tint = Color.White.copy(alpha = 0.22f), modifier = Modifier.fillMaxWidth(0.38f))
    }
}

/** Downloaded cover thumbnails (by URL), decoded small. */
internal object RemoteArtCache {
    val images = object : LruCache<String, ImageBitmap>(16 * 1024) { override fun sizeOf(key: String, value: ImageBitmap) = value.asAndroidBitmap().byteCount / 1024 }
}

/**
 * An album cover found by name (Soulseek results, downloads): MusicBrainz → Cover Art Archive,
 * looked up only while visible. The generated placeholder stays when there is no match.
 */
@Composable
fun AlbumArt(artist: String?, album: String?, seed: String, shape: Shape, modifier: Modifier = Modifier) {
    val img by produceState<ImageBitmap?>(null, artist, album) {
        if (artist.isNullOrBlank() || album.isNullOrBlank()) return@produceState
        val lookup = com.fidelis.player.acquire.AcquireController.art
        val url = lookup.cached(artist, album)?.ifEmpty { null } ?: withContext(Dispatchers.IO) { lookup.thumbnailUrl(artist, album) } ?: return@produceState
        RemoteArtCache.images.get(url)?.let { value = it; return@produceState }
        value = withContext(Dispatchers.IO) {
            lookup.image(url)?.let { b -> BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = 1 })?.asImageBitmap() }
        }?.also { RemoteArtCache.images.put(url, it) }
    }
    Box(modifier.clip(shape), contentAlignment = Alignment.Center) {
        val i = img
        if (i != null) Image(i, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Placeholder(seed)
    }
}
