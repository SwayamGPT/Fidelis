package com.fidelis.player.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.audio.api.AudioOutputStatus
import com.fidelis.codec.flac.Md5Status
import com.fidelis.player.service.PlayerService
import com.fidelis.player.service.PlayerUiState
import com.fidelis.player.ui.theme.Fx
import com.fidelis.playback.PlayState
import com.fidelis.playback.RepeatMode
import com.fidelis.audio.api.pipeline.EvidenceState as E

@Composable
fun NowPlayingScreen(
    service: PlayerService?, ui: PlayerUiState, art: ImageBitmap?,
    onOverlay: (Overlay) -> Unit, onRescan: () -> Unit, onBrowse: () -> Unit, onSearch: () -> Unit,
) {
    val item = ui.queue.getOrNull(ui.index)
    var inspecting by remember { mutableStateOf<com.fidelis.playback.QueueItem?>(null) }
    var casting by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        // Backdrop: the cover, blurred and darkened.
        if (art != null) {
            Image(art, null, Modifier.fillMaxSize().blur(70.dp), contentScale = ContentScale.Crop, alpha = 0.55f)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Fx.Bg.copy(alpha = 0.55f), Fx.Bg.copy(alpha = 0.85f), Fx.Bg))))
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(20.dp, 8.dp, 4.dp, 0.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("NOW PLAYING", style = MaterialTheme.typography.labelSmall, color = Fx.TextDim, modifier = Modifier.weight(1f))
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = Fx.TextDim) }
                    DropdownMenu(menu, { menu = false }, containerColor = Fx.SurfaceHigh) {
                        DropdownMenuItem({ Text("Sound & EQ") }, { menu = false; onOverlay(Overlay.SOUND) })
                        DropdownMenuItem({ Text("Hub (optional)") }, { menu = false; onOverlay(Overlay.HUB) })
                        DropdownMenuItem({ Text("Network sources") }, { menu = false; onOverlay(Overlay.SOURCES) })
                        if (item != null && service != null) DropdownMenuItem({ Text("Cast to a streamer") }, { menu = false; casting = true })
                        DropdownMenuItem({ Text("Spotify") }, { menu = false; onOverlay(Overlay.SPOTIFY) })
                        DropdownMenuItem({ Text("Rescan library") }, { menu = false; onRescan() })
                        DropdownMenuItem({ Text("Settings") }, { menu = false; onOverlay(Overlay.SETTINGS) })
                        if (item != null) DropdownMenuItem({ Text("Inspect this file") }, { menu = false; inspecting = item })
                    }
                }
            }
            inspecting?.let { it -> InspectDialog(it) { inspecting = null } }
            if (casting && service != null) CastDialog(service) { casting = false }
            service?.let { svc -> svc.castState.collectAsState().value?.let { CastPanel(svc, it) } }
            val sp = service?.spotify
            val spUi = sp?.ui?.collectAsState()?.value
            val spState = sp?.state?.collectAsState(null)?.value
            val meta = spUi?.nowPlaying
            when {
                // Spotify keeps its own attributed surface; it never shares the local player's.
                sp != null && spUi?.session == com.fidelis.spotify.Session.SPOTIFY && spState != null && meta != null ->
                    Box(Modifier.fillMaxSize().padding(16.dp)) { SpotifyNowPlaying(sp, spState, meta) }
                service == null || item == null -> EmptyState("Nothing playing", "Pick something from your library, or find it on Soulseek.", "Browse library", onBrowse)
                else -> Player(service, ui, item.title, item.artist, item.album, art)
            }
        }
    }
}

