package com.fidelis.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.hub.api.AlbumDto
import com.fidelis.player.hub.HubRepository
import com.fidelis.player.hub.HubScreenState
import com.fidelis.playback.QueueItem
import java.text.DateFormat
import java.util.Date

private fun AlbumDto.bestFileIds() = tracks.mapNotNull { at -> at.track.files.filter { it.state == "OK" }.maxByOrNull { it.format.bitsPerSample * 1_000_000 + it.format.sampleRate }?.id }

@Composable
fun HubScreen(repo: HubRepository, onBack: () -> Unit, onPlay: (List<QueueItem>, Int) -> Unit) {
    val ui by repo.ui.collectAsState()
    var album by remember { mutableStateOf<AlbumDto?>(null) }
    var acquire by remember { mutableStateOf(false) }
    BackHandler(enabled = album != null) { album = null }
    BackHandler(enabled = acquire) { acquire = false }
    LaunchedEffect(ui.paired?.deviceId) { if (ui.paired != null) repo.syncNow() }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { if (album != null) album = null else if (acquire) acquire = false else onBack() }) { Text(if (album != null || acquire) "‹ Hub" else "‹ Library") }
            Text(ui.paired?.hubName ?: "Hub", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f), maxLines = 1)
            if (ui.paired != null && album == null && !acquire) {
                TextButton(onClick = { acquire = true }) { Text("Get FLACs") }
                TextButton(onClick = { repo.syncNow() }, enabled = ui.busy == null) { Text("Sync") }
            }
        }
        (ui.busy ?: ui.message)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (ui.busy != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error) }
        when {
            ui.paired == null -> PairPanel(repo)
            album != null -> AlbumPanel(repo, ui, album!!, onPlay)
            acquire -> AcquirePanel(repo, ui)
            else -> {
                StatusLine(ui)
                LazyColumn(Modifier.weight(1f)) {
                    items(ui.albums, key = { it.id }) { a ->
                        val ids = a.bestFileIds()
                        val pinned = ids.isNotEmpty() && ids.all { it in ui.pinned }
                        Row(Modifier.fillMaxWidth().clickable { album = a }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(a.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(listOfNotNull(a.artist, a.year?.toString()).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                            }
                            if (pinned) Text("on phone", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                Settings(repo, ui)
            }
        }
    }
}

@Composable
private fun PairPanel(repo: HubRepository) {
    var link by remember { mutableStateOf("") }
    Text("Pair with your Fidelis hub. On the PC run `fidelis-hub pair` and paste the pairing link it prints. " +
        "The link carries the hub's certificate fingerprint: this phone will trust only that certificate.")
    OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(), label = { Text("fidelis-pair:?code=…") }, minLines = 2)
    Button(onClick = { repo.pair(link) }, enabled = link.isNotBlank()) { Text("Pair") }
}

@Composable
private fun StatusLine(ui: HubScreenState) {
    val sync = ui.lastSync?.let { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)) } ?: "never"
    val state = when (ui.reachable) { true -> "connected"; false -> "offline"; null -> "…" }
    Text("$state · synced $sync · ${ui.albums.size} albums · ${ui.offline.size} files on phone (${ui.offlineBytes / 1_000_000} MB)",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun AlbumPanel(repo: HubRepository, ui: HubScreenState, a: AlbumDto, onPlay: (List<QueueItem>, Int) -> Unit) {
    val ids = a.bestFileIds()
    val pinned = ids.isNotEmpty() && ids.all { it in ui.pinned }
    Text(a.title, style = MaterialTheme.typography.titleMedium)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(listOfNotNull(a.artist, a.year?.toString()).joinToString(" · "), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        TextButton(onClick = { repo.pinAlbum(a, !pinned) }, enabled = ui.busy == null || pinned) { Text(if (pinned) "Unpin" else "Keep on phone") }
    }
    val items = a.tracks.map { repo.queueItem(it.track, a.title) }
    LazyColumn {
        items(a.tracks.indices.toList()) { i ->
            val t = a.tracks[i]
            val onPhone = t.track.files.any { it.id in ui.offline }
            Row(Modifier.fillMaxWidth().clickable { onPlay(items, i) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t.position.toString(), Modifier.padding(end = 12.dp), style = MaterialTheme.typography.bodySmall)
                Text(t.track.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (onPhone) "phone" else "hub", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun Settings(repo: HubRepository, ui: HubScreenState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Stream from the hub on mobile data", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Switch(ui.streamOnMetered, repo::setStreamOnMetered)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Suggest Spotify for tracks not in the library (you confirm each time)", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Switch(ui.spotifyFallback, repo::setSpotifyFallback)
    }
    TextButton(onClick = { repo.unpair() }) { Text("Unpair this phone") }
}

/** Ask the hub for a FLAC. Identity comes from MusicBrainz; uncertain matches wait for your pick. */
@Composable
private fun AcquirePanel(repo: HubRepository, ui: HubScreenState) {
    LaunchedEffect(Unit) { while (true) { repo.refreshDownloads(); kotlinx.coroutines.delay(3000) } }
    var artist by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var albumName by remember { mutableStateOf("") }
    OutlinedTextField(artist, { artist = it }, Modifier.fillMaxWidth(), label = { Text("Artist") }, singleLine = true)
    OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text("Title") }, singleLine = true)
    OutlinedTextField(albumName, { albumName = it }, Modifier.fillMaxWidth(), label = { Text("Album (optional)") }, singleLine = true)
    Button(onClick = { repo.requestDownload(artist, title, albumName); title = "" }, enabled = artist.isNotBlank() && title.isNotBlank()) { Text("Ask the hub") }
    Text("The hub finds, verifies (frame CRCs, MD5, duration) and imports it; it appears after the next sync. Only acquire music you have the right to.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val list = ui.downloads
    if (list == null) { Text("Loading the hub's queue…", style = MaterialTheme.typography.bodySmall); return }
    LazyColumn {
        items(list.sortedByDescending { it.updatedAt }, key = { it.id }) { d ->
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${d.artist} — ${d.title}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(d.state + (d.error?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall,
                            color = if (d.state in setOf("NotFound", "Rejected", "Failed")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (d.state !in setOf("Available", "NotFound", "Rejected", "Failed")) TextButton(onClick = { repo.cancelDownload(d.id) }) { Text("Cancel") }
                }
                if (d.state == "AwaitingSelection") d.candidates.forEach { c ->
                    Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(c.filename.substringAfterLast('\\').substringAfterLast('/'), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(listOfNotNull(c.format, "score %.2f".format(java.util.Locale.ROOT, c.score)).joinToString(" · ") +
                                (if (c.reasons.isNotEmpty()) " · " + c.reasons.joinToString(", ") else ""), style = MaterialTheme.typography.labelSmall)
                        }
                        TextButton(onClick = { repo.selectCandidate(d.id, c.id) }) { Text("Use") }
                    }
                }
            }
        }
    }
}
