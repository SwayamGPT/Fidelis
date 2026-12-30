package com.fidelis.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.acquire.TorrentRow
import com.fidelis.torrent.AddSheet
import com.fidelis.torrent.discovery.RelevanceFilter

/** BitTorrent (experimental): add a magnet or a .torrent, search your indexers, pick audio files, manage seeding. */
@Composable
fun TorrentPage(app: DesktopApp, openSettings: () -> Unit) {
    val acq by app.acquire.state.collectAsState()
    val t = acq.torrent
    val pad = Fx.t.spacing.page.dp
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { PageTitle("Torrents", "Experimental · every file is verified before it reaches your library") }
        if (!t.settings.enabled) {
            item {
                Column(Modifier.padding(horizontal = pad).widthIn(max = 760.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("BitTorrent is off. Turn it on in Settings → BitTorrent (experimental).", color = Fx.c.textSecondary)
                    OutlinedButton(onClick = openSettings, shape = Fx.shape(8)) { Text("Open Settings") }
                }
            }
            return@LazyColumn
        }
        item {
            var magnet by remember { mutableStateOf("") }
            Column(Modifier.padding(horizontal = pad).widthIn(max = 900.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Downloading and seeding shows your IP address to every peer in the swarm.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(magnet, { magnet = it }, label = { Text("Paste a magnet link") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedButton(enabled = magnet.startsWith("magnet:?"), onClick = { app.acquire.addMagnet(magnet); magnet = "" }, shape = Fx.shape(8)) { Text("Add") }
                    OutlinedButton(onClick = {
                        val d = java.awt.FileDialog(null as java.awt.Frame?, "Open a .torrent file", java.awt.FileDialog.LOAD).apply { setFilenameFilter { _, n -> n.endsWith(".torrent", true) }; isVisible = true }
                        d.file?.let { app.acquire.openTorrentFile(java.io.File(d.directory, it)) }
                    }, shape = Fx.shape(8)) { Text("Open .torrent…") }
                }
                if (t.settings.archiveEnabled || t.settings.indexers.isNotEmpty()) {
                    var q by remember { mutableStateOf("") }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(q, { q = it }, label = { Text(if (t.settings.indexers.isEmpty()) "Search the Internet Archive (artist, album)" else "Search the Internet Archive and your indexers") }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedButton(enabled = com.fidelis.acquisition.SearchText.searchable(q) && !t.searching, onClick = { app.acquire.searchTorrents(q) }, shape = Fx.shape(8)) { Text(if (t.searching) "Searching…" else "Search") }
                    }
                }
                t.busy?.let { Text(it, color = Fx.c.textSecondary, style = MaterialTheme.typography.bodySmall) }
                t.error?.let { Text(it, color = Fx.c.error, style = MaterialTheme.typography.bodySmall) }
            }
        }
        t.sheet?.let { sheet -> item { AddSheetCard(sheet, t.settings.seedByDefault, sheet.preselected(acq.settings.formatPolicy.order, acq.settings.allowLossy), { picked, seed -> app.acquire.pickTorrentFiles(sheet, picked, seed) }, { app.acquire.cancelSheet() },
            play = { f -> app.acquire.streamTorrentFile(sheet, f)?.let { app.player?.playStreams(listOf(it)) } }) } }
        if (t.results.isNotEmpty()) {
            item { Text("RESULTS · music only", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary, modifier = Modifier.padding(pad, 16.dp, pad, 4.dp)) }
            items(t.results, key = { it.indexer + "|" + (it.result.provenance.resultId ?: it.title) }) { r ->
                Row(Modifier.padding(horizontal = pad, vertical = 4.dp).widthIn(max = 900.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(r.indexer, r.licence, r.size?.let { mb(it) }, r.seeders?.let { "$it seeders" }, if (r.audioCategory) null else "category unknown · audio files found").joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                    }
                    if (r.result.provenance.source == "Internet Archive") TextButton(onClick = { app.acquire.playArchive(r) { items -> app.player?.playStreams(items) } }) { Text("Play") }
                    TextButton(onClick = { app.acquire.addResult(r) }) { Text("Choose files") }
                }
            }
        }
        item { Text("TORRENTS", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary, modifier = Modifier.padding(pad, 20.dp, pad, 4.dp)) }
        if (t.groups.isEmpty()) item { Text("Nothing yet.", color = Fx.c.textSecondary, modifier = Modifier.padding(horizontal = pad)) }
        items(t.groups, key = { it.groupId }) { g -> GroupRow(g, { app.acquire.setSeeding(g.groupId, it) }, { del -> app.acquire.removeTorrent(g.groupId, del) }) }
    }
}

@Composable
internal fun AddSheetCard(sheet: AddSheet, seedDefault: Boolean, initial: Set<Int>, onPick: (Set<Int>, Boolean) -> Unit, onCancel: () -> Unit,
                          play: (com.fidelis.torrent.TorrentFile) -> Unit = {}) {
    var picked by remember(sheet.groupId) { mutableStateOf(initial) }
    var seed by remember(sheet.groupId) { mutableStateOf(seedDefault) }
    Column(Modifier.padding(Fx.t.spacing.page.dp, 12.dp).widthIn(max = 900.dp).fillMaxWidth().fxCard(Fx.shape(14), high = true).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(sheet.title ?: "Add torrent", style = MaterialTheme.typography.titleMedium)
        val hidden = sheet.files.size - sheet.selectable.size
        Text("Pick the tracks to download. Only audio files can be picked; artwork in the album folder is used as its cover." +
            (if (hidden > 0) " $hidden other ${if (hidden == 1) "file" else "files"} (video, programs, archives) not shown." else ""),
            style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        sheet.selectable.forEach { f ->
            val audio = RelevanceFilter.ext(f.path) in RelevanceFilter.AUDIO
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(f.index in picked, { on -> picked = if (on) picked + f.index else picked - f.index }, enabled = audio)
                Text(f.path, style = MaterialTheme.typography.bodyMedium, color = if (audio) Fx.c.onSurface else Fx.c.textTertiary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(size(f.length), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                if (audio) TextButton(onClick = { play(f) }) { Text("Play") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Seed this torrent", modifier = Modifier.weight(1f))
            Switch(seed, { seed = it })
        }
        Text("Needs about ${mb(sheet.audio.filter { it.index in picked }.sumOf { it.length } * 2)} free (download plus library copy) and the reserve on each drive.",
            style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = picked.isNotEmpty() && picked.size <= 200, onClick = { onPick(picked, seed) }, shape = Fx.shape(8)) {
                Text("Download ${picked.size} ${if (picked.size == 1) "track" else "tracks"}")
            }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

@Composable
internal fun GroupRow(g: TorrentRow, onSeed: (Boolean) -> Unit, onRemove: (Boolean) -> Unit) {
    var confirm by remember(g.groupId) { mutableStateOf(false) }
    Column(Modifier.padding(Fx.t.spacing.page.dp, 6.dp).widthIn(max = 900.dp).fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(g.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val state = when { g.complete && g.seeding -> "Seeding"; g.complete -> "Complete"; g.paused -> "Paused"; g.queued -> "Queued"; else -> "Downloading ${(g.progress * 100).toInt()}%" }
                Text(listOfNotNull(state, "${g.files} files", g.peers?.let { "$it peers" }, g.downBps?.takeIf { it > 0 }?.let { "↓ ${it / 1024} KB/s" }, g.upBps?.takeIf { it > 0 }?.let { "↑ ${it / 1024} KB/s" }).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            }
            Text("Seed", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            Spacer(Modifier.width(6.dp))
            Switch(g.seeding, onSeed)
            TextButton(onClick = { confirm = !confirm }) { Text("Remove", color = Fx.c.textSecondary) }
        }
        if (!g.complete) LinearProgressIndicator(progress = { g.progress.coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 4.dp).height(3.dp), drawStopIndicator = {})
        if (confirm) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (g.seeding) "Stop seeding first." else "Your library copies stay either way.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(enabled = !g.seeding, onClick = { onRemove(false) }) { Text("Remove, keep the download") }
            TextButton(enabled = !g.seeding, onClick = { onRemove(true) }) { Text("Remove and delete the download", color = Fx.c.error) }
        }
    }
}

private fun size(b: Long) = if (b < 1_000_000) "${(b + 999) / 1000} KB" else mb(b)