@Composable
private fun Player(svc: PlayerService, ui: PlayerUiState, title: String, artist: String, album: String, art: ImageBitmap?) {
    var details by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(12.dp))
        Box(Modifier.fillMaxWidth().aspectRatio(1f).shadow(24.dp, RoundedCornerShape(20.dp), ambientColor = accent, spotColor = accent)) {
            if (art != null) Image(art, title, Modifier.fillMaxSize().background(Fx.Surface, RoundedCornerShape(20.dp)), contentScale = ContentScale.Crop)
            else Box(Modifier.fillMaxSize()) { Artwork(null, album.ifBlank { title }, RoundedCornerShape(20.dp), Modifier.fillMaxSize()) }
        }
        Spacer(Modifier.height(24.dp))
        Text(title, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(artist, style = MaterialTheme.typography.titleMedium, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (album.isNotBlank()) Text(album, style = MaterialTheme.typography.bodyMedium, color = Fx.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(12.dp))
        val dur = ui.durationMs.coerceAtLeast(1)
        Slider(
            value = dragging ?: (ui.positionMs.toFloat() / dur).coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { svc.seekTo((it * dur).toLong()) }; dragging = null },
            colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Fx.Line),
        )
        Row(Modifier.fillMaxWidth()) {
            Text(fmtTime(dragging?.let { (it * dur).toLong() } ?: ui.positionMs), style = MaterialTheme.typography.labelMedium, color = Fx.TextDim, modifier = Modifier.weight(1f))
            Text(fmtTime(ui.durationMs), style = MaterialTheme.typography.labelMedium, color = Fx.TextDim)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = svc::toggleShuffle) { Icon(FIcons.Shuffle, if (ui.shuffle) "Shuffle on" else "Shuffle off", tint = if (ui.shuffle) accent else Fx.TextFaint) }
            IconButton(onClick = svc::previous, Modifier.size(56.dp)) { Icon(FIcons.Prev, "Previous", tint = Fx.Text, modifier = Modifier.size(34.dp)) }
            Box(Modifier.size(76.dp).background(accent, CircleShape).clickable(onClick = svc::toggle), contentAlignment = Alignment.Center) {
                Icon(if (ui.state == PlayState.PLAYING) FIcons.Pause else FIcons.Play, "Play or pause", tint = Fx.Bg, modifier = Modifier.size(40.dp))
            }
            IconButton(onClick = svc::next, Modifier.size(56.dp)) { Icon(FIcons.Next, "Next", tint = Fx.Text, modifier = Modifier.size(34.dp)) }
            IconButton(onClick = svc::cycleRepeat) {
                Icon(if (ui.repeat == RepeatMode.ONE) FIcons.RepeatOne else FIcons.Repeat, "Repeat ${ui.repeat.name.lowercase()}",
                    tint = if (ui.repeat == RepeatMode.OFF) Fx.TextFaint else accent)
            }
        }
        // Secondary actions: queue, sleep timer, signal path.
        var queueOpen by remember { mutableStateOf(false) }
        val accentColor = accent
        var sleepOpen by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = svc::toggleFavourite) { Text(if (ui.favourite) "♥" else "♡", color = if (ui.favourite) accentColor else Fx.TextDim, style = MaterialTheme.typography.titleLarge) }
            IconButton(onClick = { queueOpen = true }) { Icon(FIcons.Queue, "Queue", tint = Fx.TextDim) }
            Box {
                IconButton(onClick = { sleepOpen = true }) { Icon(FIcons.Timer, "Sleep timer", tint = if (ui.sleepAt != null || ui.sleepAtTrackEnd) accent else Fx.TextDim) }
                DropdownMenu(sleepOpen, { sleepOpen = false }, containerColor = Fx.SurfaceHigh) {
                    listOf(15, 30, 45, 60, 90).forEach { m -> DropdownMenuItem({ Text("$m minutes") }, { sleepOpen = false; svc.setSleepTimer(m) }) }
                    DropdownMenuItem({ Text("End of this track") }, { sleepOpen = false; svc.setSleepTimer(null, endOfTrack = true) })
                    if (ui.sleepAt != null || ui.sleepAtTrackEnd) DropdownMenuItem({ Text("Cancel timer") }, { sleepOpen = false; svc.setSleepTimer(null) })
                }
            }
            IconButton(onClick = { details = !details }) { Icon(FIcons.Wave, "Signal path", tint = if (details) accent else Fx.TextDim) }
        }
        ui.sleepAt?.let { at -> Text("Sleep in ${((at - System.currentTimeMillis()) / 60_000).coerceAtLeast(0) + 1} min", style = MaterialTheme.typography.labelSmall, color = accent, modifier = Modifier.align(Alignment.CenterHorizontally)) }
        if (ui.sleepAtTrackEnd) Text("Pauses at the end of this track", style = MaterialTheme.typography.labelSmall, color = accent, modifier = Modifier.align(Alignment.CenterHorizontally))
        if (queueOpen) QueueSheet(svc, ui) { queueOpen = false }
        Spacer(Modifier.height(20.dp))
        HiFiReadout(ui) { details = !details }
        if (details) OutputDetails(ui, svc)
        ui.queue.getOrNull(ui.index)?.let { LyricsView(svc, it, ui.positionMs) }
        ui.error?.let { Text(it, color = Fx.Bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
        Spacer(Modifier.height(24.dp))
    }
}

