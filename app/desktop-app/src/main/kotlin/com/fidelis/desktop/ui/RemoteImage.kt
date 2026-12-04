package com.fidelis.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.fidelis.spotify.TtlCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URL

/** Cover art: held in memory for a few minutes only, never written to disk (Spotify Terms IV.3.2). */
private val images = TtlCache<String, ImageBitmap>(ttlMs = 10 * 60_000, max = 100)

@Composable
fun RemoteImage(url: String?, contentDescription: String, modifier: Modifier) {
    val bmp by produceState<ImageBitmap?>(null, url) {
        value = url?.let { u ->
            images.get(u) ?: withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = URL(u).openStream().use { it.readBytes() }
                    org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
                }.getOrNull()
            }?.also { images.put(u, it) }
        }
    }
    val b = bmp
    if (b != null) Image(b, contentDescription, modifier, contentScale = ContentScale.Crop)
    else Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
}
