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
import com.fidelis.player.library.LocalTrack
import com.fidelis.player.service.PlayerService
import com.fidelis.player.service.PlayerUiState
import com.fidelis.playback.PlayState

@Composable
fun FidelisApp(service: PlayerService?, tracks: List<LocalTrack>?, permissionDenied: Boolean, onRescan: () -> Unit) {
    val dark = isSystemInDarkTheme()
    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                val ui by (service?.ui ?: remember { kotlinx.coroutines.flow.MutableStateFlow(PlayerUiState()) }).collectAsState()
                Box(Modifier.weight(1f)) {
                    Library(tracks, permissionDenied, onRescan, ui.queue.getOrNull(ui.index)?.id) { list, i ->
                        val ctx = service ?: return@Library
                        ctx.playQueue(list.map { it.toQueueItem(ctx) }, i)
                    }
                }
                if (service != null && ui.index >= 0) NowPlaying(ui, service)
            }
        }
    }
}

@Composable
private fun Library(tracks: List<LocalTrack>?, denied: Boolean, onRescan: () -> Unit, playingId: String?, onPlay: (List<LocalTrack>, Int) -> Unit) {
    var query by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(16.dp, 12.dp, 8.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Fidelis", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = onRescan) { Text("Rescan") }
        }
        when {
            denied -> Message("Fidelis needs access to your music files to play them.", "Allow", onRescan)
            tracks == null -> Message("Scanning your FLAC library…")
            tracks.isEmpty() -> Message("No FLAC files found. Copy music to the phone (for example Music/), then rescan.", "Rescan", onRescan)
            else -> {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), placeholder = { Text("Search ${tracks.size} tracks") }, singleLine = true)
                val shown = remember(tracks, query) {
                    if (query.isBlank()) tracks else query.lowercase().let { q -> tracks.filter { q in it.title.lowercase() || q in it.artist.lowercase() || q in it.album.lowercase() } }
                }
                LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
                    itemsIndexed(shown, key = { _, t -> t.id }) { i, t ->
                        val playing = t.uri.toString() == playingId
                        Column(Modifier.fillMaxWidth().clickable { onPlay(shown, i) }.padding(16.dp, 10.dp)) {
                            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontWeight = if (playing) FontWeight.Bold else FontWeight.Normal,
                                color = if (playing) MaterialTheme.colorScheme.primary else Color.Unspecified)
                            Text(listOf(t.artist, t.album).filter { it.isNotBlank() }.joinToString(" · "), maxLines = 1,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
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
