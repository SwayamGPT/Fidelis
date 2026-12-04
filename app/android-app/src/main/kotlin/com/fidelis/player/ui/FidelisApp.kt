package com.fidelis.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fidelis.audio.api.AudioOutputStatus
import com.fidelis.codec.flac.Md5Status
import com.fidelis.library.db.AllReleases
import com.fidelis.library.db.AllTracks
import com.fidelis.player.library.LibrarySnapshot
import com.fidelis.player.library.toQueueItem
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.items
import com.fidelis.player.service.PlayerService
import com.fidelis.player.service.PlayerUiState
import com.fidelis.playback.PlayState

@Composable
fun FidelisApp(service: PlayerService?, library: LibrarySnapshot?, permissionDenied: Boolean, onRescan: () -> Unit) {
    val dark = isSystemInDarkTheme()
    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                val ui by (service?.ui ?: remember { kotlinx.coroutines.flow.MutableStateFlow(PlayerUiState()) }).collectAsState()
                var showSpotify by remember { mutableStateOf(false) }
                var showHub by remember { mutableStateOf(false) }
                var showSound by remember { mutableStateOf(false) }
                BackHandler(enabled = showSound) { showSound = false }
                BackHandler(enabled = showSpotify) { showSpotify = false }
                BackHandler(enabled = showHub) { showHub = false }
                Box(Modifier.weight(1f)) {
                    if (showSound && service != null) SoundScreen(service, ui) { showSound = false }
                    else if (showSpotify && service != null) SpotifyScreen(service.spotify) { showSpotify = false }
                    else if (showHub && service != null) HubScreen(service.hub, { showHub = false }) { items, i -> service.playQueue(items, i) }
                    else Library(library, permissionDenied, onRescan, { showSpotify = true }, { showHub = true }, { showSound = true }, ui.queue.getOrNull(ui.index)?.id) { list, i ->
                        val svc = service ?: return@Library
                        svc.playQueue(list.map { it.toQueueItem(svc) }, i)
                    }
                }
                // Spotify has its own attributed surface; it never shares the local Now Playing.
                val sp = service?.spotify
                val spUi = sp?.ui?.collectAsState()?.value
                val spState = sp?.state?.collectAsState(null)?.value
                val meta = spUi?.nowPlaying
                if (sp != null && spUi?.session == com.fidelis.spotify.Session.SPOTIFY && spState != null && meta != null) SpotifyNowPlaying(sp, spState, meta)
                else if (service != null && ui.index >= 0) NowPlaying(ui, service)
            }
        }
    }
}

private enum class Tab { ALBUMS, TRACKS }

