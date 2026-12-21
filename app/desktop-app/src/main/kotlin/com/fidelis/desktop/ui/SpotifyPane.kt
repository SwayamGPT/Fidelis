package com.fidelis.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.spotify.SpotifyUi
import com.fidelis.spotify.SpotifyItem
import com.fidelis.spotify.StreamingState
import java.net.URI

private fun openLink(url: String) { runCatching { java.awt.Desktop.getDesktop().browse(URI(url)) } }

@Composable
fun SpotifyPane(app: DesktopApp, sp: SpotifyUi, modifier: Modifier) {
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when {
            sp.clientId == null -> {
                var id by remember { mutableStateOf("") }
                Text("Spotify (optional). Fidelis remote-controls the Spotify app; Spotify audio never passes through Fidelis and is never bit-perfect.")
                Text("This build has no Spotify Client ID. Add the repository variable SPOTIFY_CLIENT_ID on GitHub and release again, or paste the Client ID here.",
                    style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(id, { id = it }, label = { Text("Client ID") }, singleLine = true, modifier = Modifier.width(420.dp))
                    Button(onClick = { app.setSpotifyClientId(id) }, enabled = id.isNotBlank()) { Text("Save") }
                }
                SpotifySetupCard()
            }
            !sp.loggedIn -> {
                Text("Spotify", style = MaterialTheme.typography.headlineMedium)
                Text("Connect your Spotify account (Premium). Fidelis remote-controls the Spotify app and stores only the login token; Spotify audio is never bit-perfect.",
                    color = Fx.TextDim)
                Button(onClick = { app.spotifyLogin() }, enabled = !sp.busy, shape = androidx.compose.foundation.shape.RoundedCornerShape(50)) {
                    Text(if (sp.busy) "Waiting for your browser…" else "Connect Spotify")
                }
                SpotifySetupCard()
            }
            else -> {
                var q by remember { mutableStateOf("") }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(q, { q = it }, label = { Text("Search Spotify") }, singleLine = true, modifier = Modifier.width(420.dp))
                    Button(onClick = { app.spotifySearch(q) }, enabled = q.isNotBlank() && !sp.busy) { Text("Search") }
                    TextButton(onClick = { app.spotify.logout() }) { Text("Disconnect") }
                }
                Text("Results come live from Spotify and are not saved to your library.", style = MaterialTheme.typography.labelSmall)
                LazyColumn {
                    items(sp.results, key = { it.uri }) { item -> SpotifyRow(item) { app.playSpotify(item) } }
                }
            }
        }
    }
}

@Composable
private fun SpotifyRow(item: SpotifyItem, onPlay: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onPlay).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RemoteImage(item.coverUrl, item.album, Modifier.size(48.dp))
        Column(Modifier.weight(1f)) {
            Text(item.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(item.artists.joinToString() + " · " + item.album, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(formatMs(item.durationMs), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { openLink(item.link) }) { Text("Open in Spotify") }
    }
}

/** Shown while Spotify plays: cover art, metadata, attribution and a link back (Policy II.4, II.5). */
@Composable
fun SpotifyNowPlaying(app: DesktopApp, s: StreamingState) {
    val item = s.item ?: return
    var drag by remember { mutableStateOf<Float?>(null) }
    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        RemoteImage(item.coverUrl, item.album, Modifier.size(96.dp))
        Column(Modifier.weight(1f)) {
            Text(item.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(item.artists.joinToString() + " · " + item.album, style = MaterialTheme.typography.bodySmall, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatMs(drag?.toLong() ?: s.positionMs), style = MaterialTheme.typography.bodySmall)
                Slider(drag ?: s.positionMs.toFloat(), { drag = it }, Modifier.weight(1f).padding(horizontal = 8.dp),
                    valueRange = 0f..item.durationMs.coerceAtLeast(1).toFloat(),
                    onValueChangeFinished = { drag?.let { v -> app.spotifyAction { it.seek(v.toLong()) } }; drag = null })
                Text(formatMs(item.durationMs), style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Spotify", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                Text(item.attribution + (s.device?.let { " · playing on $it" } ?: "") + " · played by the Spotify app, not by Fidelis' bit-perfect engine", style = MaterialTheme.typography.labelSmall)
                TextButton(onClick = { openLink(item.link) }) { Text("Open in Spotify") }
            }
        }
        OutlinedButton(onClick = { app.spotifyAction { it.previous() } }) { Text("⏮") }
        Button(onClick = { app.toggleSpotify() }) { Text(if (s.playing) "Pause" else "Play") }
        OutlinedButton(onClick = { app.spotifyAction { it.next() } }) { Text("⏭") }
    }
}

/** The one-time Spotify dashboard entries, with copy buttons (Spotify has no API to set them). */
@Composable
fun SpotifySetupCard() {
    fun copy(text: String) = java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
    Column(Modifier.widthIn(max = 720.dp).background(Fx.Surface, androidx.compose.foundation.shape.RoundedCornerShape(16.dp)).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("One-time Spotify dashboard setup", style = MaterialTheme.typography.titleMedium)
        Text("In your app at developer.spotify.com → Settings → Edit, add these Redirect URIs, then Save. If login fails with \"Invalid redirect URI\", this is what's missing.",
            style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
        listOf("Windows" to com.fidelis.spotify.SpotifySetup.DESKTOP_REDIRECT, "Phone" to com.fidelis.spotify.SpotifySetup.ANDROID_REDIRECT,
            "Android package" to com.fidelis.spotify.SpotifySetup.ANDROID_PACKAGE).forEach { (label, value) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.width(130.dp), style = MaterialTheme.typography.labelMedium, color = Fx.TextFaint)
                Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { copy(value) }) { Text("Copy") }
            }
        }
        Text("The Android package's SHA-1 fingerprint is in each GitHub release's notes and on the phone's Spotify screen.", style = MaterialTheme.typography.bodySmall, color = Fx.TextFaint)
        TextButton(onClick = { openLink(com.fidelis.spotify.SpotifySetup.DASHBOARD_URL) }) { Text("Open the Spotify dashboard") }
    }
}
