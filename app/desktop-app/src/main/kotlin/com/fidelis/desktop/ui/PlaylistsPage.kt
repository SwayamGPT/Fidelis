package com.fidelis.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.desktop.AppState
import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.library.Collections

/** Favourites, Recently played, Most played and your playlists (Windows). */
@Composable
fun PlaylistsPage(app: DesktopApp, st: AppState) {
    val dc = app.collections
    val c = dc.collections
    var refresh by remember { mutableStateOf(0) }
    var open by remember { mutableStateOf<Pair<String, Long?>?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    val o = open
    Column(Modifier.fillMaxSize().padding(Fx.t.spacing.page.dp).widthIn(max = 900.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (o == null) {
            val lists = remember(refresh) { c.playlists() }
            var name by remember { mutableStateOf("") }
            PageTitle("Playlists", "Favourites, history and your playlists")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { open = "Recently played" to null }, shape = Fx.pill) { Text("Recently played") }
                OutlinedButton(onClick = { open = "Most played" to null }, shape = Fx.pill) { Text("Most played") }
            }
            LazyColumn(Modifier.weight(1f)) {
                items(lists, key = { it.id }) { p ->
                    Row(Modifier.fillMaxWidth().clickable { open = p.name to p.id }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (p.favourites) "♥" else "≡", color = if (p.favourites) MaterialTheme.colorScheme.primary else Fx.c.textSecondary, modifier = Modifier.width(Fx.t.spacing.page.dp))
                        Text(p.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Text("${p.entries} tracks", color = Fx.c.textSecondary)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text("New playlist name") })
                Button(onClick = { if (name.isNotBlank()) { c.create(name); name = ""; refresh++ } }, enabled = name.isNotBlank()) { Text("Create") }
            }
            return@Column
        }
        val tracks = remember(o, refresh, st.albums) {
            dc.refresh()
            val ats = when {
                o.second != null -> c.tracks(o.second!!, dc.all)
                o.first == "Recently played" -> c.recentlyPlayed(dc.all)
                else -> c.mostPlayed(dc.all)
            }
            ats to dc.desktopTracks(ats, st.albums)
        }
        val (ats, playable) = tracks
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { open = null }) { Text("‹ Playlists") }
            Text(o.first, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            Button(onClick = { app.playLocal(playable, 0) }, enabled = playable.isNotEmpty(), shape = Fx.pill) { Icon(FIcons.Play, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Play") }
            OutlinedButton(onClick = { app.player?.shufflePlay(playable) }, enabled = playable.isNotEmpty(), shape = Fx.pill) { Icon(FIcons.Shuffle, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Shuffle") }
            TextButton(onClick = {
                val fc = javax.swing.JFileChooser().apply { dialogTitle = "Export playlist"; selectedFile = java.io.File("${o.first}.m3u8") }
                if (fc.showSaveDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) {
                    fc.selectedFile.writeText(c.m3u8(o.first, ats)); note = "Saved ${fc.selectedFile.name}"
                }
            }, enabled = ats.isNotEmpty()) { Text("Export M3U8…") }
            if (o.second != null && o.first != Collections.FAVOURITES) TextButton(onClick = { c.delete(o.second!!); open = null; refresh++ }) { Text("Delete playlist", color = Fx.c.error) }
        }
        note?.let { Text(it, color = Fx.c.textSecondary) }
        if (ats.size > playable.size) Text("${ats.size - playable.size} track(s) are in another folder: open that folder to play them.", color = Fx.c.textTertiary, style = MaterialTheme.typography.bodySmall)
        if (ats.isEmpty()) Text(if (o.second == null) "Nothing played yet." else "Empty. Use “Add to playlist…” on an album or a track.", color = Fx.c.textSecondary)
        LazyColumn(Modifier.weight(1f)) {
            itemsIndexed(ats, key = { i, t -> "${t.file_id}#$i" }) { _, t ->
                val d = playable.firstOrNull { p -> dc.trackOf(p)?.file_id == t.file_id }
                Row(Modifier.fillMaxWidth().clickable(enabled = d != null) { d?.let { app.playLocal(playable, playable.indexOf(it)) } }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(t.title + " · " + t.artist_name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (d != null) Fx.c.onSurface else Fx.c.textTertiary)
                    if (o.second != null) TextButton(onClick = { c.removeRecording(o.second!!, t.recording_id); refresh++ }) { Text("Remove", color = Fx.c.textTertiary) }
                }
            }
        }
    }
}

/** Picks a playlist (or makes a new one) for [tracks]. */
@Composable
fun AddToPlaylistDialog(app: DesktopApp, tracks: List<DesktopTrack>, onClose: () -> Unit) {
    val dc = app.collections
    val lists = remember { dc.collections.playlists() }
    var name by remember { mutableStateOf("") }
    fun add(id: Long) { dc.refresh(); dc.collections.add(id, tracks.mapNotNull { dc.trackOf(it) }); onClose() }
    AlertDialog(onDismissRequest = onClose, containerColor = Fx.c.surfaceOverlay, title = { Text("Add to playlist") },
        text = {
            Column {
                lists.forEach { p -> Text("${p.name} · ${p.entries}", Modifier.fillMaxWidth().clickable { add(p.id) }.padding(vertical = 8.dp)) }
                OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text("New playlist name") }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = { add(dc.collections.create(name)) }, enabled = name.isNotBlank()) { Text("Create and add") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}

/** Heart toggle for the playing track. */
@Composable
fun FavouriteButton(app: DesktopApp, t: DesktopTrack) {
    val dc = app.collections
    var fav by remember(t.key) { mutableStateOf(runCatching { dc.trackOf(t)?.let { dc.collections.isFavourite(it) } }.getOrNull() ?: false) }
    TextButton(onClick = { dc.refresh(); dc.trackOf(t)?.let { fav = dc.collections.toggleFavourite(it) } }) {
        Text(if (fav) "♥ Favourite" else "♡ Favourite", color = if (fav) MaterialTheme.colorScheme.primary else Fx.c.textSecondary)
    }
}