@Composable
private fun Library(library: LibrarySnapshot?, denied: Boolean, onRescan: () -> Unit, onSpotify: () -> Unit, onHub: () -> Unit, onSound: () -> Unit, playingId: String?, onPlay: (List<AllTracks>, Int) -> Unit) {
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(Tab.ALBUMS) }
    var album by remember { mutableStateOf<AllReleases?>(null) }
    BackHandler(enabled = album != null) { album = null }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(16.dp, 12.dp, 8.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Fidelis", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = onHub) { Text("Hub") }
            TextButton(onClick = onSound) { Text("Sound") }
            TextButton(onClick = onSpotify) { Text("Spotify") }
            TextButton(onClick = onRescan) { Text("Rescan") }
        }
        val tracks = library?.tracks
        when {
            denied -> Message("Fidelis needs access to your music files to play them.", "Allow", onRescan)
            tracks == null -> Message("Indexing your FLAC library…")
            tracks.isEmpty() -> Message("No FLAC files found. Copy music to the phone (for example Music/), then rescan.", "Rescan", onRescan)
            album != null -> {
                val a = album!!
                val albumTracks = remember(tracks, a.id) { tracks.filter { it.release_id == a.id } }
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { album = null }) { Text("‹ Albums") }
                }
                Text(a.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 16.dp))
                Text(listOfNotNull(a.artist_name, a.year?.toString()).joinToString(" · "), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
                TrackList(albumTracks, playingId, numbered = true, onPlay)
            }
            else -> {
                Row(Modifier.padding(horizontal = 8.dp)) {
                    Tab.entries.forEach { t ->
                        TextButton(onClick = { tab = t }) {
                            Text(t.name.lowercase().replaceFirstChar { it.uppercase() }, fontWeight = if (tab == t) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    placeholder = { Text(if (tab == Tab.TRACKS) "Search ${tracks.size} tracks" else "Search ${library.releases.size} albums") }, singleLine = true)
                val q = query.trim().lowercase()
                if (tab == Tab.TRACKS) {
                    val shown = remember(tracks, q) {
                        if (q.isEmpty()) tracks else tracks.filter { q in it.title.lowercase() || q in it.artist_name.lowercase() || q in (it.album ?: "").lowercase() }
                    }
                    TrackList(shown, playingId, numbered = false, onPlay)
                } else {
                    val shown = remember(library.releases, q) {
                        if (q.isEmpty()) library.releases else library.releases.filter { q in it.title.lowercase() || q in it.artist_name.lowercase() }
                    }
                    LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
                        items(shown, key = { it.id }) { r ->
                            Column(Modifier.fillMaxWidth().clickable { album = r }.padding(16.dp, 10.dp)) {
                                Text(r.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(listOfNotNull(r.artist_name, r.year?.toString()).joinToString(" · "), maxLines = 1,
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackList(tracks: List<AllTracks>, playingId: String?, numbered: Boolean, onPlay: (List<AllTracks>, Int) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
        itemsIndexed(tracks, key = { _, t -> t.file_id }) { i, t ->
            val playing = t.path == playingId
            Row(Modifier.fillMaxWidth().clickable { onPlay(tracks, i) }.padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (numbered) Text(t.position?.toString() ?: "", style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(28.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (playing) FontWeight.Bold else FontWeight.Normal,
                        color = if (playing) MaterialTheme.colorScheme.primary else Color.Unspecified)
                    Text(listOfNotNull(t.artist_name, t.album?.takeIf { !numbered }).joinToString(" · "), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("${t.bits_per_sample}/${"%.1f".format(t.sample_rate / 1000.0).removeSuffix(".0")}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Message(text: String, action: String? = null, onAction: () -> Unit = {}) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
        if (action != null) { Spacer(Modifier.height(16.dp)); Button(onClick = onAction) { Text(action) } }
    }
}

@Composable
private fun NowPlaying(ui: PlayerUiState, svc: PlayerService) {
    val item = ui.queue.getOrNull(ui.index) ?: return
    var showDetails by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().padding(16.dp, 12.dp)) {
        Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(item.artist, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutputBadge(ui.output, ui.plan?.mode?.label) { showDetails = !showDetails }
            Spacer(Modifier.width(8.dp))
            Text(ui.plan?.source?.let { "${it.sourceBits}-bit / ${"%.1f".format(it.sampleRate / 1000.0).removeSuffix(".0")} kHz" } ?: "",
                style = MaterialTheme.typography.labelMedium)
            if (ui.md5 == Md5Status.VERIFIED) { Spacer(Modifier.width(8.dp)); Text("✓ decode MD5", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary) }
            if (ui.md5 == Md5Status.MISMATCH) { Spacer(Modifier.width(8.dp)); Text("MD5 MISMATCH", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
        }
        if (showDetails) OutputDetails(ui, svc)
        val dur = ui.durationMs.coerceAtLeast(1)
        Slider(
            value = dragging ?: (ui.positionMs.toFloat() / dur).coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { svc.seekTo((it * dur).toLong()) }; dragging = null },
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${fmt(ui.positionMs)} / ${fmt(ui.durationMs)}", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = svc::cycleRepeat) { Text("Repeat ${ui.repeat.name.lowercase()}", fontSize = 12.sp) }
            TextButton(onClick = svc::previous) { Text("⏮", fontSize = 22.sp) }
            TextButton(onClick = svc::toggle) { Text(if (ui.state == PlayState.PLAYING) "⏸" else "▶", fontSize = 26.sp) }
            TextButton(onClick = svc::next) { Text("⏭", fontSize = 22.sp) }
        }
        ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun OutputBadge(status: AudioOutputStatus?, planLabel: String?, onClick: () -> Unit) {
    val text = status?.badge ?: (planLabel?.let { "$it · checking…" } ?: "")
    val bg = when {
        status?.showBitPerfectBadge == true -> Color(0xFF1B5E20)
        status?.problems?.isNotEmpty() == true -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val fg = if (status?.showBitPerfectBadge == true || status?.problems?.isNotEmpty() == true) Color.White else MaterialTheme.colorScheme.onSecondaryContainer
    Text(text, color = fg, style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.background(bg, RoundedCornerShape(6.dp)).clickable(onClick = onClick).padding(8.dp, 4.dp))
}

@Composable
private fun OutputDetails(ui: PlayerUiState, svc: PlayerService) {
    val ctx = LocalContext.current
    Column(Modifier.padding(top = 8.dp)) {
        val s = ui.output
        if (s == null) Text("Checking the output…", style = MaterialTheme.typography.bodySmall)
        else {
            Text("Level: ${s.level}  ·  device: ${s.device ?: "phone"}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
            s.problems.forEach { Text("✗ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            s.reasons.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
            if (s.output != null) Text("Output format: ${s.output}", style = MaterialTheme.typography.bodySmall)
        }
        Text("Signal path", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 6.dp))
        SignalPathView(ui.signalPath)
        if (!ui.dumpGranted) Text(
            "To let Fidelis confirm bit-perfect output with Android itself, run once from a computer:\n" +
                "adb shell pm grant ${ctx.packageName} android.permission.DUMP",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        if (ui.plan?.mode?.name?.startsWith("BIT_PERFECT") == true) Text(
            "Bit-perfect output bypasses Android volume: set the level on the DAC or start low.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = svc::recheckOutput) { Text("Re-check") }
    }
}

private fun fmt(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }
