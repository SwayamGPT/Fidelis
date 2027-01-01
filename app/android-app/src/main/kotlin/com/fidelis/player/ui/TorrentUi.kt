package com.fidelis.player.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.acquisition.DownloadSettings
import com.fidelis.player.acquire.AcquireController
import com.fidelis.player.acquire.TorrentController
import com.fidelis.torrent.TorrentSettings
import com.fidelis.torrent.discovery.BuiltInIndexerCatalog
import com.fidelis.torrent.discovery.RelevanceFilter
import com.fidelis.player.ui.theme.Fx
import com.fidelis.player.ui.theme.fxCard

private fun size(b: Long) = if (b < 1_000_000) "${(b + 999) / 1000} KB" else if (b < 1_000_000_000) "%.0f MB".format(b / 1e6) else "%.2f GB".format(b / 1e9)

@Composable
private fun Row2(title: String, detail: String?, control: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
        }
        control()
    }
}

@Composable
private fun <T> Pick(current: T, options: List<T>, name: (T) -> String, set: (T) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { menu = true }) { Text(name(current), maxLines = 1) }
        DropdownMenu(menu, { menu = false }) { options.forEach { o -> DropdownMenuItem(text = { Text(name(o)) }, onClick = { menu = false; set(o) }) } }
    }
}

/** Settings → Downloads: format order, lossy as a last resort, minimum quality, Soulseek sharing. */
@Composable
fun DownloadPreferences() {
    val acq by AcquireController.ui.collectAsState()
    val s = acq.settings
    fun set(f: (DownloadSettings) -> DownloadSettings) = AcquireController.setDownloadSettings(f(s))
    Text("Format order (per track; a higher quality tier always wins, then the first format here; never transcoded)", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
    s.formatOrder.forEachIndexed { i, f ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${i + 1}.  $f", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { set { it.copy(formatOrder = it.formatOrder.toMutableList().apply { add(i - 1, removeAt(i)) }) } }, enabled = i > 0) { Text("Up") }
            TextButton(onClick = { set { it.copy(formatOrder = it.formatOrder.toMutableList().apply { add(i + 1, removeAt(i)) }) } }, enabled = i < s.formatOrder.size - 1) { Text("Down") }
        }
    }
    Row2("Lossy files as a last resort", "Off: only lossless files.") { Switch(s.allowLossy, { v -> set { it.copy(allowLossy = v) } }) }
    Row2("Minimum quality", null) { Pick(s.minBits, listOf(null, 16, 24), { it?.let { b -> "$b-bit or better" } ?: "Any" }) { v -> set { it.copy(minBits = v) } } }
    Row2("Share on Soulseek", "On Wi-Fi with enough battery. Peers see your IP address.") { Switch(s.sharing, { v -> set { it.copy(sharing = v) } }) }
    if (s.sharing) {
        Row2("Only verified files", null) { Switch(s.shareOnlyVerified, { v -> set { it.copy(shareOnlyVerified = v) } }) }
        Row2("Upload slots", null) { Pick(s.uploadSlots, listOf(1, 2, 3, 4), { "$it" }) { v -> set { it.copy(uploadSlots = v) } } }
        Row2("Upload speed limit", null) { Pick(s.uploadLimitKBps, listOf(0, 256, 512, 1024), { if (it == 0) "Unlimited" else "$it KB/s" }) { v -> set { it.copy(uploadLimitKBps = v) } } }
    }
    StreamCachePreferences()
}

/**
 * Settings → Downloads → stream cache (spec §8): its size and Clear. Streams play from this cache and
 * never enter the library unless saved; a new size applies after Clear or a restart.
 */
