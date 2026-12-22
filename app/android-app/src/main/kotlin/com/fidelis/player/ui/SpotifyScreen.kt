package com.fidelis.player.ui

import com.fidelis.player.ui.theme.Fx

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.player.spotify.AndroidSpotify
import com.fidelis.player.spotify.SPOTIFY_REDIRECT_URI
import com.fidelis.spotify.SpotifyItem
import com.fidelis.spotify.StreamingState
import com.fidelis.spotify.TtlCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URL

/** Cover art: in memory for a few minutes, never on disk (Spotify Terms IV.3.2). */
private val covers = TtlCache<String, ImageBitmap>(ttlMs = 10 * 60_000, max = 60)

@Composable
fun Cover(url: String?, modifier: Modifier) {
    val bmp by produceState<ImageBitmap?>(null, url) {
        value = url?.let { u ->
            covers.get(u) ?: withContext(Dispatchers.IO) {
                runCatching { URL(u).openStream().use { BitmapFactory.decodeStream(it) }?.asImageBitmap() }.getOrNull()
            }?.also { covers.put(u, it) }
        }
    }
    val b = bmp
    if (b != null) Image(b, null, modifier, contentScale = ContentScale.Crop) else Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
}

@Composable
private fun openLink(): (String) -> Unit {
    val ctx = LocalContext.current
    return { url -> runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
}

@Composable
fun SpotifyScreen(spotify: AndroidSpotify, onBack: () -> Unit) {
    val ui by spotify.ui.collectAsState()
    val open = openLink()
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Library") }
            Text("Spotify", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (ui.loggedIn) TextButton(onClick = { spotify.logout() }) { Text("Disconnect") }
        }
        ui.message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        when {
            ui.clientId == null -> {
                var id by remember { mutableStateOf("") }
                Text("Optional. Fidelis remote-controls the Spotify app; Spotify audio never passes through Fidelis and is not bit-perfect.")
                Text("This build has no Spotify Client ID. Add the repository variable SPOTIFY_CLIENT_ID on GitHub and release again, or paste the Client ID here.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(id, { id = it }, Modifier.fillMaxWidth(), label = { Text("Client ID") }, singleLine = true)
                Button(onClick = { spotify.configure(id) }, enabled = id.isNotBlank()) { Text("Save") }
                SpotifySetupCard()
            }
            !ui.loggedIn -> {
                Text("Connect your Spotify account (Premium). Fidelis remote-controls the Spotify app and stores only the login token; Spotify audio is never bit-perfect.")
                Button(onClick = { spotify.login() }, enabled = !ui.busy, modifier = Modifier.fillMaxWidth()) { Text(if (ui.busy) "Waiting for Spotify…" else "Connect Spotify") }
                Text(if (ui.builtIn) "Client ID: built into this release" else "Client ID: entered on this phone",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SpotifySetupCard()
            }
            else -> {
                var q by remember { mutableStateOf("") }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(q, { q = it }, Modifier.weight(1f), label = { Text("Search Spotify") }, singleLine = true)
                    Button(onClick = { spotify.search(q) }, enabled = q.isNotBlank() && !ui.busy) { Text("Search") }
                }
                Text("Live results, not saved to your library · ${ui.backend}", style = MaterialTheme.typography.labelSmall)
                LazyColumn {
                    items(ui.results, key = { it.uri }) { item ->
                        Row(Modifier.fillMaxWidth().clickable { spotify.play(item) }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Cover(item.coverUrl, Modifier.size(48.dp))
                            Column(Modifier.weight(1f)) {
                                Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(item.artists.joinToString() + " · " + item.album, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = { open(item.link) }) { Text("Open") }
                        }
                    }
                }
            }
        }
    }
}

/** Shown while Spotify plays: cover art, metadata, attribution and a link back (Policy II.4, II.5). */
@Composable
fun SpotifyNowPlaying(spotify: AndroidSpotify, st: StreamingState, meta: SpotifyItem) {
    val open = openLink()
    var drag by remember { mutableStateOf<Float?>(null) }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Cover(meta.coverUrl, Modifier.size(64.dp))
            Column(Modifier.weight(1f)) {
                Text(meta.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(meta.artists.joinToString() + " · " + meta.album, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { spotify.toggle() }) { Text(if (st.playing) "Pause" else "Play") }
        }
        Slider(drag ?: st.positionMs.toFloat(), { drag = it }, valueRange = 0f..meta.durationMs.coerceAtLeast(1).toFloat(),
            onValueChangeFinished = { drag?.let { v -> spotify.command { it.seek(v.toLong()) } }; drag = null })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Spotify", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Text(" · ${meta.attribution}", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f), maxLines = 2)
            TextButton(onClick = { open(meta.link) }) { Text("Open in Spotify") }
        }
    }
}

/** This app's signing-certificate SHA-1 (what Spotify's dashboard asks for with the package name). */
private fun signingSha1(ctx: android.content.Context): String? = runCatching {
    val info = ctx.packageManager.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
    val cert = info.signingInfo?.apkContentsSigners?.firstOrNull() ?: return null
    java.security.MessageDigest.getInstance("SHA-1").digest(cert.toByteArray()).joinToString(":") { "%02X".format(it) }
}.getOrNull()

/** The one-time Spotify dashboard entries, with copy buttons (Spotify has no API to set them). */
@Composable
fun SpotifySetupCard() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val open = openLink()
    val sha1 = remember { signingSha1(ctx) }
    Column(Modifier.fillMaxWidth().padding(top = 12.dp).background(MaterialTheme.colorScheme.surfaceVariant, com.fidelis.player.ui.theme.Fx.shape(16)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("One-time Spotify dashboard setup", style = MaterialTheme.typography.titleMedium)
        Text("In your app at developer.spotify.com → Settings → Edit, add these and Save. \"Invalid redirect URI\" at login means one is missing.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        listOfNotNull(
            "Redirect URI (phone)" to SPOTIFY_REDIRECT_URI,
            "Redirect URI (Windows)" to com.fidelis.spotify.SpotifySetup.DESKTOP_REDIRECT,
            "Android package" to ctx.packageName,
            sha1?.let { "SHA-1 fingerprint" to it },
        ).forEach { (label, value) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(value)) }) { Text("Copy") }
            }
        }
        TextButton(onClick = { open(com.fidelis.spotify.SpotifySetup.DASHBOARD_URL) }) { Text("Open the Spotify dashboard") }
    }
}
