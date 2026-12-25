package com.fidelis.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.unit.dp
import com.fidelis.acquisition.DownloadSettings
import com.fidelis.desktop.DesktopApp
import com.fidelis.torrent.TorrentSettings

/** Settings → Downloads: format order, lossy as a last resort, minimum quality, Soulseek sharing. */
@Composable
fun DownloadSettingsUi(app: DesktopApp) {
    val acq by app.acquire.state.collectAsState()
    val s = acq.settings
    fun set(f: (DownloadSettings) -> DownloadSettings) = app.acquire.setDownloadSettings(f(s))
    SettingRow("Format order", "Applied per track. A higher quality tier always wins; within a tier, the first format here. Never transcoded.") {}
    s.formatOrder.forEachIndexed { i, f ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${i + 1}.  $f", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { set { it.copy(formatOrder = it.formatOrder.toMutableList().apply { add(i - 1, removeAt(i)) }) } }, enabled = i > 0) { Text("Up") }
            TextButton(onClick = { set { it.copy(formatOrder = it.formatOrder.toMutableList().apply { add(i + 1, removeAt(i)) }) } }, enabled = i < s.formatOrder.size - 1) { Text("Down") }
        }
    }
    SettingRow("Lossy files as a last resort", "Off: only lossless files are downloaded.") { Switch(s.allowLossy, { v -> set { it.copy(allowLossy = v) } }) }
    SettingRow("Minimum quality", "Sources below this (claimed valid bits) are skipped; the actual file is checked after download.") {
        Choice(s.minBits, listOf(null, 16, 24), { it?.let { b -> "$b-bit or better" } ?: "Any" }) { v -> set { it.copy(minBits = v) } }
    }
    SettingRow("Share on Soulseek", "Library availability, Soulseek sharing and torrent seeding are separate switches. Peers you exchange data with see your IP address.") {
        Switch(s.sharing, { v -> set { it.copy(sharing = v) } })
    }
    if (s.sharing) {
        SettingRow("Only verified files", "Files whose verification passed (recommended).") { Switch(s.shareOnlyVerified, { v -> set { it.copy(shareOnlyVerified = v) } }) }
        SettingRow("Formats to share", null) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("FLAC", "WAV", "AIFF", "DSD").forEach { f ->
                    val on = s.shareFormats.isEmpty() || f in s.shareFormats
                    OutlinedButton(onClick = {
                        val cur = if (s.shareFormats.isEmpty()) setOf("FLAC", "WAV", "AIFF", "DSD") else s.shareFormats
                        val next = if (on) cur - f else cur + f
                        set { it.copy(shareFormats = if (next.size == 4) emptySet() else next) }
                    }, shape = Fx.shape(8)) { Text(if (on) "✓ $f" else f) }
                }
            }
        }
        SettingRow("Upload slots", null) { Choice(s.uploadSlots, listOf(1, 2, 3, 4, 6), { "$it" }) { v -> set { it.copy(uploadSlots = v) } } }
        SettingRow("Upload speed limit", null) {
            Choice(s.uploadLimitKBps, listOf(0, 256, 512, 1024, 4096), { if (it == 0) "Unlimited" else "${it} KB/s" }) { v -> set { it.copy(uploadLimitKBps = v) } }
        }
    }
    StreamCacheSettings(app)
}

/** Settings → Downloads → stream cache (spec §8): size and Clear. Streams never enter the library unless saved. */
@Composable
fun StreamCacheSettings(app: DesktopApp) {
    val gb = 1L shl 30
    var quota by remember { mutableStateOf(app.acquire.streamQuota()) }
    var used by remember { mutableStateOf(app.acquire.streaming.usedBytes()) }
    SettingRow("Stream cache", "Songs you play without downloading. ${"%.1f".format(java.util.Locale.ROOT, used / gb.toDouble())} GB used. A new size applies after Clear or a restart.") {
        Choice(quota, listOf(1 * gb, 2 * gb, 5 * gb, 10 * gb, 20 * gb), { "${it / gb} GB" }) { v -> quota = v; app.acquire.setStreamQuota(v) }
    }
    var reserved by remember { mutableStateOf(app.acquire.streamReservedShare()) }
    SettingRow("Kept for playing and next", "Part of the cache only the current and next songs may use (at least 512 MB).") {
        Choice(reserved, listOf(0.1, 0.25, 0.5), { "${(it * 100).toInt()} %" }) { v -> reserved = v; app.acquire.setStreamReservedShare(v) }
    }
    SettingRow("Clear the stream cache", "Songs being played are kept.") {
        androidx.compose.material3.TextButton(onClick = { app.acquire.streaming.clearCache(); used = app.acquire.streaming.usedBytes() }) { Text("Clear") }
    }
}