@Composable
fun StreamCachePreferences() {
    var quota by remember { mutableStateOf(com.fidelis.player.acquire.StreamingController.quota()) }
    var used by remember { mutableStateOf(com.fidelis.player.acquire.StreamingController.hub?.usedBytes() ?: 0L) }
    val gb = 1L shl 30
    Row2("Stream cache", "Songs you play without downloading. ${"%.1f".format(java.util.Locale.ROOT, used / gb.toDouble())} GB used.") {
        Pick(quota, listOf(1 * gb, 2 * gb, 5 * gb, 10 * gb, 20 * gb), { "${it / gb} GB" }) { v -> quota = v; com.fidelis.player.acquire.StreamingController.setQuota(v) }
    }
    var reserved by remember { mutableStateOf(com.fidelis.player.acquire.StreamingController.reservedShare()) }
    Row2("Kept for playing and next", "Part of the cache only the current and next songs may use (at least 512 MB).") {
        Pick(reserved, listOf(0.1, 0.25, 0.5), { "${(it * 100).toInt()} %" }) { v -> reserved = v; com.fidelis.player.acquire.StreamingController.setReservedShare(v) }
    }
    Row2("Clear the stream cache", "Songs being played are kept.") {
        androidx.compose.material3.TextButton(onClick = { com.fidelis.player.acquire.StreamingController.clearCache(); used = com.fidelis.player.acquire.StreamingController.hub?.usedBytes() ?: 0L }) { Text("Clear") }
    }
}

/** Settings → BitTorrent (experimental). */
@Composable
fun TorrentPreferences() {
    val t by TorrentController.ui.collectAsState()
    val s = t.settings
    fun set(f: (TorrentSettings) -> TorrentSettings) = TorrentController.setSettings(f(s))
    if (!t.available) { Text("Not available in this build.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary); return }
    var notice by remember { mutableStateOf(false) }
    Row2("BitTorrent", "Experimental. Magnets, .torrent files and your own Torznab indexers. Every file is verified before it reaches your library.") {
        Switch(s.enabled, { v -> if (v && !s.noticeAccepted) notice = true else set { it.copy(enabled = v) } })
    }
    if (notice) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Downloading and seeding over BitTorrent shows your IP address to every peer in the swarm. Only download and share what you have the right to.", style = MaterialTheme.typography.bodySmall)
        Row { OutlinedButton(onClick = { notice = false; set { it.copy(enabled = true, noticeAccepted = true) } }) { Text("I understand") }; TextButton(onClick = { notice = false }) { Text("Not now") } }
    }
    t.error?.let { Text(it, color = Fx.c.error, style = MaterialTheme.typography.bodySmall) }
    if (!s.enabled) return
    Text("Built-in music sources", style = MaterialTheme.typography.titleSmall)
    BuiltInIndexerCatalog.providers.forEach { provider ->
        val enabled = provider.id in s.enabledBuiltInIndexerIds
        Row2(provider.name, provider.description + " " + provider.rightsNote) {
            Switch(enabled, { on ->
                set { current -> current.copy(
                    builtInIndexerIds = current.enabledBuiltInIndexerIds.toMutableSet().apply {
                        if (on) add(provider.id) else remove(provider.id)
                    },
                    archiveEnabled = if (provider.id == "archive.org") on else current.archiveEnabled,
                ) }
            })
        }
    }
    Row2("Seed new torrents", "Only while Fidelis is open or a transfer is running; Android does not allow seeding in the background indefinitely.") { Switch(s.seedByDefault, { v -> set { it.copy(seedByDefault = v) } }) }
    Row2("Use mobile data", "Off: torrent transfers wait for Wi-Fi.") { Switch(s.mobileData, { v -> set { it.copy(mobileData = v) } }) }
    Row2("Allow LAN peers", null) { Switch(s.allowLan, { v -> set { it.copy(allowLan = v) } }) }
    Row2("Download limit", null) { Pick(s.downloadLimitKBps, listOf(0, 512, 1024, 4096), { if (it == 0) "Unlimited" else "$it KB/s" }) { v -> set { it.copy(downloadLimitKBps = v) } } }
    Row2("Upload limit", null) { Pick(s.uploadLimitKBps, listOf(0, 128, 512, 1024), { if (it == 0) "Unlimited" else "$it KB/s" }) { v -> set { it.copy(uploadLimitKBps = v) } } }
    Row2("Space kept free", null) { Pick(s.reserveGb, listOf(1, 2, 5, 10), { "$it GB" }) { v -> set { it.copy(reserveGb = v) } } }
    Text("Torznab indexers (keys kept in the Android Keystore)", style = MaterialTheme.typography.titleSmall)
    s.indexers.forEachIndexed { i, ix ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(ix.name); Text(ix.url, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                com.fidelis.torrent.discovery.TorznabConfig.addressHint(ix.url)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.error) }
            }
            TextButton(onClick = { set { it.copy(indexers = it.indexers.filterIndexed { k, _ -> k != i }) } }) { Text("Remove") }
        }
    }
    var name by remember { mutableStateOf("") }; var url by remember { mutableStateOf("") }; var key by remember { mutableStateOf("") }
    OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(url, { url = it }, label = { Text("Torznab URL (https)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(key, { key = it }, label = { Text("API key") }, singleLine = true, modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation())
    val remoteHttp = TorrentController.remoteHttp(url)
    com.fidelis.torrent.discovery.TorznabConfig.addressHint(url)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.error) }
    var confirm by remember { mutableStateOf(false) }
    if (remoteHttp && key.isNotBlank()) Row2("Plain HTTP to a remote indexer", "The key would travel unencrypted.") { Switch(confirm, { confirm = it }) }
    OutlinedButton(enabled = name.isNotBlank() && (url.startsWith("https://") || url.startsWith("http://")) && (!remoteHttp || key.isBlank() || confirm), onClick = {
        val ref = if (key.isBlank()) null else java.util.UUID.randomUUID().toString()
        ref?.let { TorrentController.saveIndexerKey(it, key) }
        set { it.copy(indexers = it.indexers + TorrentSettings.Indexer(name.trim(), url.trim(), ref, confirm)) }
        name = ""; url = ""; key = ""; confirm = false
    }) { Text("Add indexer") }
    ProwlarrImportForm()
}