/** The hi-fi strip: what the file is, where it goes, and whether that path is bit-perfect. */
@Composable
private fun HiFiReadout(ui: PlayerUiState, onClick: () -> Unit) {
    val src = ui.plan?.source
    val out = ui.output
    Column(Modifier.fillMaxWidth().background(Fx.Surface.copy(alpha = 0.85f), RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("SOURCE", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
                Text(ui.sourceLabel ?: src?.let { "FLAC ${it.sourceBits}-bit / ${khz(it.sampleRate)} kHz" } ?: "—", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            Column(Modifier.weight(1f)) {
                Text("OUTPUT", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
                Text(out?.device ?: ui.dspDevice, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusBadge(out, ui.plan?.mode?.label, ui.report)
            when (ui.md5) {
                Md5Status.VERIFIED -> Pill("MD5 ✓", Fx.Good)
                Md5Status.MISMATCH -> Pill("MD5 MISMATCH", Fx.Bad, filled = true)
                else -> {}
            }
            if (ui.dsp.active) Pill("DSP", Fx.Warn)
        }
    }
}

@Composable
private fun StatusBadge(status: AudioOutputStatus?, planLabel: String?, report: com.fidelis.audio.api.pipeline.PlaybackReport? = null) {
    // One rule for every claim: the playback report's assessment. Until it exists, the mode.
    if (report != null) {
        val st = report.assessment.bitPerfect
        val mixerNote = status?.mixerNote?.takeIf { st != E.VERIFIED }
        Pill(report.badge + (mixerNote?.let { " · $it" } ?: ""), when (st) { E.VERIFIED -> Fx.Good; E.FAILED -> Fx.Bad; else -> Fx.Warn }, filled = st == E.VERIFIED)
        return
    }
    val text = status?.badge ?: (planLabel?.let { "$it · checking…" } ?: "Checking output…")
    val color = when {
        status?.showBitPerfectBadge == true -> Fx.Good
        status?.problems?.isNotEmpty() == true -> Fx.Bad
        else -> Fx.Warn
    }
    Pill(text, color, filled = status?.showBitPerfectBadge == true)
}

/** The pipeline as the report sees it: each check with its scope and evidence state. */
@Composable
private fun PipelineView(r: com.fidelis.audio.api.pipeline.PlaybackReport) {
    var open by remember { mutableStateOf<com.fidelis.audio.api.pipeline.VerificationScope?>(null) }
    Text("PIPELINE", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
    Text(r.assessment.summary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
        color = when (r.assessment.bitPerfect) { E.VERIFIED -> Fx.Good; E.FAILED -> Fx.Bad; else -> Fx.Warn })
    if (r.processing.isNotEmpty()) Text("Processing: " + r.processing.joinToString("; ") { it.description }, style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
    r.checks.forEach { c ->
        val mark = when (c.state) { E.VERIFIED -> "✓"; E.FAILED -> "✗"; E.UNKNOWN -> "?"; else -> "~" }
        val color = when (c.state) { E.VERIFIED -> Fx.Good; E.FAILED -> Fx.Bad; else -> Fx.TextDim }
        Column(Modifier.fillMaxWidth().clickable { open = if (open == c.scope) null else c.scope }.padding(vertical = 2.dp)) {
            Text("$mark ${c.scope.label} · ${c.state.label}", style = MaterialTheme.typography.bodySmall, color = color)
            if (open == c.scope) Text(c.detail, style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
        }
    }
    r.assessment.notProven.forEach { Text("Not proven: $it", style = MaterialTheme.typography.bodySmall, color = Fx.TextFaint) }
}

@Composable
private fun OutputDetails(ui: PlayerUiState, svc: PlayerService) {
    val ctx = LocalContext.current
    val advanced by svc.advanced.collectAsState()
    Column(Modifier.fillMaxWidth().padding(top = 12.dp).background(Fx.Surface.copy(alpha = 0.85f), RoundedCornerShape(16.dp)).padding(16.dp)) {
        val s = ui.output
        if (!advanced) {
            // The plain version: what is happening, in one sentence; the checks are in Settings → Advanced.
            Text(ui.report?.assessment?.summary ?: s?.let { "Output: ${it.output ?: it.level}" } ?: "Checking the output…", style = MaterialTheme.typography.bodyMedium)
            ui.report?.processing?.filter { !it.lossless }?.takeIf { it.isNotEmpty() }?.let { p ->
                Text("Changed on the way: " + p.joinToString(", ") { it.description }, style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
            }
        } else if (s == null) Text("Checking the output…", style = MaterialTheme.typography.bodySmall)
        else {
            Text("Verification: ${s.level}", style = MaterialTheme.typography.titleSmall)
            s.problems.forEach { Text("✗ $it", style = MaterialTheme.typography.bodySmall, color = Fx.Bad) }
            s.reasons.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = Fx.TextDim) }
            if (s.output != null) Text("Output format: ${s.output}", style = MaterialTheme.typography.bodySmall)
        }
        ui.directHint?.let { dac ->
            Spacer(Modifier.height(10.dp))
            Text("This phone's mixer is not bit-perfect, so Android resamples what $dac receives. Direct USB sends the file to the DAC untouched.",
                style = MaterialTheme.typography.bodySmall, color = Fx.Warn)
            TextButton(onClick = { svc.setDirectEnabled(true) }) { Text("Turn on Direct USB") }
        }
        if (advanced) ui.report?.let { Spacer(Modifier.height(10.dp)); PipelineView(it) }
        if (advanced) {
            Spacer(Modifier.height(10.dp))
            Text("SIGNAL PATH", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
            SignalPathView(ui.signalPath)
        }
        if (advanced && !ui.dumpGranted) Text(
            "To let Fidelis confirm bit-perfect output with Android itself, run once from a computer:\n" +
                "adb shell pm grant ${ctx.packageName} android.permission.DUMP",
            style = MaterialTheme.typography.bodySmall, color = Fx.TextDim, modifier = Modifier.padding(top = 6.dp))
        if (ui.plan?.mode?.name?.startsWith("BIT_PERFECT") == true) Text(
            "Bit-perfect output bypasses Android volume: set the level on the DAC or start low.",
            style = MaterialTheme.typography.bodySmall, color = Fx.Warn, modifier = Modifier.padding(top = 4.dp))
        if (advanced) TextButton(onClick = svc::recheckOutput) { Text("Re-check") }
    }
}

/** The authenticity report for one file: each finding with its confidence and evidence, and the spectrum. */
@Composable
private fun InspectDialog(item: com.fidelis.playback.QueueItem, onClose: () -> Unit) {
    var report by remember(item.id) { mutableStateOf<com.fidelis.library.inspect.InspectionReport?>(null) }
    var failed by remember(item.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(item.id) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            runCatching {
                item.open().use { src ->
                    if (com.fidelis.codec.flac.Decoders.sniff(src) != com.fidelis.codec.flac.Decoders.Kind.FLAC) null
                    else com.fidelis.library.inspect.Inspector.inspect(src)
                }
            }.onSuccess { r -> if (r == null) failed = "Inspection covers FLAC files. DSD files have no checksum to verify." else report = r }
             .onFailure { failed = it.message ?: "inspection failed" }
        }
    }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    AlertDialog(onDismissRequest = onClose, containerColor = Fx.SurfaceHigh,
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        dismissButton = { report?.let { r -> TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(r.toText())) }) { Text("Copy") } } },
        title = { Text("Inspect: ${item.title}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val r = report
                when {
                    failed != null -> Text(failed!!, color = Fx.Warn)
                    r == null -> Text("Decoding the whole file and measuring…", color = Fx.TextDim)
                    else -> {
                        Text(r.chip, fontWeight = FontWeight.SemiBold, color = if (r.findings.any { it.problem && it.confidence != com.fidelis.library.inspect.Confidence.WEAK }) Fx.Warn else Fx.Good)
                        Spectrum(r.spectrum)
                        r.findings.forEach { f ->
                            Text("${f.property}: ${f.verdict}", style = MaterialTheme.typography.bodyMedium, color = if (f.problem) Fx.Warn else Fx.Text, modifier = Modifier.padding(top = 8.dp))
                            Text(f.confidence.label, style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
                            f.evidence.forEach { e -> Text("· $e", style = MaterialTheme.typography.bodySmall, color = Fx.TextDim) }
                        }
                        Text("Cannot be established: " + r.cannotEstablish.joinToString("; "), style = MaterialTheme.typography.bodySmall, color = Fx.TextFaint, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        })
}

@Composable
private fun Spectrum(points: List<Pair<Double, Double>>) {
    if (points.isEmpty()) return
    val line = Fx.DefaultAccent
    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(110.dp).padding(top = 8.dp)) {
        val maxHz = points.last().first
        val path = androidx.compose.ui.graphics.Path()
        points.forEachIndexed { i, (hz, db) ->
            val x = (hz / maxHz * size.width).toFloat()
            val y = ((-db.coerceIn(-140.0, 10.0) + 10) / 150 * size.height).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, line, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2f))
    }
    Text("Average spectrum, 0 to ${"%.1f".format(java.util.Locale.ROOT, points.last().first / 1000)} kHz", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
}

/** Lyrics, following the playback position when they are synced. Hidden until asked for. */
@Composable
private fun LyricsView(svc: PlayerService, item: com.fidelis.playback.QueueItem, positionMs: Long) {
    var shown by remember { mutableStateOf(false) }
    var lyrics by remember(item.id) { mutableStateOf<com.fidelis.library.lyrics.Lyrics?>(null) }
    var loaded by remember(item.id) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { shown = !shown }) { Text(if (shown) "Hide lyrics" else "Lyrics") }
        if (shown) {
            var online by remember { mutableStateOf(svc.lyricsOnline()) }
            androidx.compose.material3.Checkbox(online, { online = it; svc.setLyricsOnline(it); loaded = false })
            Text("Look up online (LRCLIB)", style = MaterialTheme.typography.labelSmall, color = Fx.TextDim)
        }
    }
    if (!shown) return
    LaunchedEffect(item.id, loaded) {
        if (!loaded) { lyrics = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { svc.loadLyrics(item) }.getOrNull() }; loaded = true }
    }
    val l = lyrics
    when {
        !loaded -> Text("Looking for lyrics…", color = Fx.TextDim, style = MaterialTheme.typography.bodySmall)
        l == null || l.lines.isEmpty() -> Text("No lyrics found (embedded tags, a .lrc next to the file" + (if (svc.lyricsOnline()) ", LRCLIB)" else ")"), color = Fx.TextDim, style = MaterialTheme.typography.bodySmall)
        !l.synced -> Text(l.lines.joinToString("\n") { it.text }, style = MaterialTheme.typography.bodyMedium, color = Fx.Text)
        else -> {
            val cur = l.lineAt(positionMs)
            Column {
                for (i in (cur - 2).coerceAtLeast(0)..minOf(l.lines.size - 1, cur + 3)) {
                    Text(l.lines[i].text.ifBlank { "♪" }, style = if (i == cur) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                        color = if (i == cur) Fx.Text else Fx.TextFaint, fontWeight = if (i == cur) FontWeight.SemiBold else FontWeight.Normal)
                }
                Text("Source: ${l.source}", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
            }
        }
    }
}

/** Finds DLNA/UPnP renderers and casts the current track to the chosen one. */
@Composable
private fun CastDialog(svc: PlayerService, onClose: () -> Unit) {
    var found by remember { mutableStateOf<List<com.fidelis.cast.Renderer>?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(Unit) { found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { svc.discoverRenderers() }.getOrDefault(emptyList()) } }
    AlertDialog(onDismissRequest = onClose, containerColor = Fx.SurfaceHigh,
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        title = { Text("Cast to a streamer") },
        text = {
            Column {
                val f = found
                when {
                    f == null -> Text("Looking for DLNA/UPnP renderers on this Wi-Fi…", color = Fx.TextDim)
                    f.isEmpty() -> Text("None found. The streamer must be on the same network, with DLNA/UPnP on.", color = Fx.TextDim)
                    else -> f.forEach { r ->
                        Text(r.name + (r.model?.let { " · $it" } ?: ""), modifier = Modifier.fillMaxWidth().clickable {
                            scope.launch {
                                status = "Connecting to ${r.name}…"
                                val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { svc.castTo(r) } }
                                res.fold({ fmt -> if (fmt is com.fidelis.cast.CastFormat.Refused) status = "Refused: ${fmt.why}" else onClose() }, { status = "Failed: ${it.message}" })
                            }
                        }.padding(vertical = 10.dp))
                    }
                }
                status?.let { Text(it, color = Fx.Warn, style = MaterialTheme.typography.bodySmall) }
                Text("Fidelis sends the original FLAC (or bit-exact WAV/L16 if the streamer cannot take FLAC). It never transcodes lossily.",
                    style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint, modifier = Modifier.padding(top = 8.dp))
            }
        })
}

@Composable
private fun CastPanel(svc: PlayerService, st: com.fidelis.cast.CastState) {
    Column(Modifier.fillMaxWidth().padding(16.dp).background(Fx.Surface, RoundedCornerShape(16.dp)).padding(16.dp)) {
        Text("Casting to ${st.renderer}", style = MaterialTheme.typography.titleSmall)
        Text(st.status, color = if (st.status.contains("delivered") && !st.status.contains("%")) Fx.Good else Fx.Warn, style = MaterialTheme.typography.bodySmall)
        Text("${st.title} · ${st.transport.lowercase().replace('_', ' ')} · ${st.positionMs / 1000 / 60}:${"%02d".format(st.positionMs / 1000 % 60)}" +
            (if (!st.connected) " · reconnecting" else ""), style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
        Text(st.note, style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
        if (st.count > 1) Text("Track ${st.index + 1} of ${st.count}", style = MaterialTheme.typography.labelSmall, color = Fx.TextDim)
        Row {
            TextButton(onClick = { Thread { runCatching { svc.cast.previous() } }.start() }) { Text("‹") }
            TextButton(onClick = { Thread { runCatching { if (st.transport == "PLAYING") svc.cast.pause() else svc.cast.play() } }.start() }) { Text(if (st.transport == "PLAYING") "Pause" else "Play") }
            TextButton(onClick = { Thread { runCatching { svc.cast.next() } }.start() }, enabled = st.index + 1 < st.count) { Text("›") }
            TextButton(onClick = { Thread { svc.cast.stop() }.start() }) { Text("Stop casting") }
        }
        st.volume?.let { v ->
            var vol by remember(v) { mutableStateOf(v.toFloat()) }
            Text("Streamer volume: ${vol.toInt()}", style = MaterialTheme.typography.labelSmall, color = Fx.TextDim)
            androidx.compose.material3.Slider(vol, { vol = it }, valueRange = 0f..100f, onValueChangeFinished = { Thread { runCatching { svc.cast.setVolume(vol.toInt()) } }.start() })
        }
    }
}

/** The play queue: jump to a track, move tracks up or down, remove them. The playing track stays put. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun QueueSheet(svc: PlayerService, ui: PlayerUiState, onClose: () -> Unit) {
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onClose, containerColor = Fx.SurfaceHigh) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Queue · ${ui.queue.size} tracks", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = svc::toggleShuffle) { Text(if (ui.shuffle) "Shuffle: on" else "Shuffle: off", color = if (ui.shuffle) MaterialTheme.colorScheme.primary else Fx.TextDim) }
        }
        val listState = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = ui.index.coerceAtLeast(0))
        androidx.compose.foundation.lazy.LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            items(ui.queue.size, key = { "${ui.queue[it].id}#$it" }) { i ->
                val q = ui.queue[i]
                val current = i == ui.index
                Row(Modifier.fillMaxWidth().clickable { svc.jumpTo(i) }.padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(q.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (current) MaterialTheme.colorScheme.primary else if (i < ui.index) Fx.TextFaint else Fx.Text,
                            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal)
                        Text(q.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
                    }
                    if (!current) {
                        TextButton(onClick = { svc.moveInQueue(i, i - 1) }, enabled = i > 0) { Text("↑") }
                        TextButton(onClick = { svc.moveInQueue(i, i + 1) }, enabled = i < ui.queue.size - 1) { Text("↓") }
                        IconButton(onClick = { svc.removeFromQueue(i) }) { Icon(FIcons.Delete, "Remove from queue", tint = Fx.TextFaint) }
                    } else Icon(FIcons.NowPlaying, "Playing", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(12.dp))
                }
            }
        }
    }
}