/** Settings → BitTorrent (experimental): off by default; a one-time notice before it is turned on. */
@Composable
fun TorrentSettingsUi(app: DesktopApp) {
    val acq by app.acquire.state.collectAsState()
    val t = acq.torrent
    val s = t.settings
    fun set(f: (TorrentSettings) -> TorrentSettings) = app.acquire.setTorrentSettings(f(s))
    var notice by remember { mutableStateOf(false) }
    SettingRow("BitTorrent", "Experimental. Add magnets, .torrent files, or search your own Torznab indexers. Every download is verified like any other.") {
        Switch(s.enabled, { v -> if (v && !s.noticeAccepted) notice = true else set { it.copy(enabled = v) } })
    }
    if (notice) Column(Modifier.fillMaxWidth().fxCard(Fx.shape(10), high = true).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Before you turn it on", style = MaterialTheme.typography.titleSmall)
        Text("Downloading and seeding over BitTorrent shows your IP address to every peer in the swarm. Only download and share what you have the right to.", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { notice = false; set { it.copy(enabled = true, noticeAccepted = true) } }, shape = Fx.shape(8)) { Text("I understand, turn it on") }
            TextButton(onClick = { notice = false }) { Text("Not now") }
        }
    }
    t.error?.let { Text(it, color = Fx.c.error, style = MaterialTheme.typography.bodySmall) }
    if (!s.enabled) return
    SettingRow("Search the Internet Archive", "Music on archive.org: live recordings, netlabels, Creative Commons, public domain and more. A licence is shown when the item states one.") {
        Switch(s.archiveEnabled, { v -> set { it.copy(archiveEnabled = v) } })
    }
    SettingRow("Seed new torrents", "Seeding reads the original download, never your library copy. Each torrent has its own switch.") { Switch(s.seedByDefault, { v -> set { it.copy(seedByDefault = v) } }) }
    SettingRow("Download limit", null) { Choice(s.downloadLimitKBps, listOf(0, 512, 1024, 4096, 16384), { if (it == 0) "Unlimited" else "$it KB/s" }) { v -> set { it.copy(downloadLimitKBps = v) } } }
    SettingRow("Upload limit", null) { Choice(s.uploadLimitKBps, listOf(0, 128, 512, 1024, 4096), { if (it == 0) "Unlimited" else "$it KB/s" }) { v -> set { it.copy(uploadLimitKBps = v) } } }
    SettingRow("Allow LAN peers", "Off: only public addresses. Local discovery runs only when this is on.") { Switch(s.allowLan, { v -> set { it.copy(allowLan = v) } }) }
    SettingRow("Listening port", "0 picks a free port. Port mapping (UPnP) stays off.") {
        var port by remember(s.port) { mutableStateOf(s.port.toString()) }
        OutlinedTextField(port, { v -> port = v.filter(Char::isDigit).take(5) }, singleLine = true, modifier = Modifier.width(110.dp))
        TextButton(onClick = { port.toIntOrNull()?.takeIf { it in 0..65535 }?.let { p -> set { it.copy(port = p) } } }) { Text("Apply") }
    }
    SettingRow("Space kept free on each drive", null) { Choice(s.reserveGb, listOf(1, 2, 5, 10, 20), { "$it GB" }) { v -> set { it.copy(reserveGb = v) } } }
    SettingRow("Torznab indexers", "Optional: your own Jackett, Prowlarr or other Torznab endpoints. API keys are kept encrypted (DPAPI).") {}
    s.indexers.forEachIndexed { i, ix ->
        var result by remember(ix) { mutableStateOf<String?>(null) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(ix.name, style = MaterialTheme.typography.bodyLarge)
                Text(ix.url + (result?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 2)
            }
            TextButton(onClick = { result = "testing…"; app.acquire.testIndexer(ix) { r -> result = r } }) { Text("Test") }
            TextButton(onClick = { set { it.copy(indexers = it.indexers.filterIndexed { k, _ -> k != i }) } }) { Text("Remove", color = Fx.c.textSecondary) }
        }
    }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var confirmHttp by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.width(140.dp))
        OutlinedTextField(url, { url = it }, label = { Text("Torznab URL") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(key, { key = it }, label = { Text("API key") }, singleLine = true, modifier = Modifier.width(180.dp),
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
    }
    val remoteHttp = url.startsWith("http://") && !Regex("^http://(localhost|127\\.|10\\.|192\\.168\\.|172\\.(1[6-9]|2\\d|3[01])\\.)").containsMatchIn(url)
    if (remoteHttp && key.isNotBlank()) SettingRow("Plain HTTP to a remote indexer", "The API key would travel unencrypted. Use HTTPS if the indexer supports it.") { Switch(confirmHttp, { confirmHttp = it }) }
    OutlinedButton(enabled = name.isNotBlank() && (url.startsWith("http://") || url.startsWith("https://")) && (!remoteHttp || key.isBlank() || confirmHttp), shape = Fx.shape(8), onClick = {
        val ref = if (key.isBlank()) null else java.util.UUID.randomUUID().toString()
        ref?.let { app.acquire.saveIndexerKey(it, key) }
        set { it.copy(indexers = it.indexers + TorrentSettings.Indexer(name.trim(), url.trim(), ref, confirmHttp)) }
        name = ""; url = ""; key = ""; confirmHttp = false
    }) { Text("Add indexer") }
}