/** Import from Prowlarr: the user's own Prowlarr's music indexers, added as Torznab indexers in one step. */
@Composable
private fun ProwlarrImportForm() {
    var url by remember { mutableStateOf("") }; var key by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }; var result by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }
    Text("Import from Prowlarr", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
    Text("If you run Prowlarr, Fidelis adds its enabled torrent indexers that carry music, all with its API key (Prowlarr → Settings → General). On the same Wi-Fi use your computer's address, e.g. http://192.168.1.10:9696.",
        style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
    OutlinedTextField(url, { url = it.trim() }, label = { Text("Prowlarr address") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(key, { key = it }, label = { Text("API key") }, singleLine = true, modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation())
    val remoteHttp = TorrentController.remoteHttp(url)
    if (remoteHttp) Row2("Plain HTTP to a remote Prowlarr", "The API key would travel unencrypted. Use HTTPS if it supports it.") { Switch(confirm, { confirm = it }) }
    OutlinedButton(enabled = !busy && (url.startsWith("https://") || url.startsWith("http://")) && key.isNotBlank() && (!remoteHttp || confirm), onClick = {
        busy = true; result = "Asking Prowlarr for its indexers…"
        TorrentController.importProwlarr(url, key, confirm) { r -> result = r; busy = false; key = "" }
    }) { Text("Import") }
    result?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
}

/** Downloads → BitTorrent: input, search, the Add sheet, torrents and their seeding. */
@Composable
fun TorrentSection(play: (List<com.fidelis.playback.QueueItem>) -> Unit = {}) {
    val t by TorrentController.ui.collectAsState()
    if (!t.available || !t.settings.enabled) return
    val ctx = LocalContext.current
    val open = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val bytes = runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readNBytes(2 * 1024 * 1024 + 1) } }.getOrNull() ?: return@rememberLauncherForActivityResult
        TorrentController.addTorrentBytes(bytes, null)
    }
    Column(Modifier.fillMaxWidth().padding(16.dp, 4.dp, 16.dp, 12.dp).fxCard(Fx.shape(18)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("BitTorrent (experimental)", style = MaterialTheme.typography.titleMedium)
        if (t.stoppedByUser) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Stopped by you in the Task Manager.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { TorrentController.resumeAfterUserStop() }) { Text("Resume") }
        }
        if (t.pausedByAndroid) Text("Paused by Android, will continue.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        var magnet by remember { mutableStateOf("") }
        OutlinedTextField(magnet, { magnet = it }, label = { Text("Paste a magnet link") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = magnet.startsWith("magnet:?"), onClick = { TorrentController.addMagnet(magnet); magnet = "" }) { Text("Add") }
            OutlinedButton(onClick = { open.launch("application/x-bittorrent") }) { Text("Open .torrent") }
        }
        if (t.settings.archiveEnabled || t.settings.indexers.isNotEmpty()) {
            var q by remember { mutableStateOf("") }
            OutlinedTextField(q, { q = it }, label = { Text("Search the Internet Archive" + if (t.settings.indexers.isEmpty()) "" else " and your indexers") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedButton(enabled = com.fidelis.acquisition.SearchText.searchable(q) && !t.searching, onClick = { TorrentController.search(q) }) { Text(if (t.searching) "Searching…" else "Search") }
        }
        t.busy?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
        t.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.error) }
        t.results.forEach { r ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(r.indexer, r.licence, r.size?.let(::size), r.seeders?.let { "$it seeders" }).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                }
                if (r.result.provenance.source == "Internet Archive") TextButton(onClick = { TorrentController.playArchive(r, play) }) { Text("Play") }
                TextButton(onClick = { TorrentController.addResult(r) }) { Text("Files") }
            }
        }
        t.sheet?.let { sheet ->
            val acqUi by AcquireController.ui.collectAsState()
            var picked by remember(sheet.groupId) { mutableStateOf(sheet.preselected(acqUi.settings.formatPolicy.order, acqUi.settings.allowLossy)) }
            var seed by remember(sheet.groupId) { mutableStateOf(t.settings.seedByDefault) }
            Text(sheet.title ?: "Add torrent", style = MaterialTheme.typography.titleSmall)
            Text("Only audio files can be picked; folder artwork becomes the cover. Your IP address is visible to peers.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            sheet.selectable.forEach { f ->
                val audio = RelevanceFilter.ext(f.path) in RelevanceFilter.AUDIO
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(f.index in picked, { on -> picked = if (on) picked + f.index else picked - f.index }, enabled = audio)
                    Text(f.path.substringAfterLast('/'), modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (audio) Fx.c.onSurface else Fx.c.textTertiary)
                    Text(size(f.length), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                    // Streaming (spec §8): play this file now from the torrent, without adding it to the library.
                    if (audio) IconButton(onClick = {
                        val info = TorrentController.service?.streamInfo(sheet.groupId)
                        val hub = com.fidelis.player.acquire.StreamingController.hub
                        if (info != null && hub != null) play(listOf(hub.torrent(info.first, f.index, f.length,
                            f.path.substringAfterLast('/').substringBeforeLast('.'), torrent = info.second, magnet = info.third, album = sheet.title ?: "")))
                    }) { Icon(FIcons.Play, "Play now (stream)", tint = MaterialTheme.colorScheme.primary) }
                }
            }
            Row2("Seed this torrent", null) { Switch(seed, { seed = it }) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = picked.isNotEmpty() && picked.size <= 200, onClick = { TorrentController.pick(sheet, picked, seed) }) { Text("Download ${picked.size}") }
                TextButton(onClick = { TorrentController.cancelSheet() }) { Text("Cancel") }
            }
        }
        t.groups.forEach { g ->
            var confirm by remember(g.groupId) { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(g.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(if (g.complete) (if (g.seeding) "Seeding" else "Complete") else "${(g.progress * 100).toInt()}%", "${g.files} files", g.peers?.let { "$it peers" }).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                }
                Switch(g.seeding, { TorrentController.setSeeding(g.groupId, it) })
                TextButton(onClick = { confirm = !confirm }) { Text("Remove") }
            }
            if (!g.complete) LinearProgressIndicator(progress = { g.progress }, Modifier.fillMaxWidth())
            if (confirm) Row {
                TextButton(enabled = !g.seeding, onClick = { TorrentController.remove(g.groupId, false) }) { Text("Keep download") }
                TextButton(enabled = !g.seeding, onClick = { TorrentController.remove(g.groupId, true) }) { Text("Delete download", color = Fx.c.error) }
            }
        }
    }
}
