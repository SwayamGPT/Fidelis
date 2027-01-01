package com.fidelis.player.ui

import com.fidelis.player.ui.theme.fxGlow
import com.fidelis.player.ui.theme.ThemeState
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import com.fidelis.player.ui.theme.fxCard
import com.fidelis.playback.PlayState
import com.fidelis.playback.RepeatMode
import com.fidelis.audio.api.pipeline.EvidenceState as E

@Composable
fun NowPlayingScreen(
    service: PlayerService?, ui: PlayerUiState, art: ImageBitmap?,
    onOverlay: (Overlay) -> Unit, onRescan: () -> Unit, onBrowse: () -> Unit, onSearch: () -> Unit,
    size: SizeClass = SizeClass.COMPACT,
) {
    val item = ui.queue.getOrNull(ui.index)
    var inspecting by remember { mutableStateOf<com.fidelis.playback.QueueItem?>(null) }
    var casting by remember { mutableStateOf(false) }
    // Lyrics: loaded per track, positioned by a smooth clock, opened full screen on tap.
    var lyricsOpen by remember { mutableStateOf(false) }
    var lyricsOnline by remember { mutableStateOf(service?.lyricsOnline() ?: false) }
    val lyrics = rememberLyrics(item?.id) { if (service != null && item != null) service.loadLyrics(item) else null }
    val lyricPos = rememberSmoothPosition(ui.positionMs, ui.state == PlayState.PLAYING)
    val lyricsUi = LyricsUiState(lyrics, lyricPos, lyricsOnline, onEnableOnline = { service?.setLyricsOnline(true); lyricsOnline = true; lyrics.generation++ }, onOpen = { lyricsOpen = true })
    Box(Modifier.fillMaxSize()) {
        // Backdrop: the cover, small and blurred (cached), faded into the background. Styles with their own
        // backdrop (gradient, app-wide blurred cover) and "reduce transparency" skip it.
        val fx = Fx.t
        if (art != null && item != null && !fx.effects.translucent && !ThemeState.prefs.reduceTransparency && !ThemeState.lowRam) {
            val small by androidx.compose.runtime.produceState<ImageBitmap?>(null, item.id, art) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { BackdropCache.get(item.id, art) }
            }
            small?.let { Image(it, null, Modifier.fillMaxSize().blur(40.dp), contentScale = ContentScale.Crop, alpha = if (fx.dark) 0.55f else 0.35f) }
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Fx.c.background.copy(alpha = 0.55f), Fx.c.background.copy(alpha = 0.85f), Fx.c.background))))
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(20.dp, 8.dp, 4.dp, 0.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("NOW PLAYING", style = MaterialTheme.typography.labelSmall, color = Fx.c.textSecondary, modifier = Modifier.weight(1f))
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = Fx.c.textSecondary) }
                    DropdownMenu(menu, { menu = false }, containerColor = Fx.c.surfaceOverlay) {
                        DropdownMenuItem({ Text("DJ") }, { menu = false; onOverlay(Overlay.DJ) })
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
                else -> Player(service, ui, item.title, item.artist, if (com.fidelis.player.dj.DjController.autoplay.isAutoplay(item.id)) listOf("Autoplay", item.album).filter { it.isNotBlank() }.joinToString(" · ") else item.album, art, size, lyricsUi)
            }
        }
        // Full-screen synced lyrics.
        val lx = lyrics.lyrics
        if (lyricsOpen && lx != null && item != null && service != null) {
            androidx.activity.compose.BackHandler { lyricsOpen = false }
            LyricsFullView(lx, lyricPos, item.title, item.artist, onSeek = { service.seekTo(it) }, onClose = { lyricsOpen = false })
        }
    }
}

@Composable
private fun Player(svc: PlayerService, ui: PlayerUiState, title: String, artist: String, album: String, art: ImageBitmap?, size: SizeClass, lyricsUi: LyricsUiState) {
    val page = Fx.t.spacing.page.dp
    if (size == SizeClass.COMPACT) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = page)) {
            Spacer(Modifier.height(12.dp))
            Cover(art, title, album, Modifier.fillMaxWidth().widthIn(max = 520.dp).align(Alignment.CenterHorizontally))
            Spacer(Modifier.height(24.dp))
            PlayerDetails(svc, ui, title, artist, album, lyricsUi)
        }
    } else {
        // Wide screens: artwork beside the details.
        Row(Modifier.fillMaxSize().padding(horizontal = page), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            Box(Modifier.weight(0.45f).fillMaxHeight(), contentAlignment = Alignment.Center) { Cover(art, title, album, Modifier.widthIn(max = 480.dp).fillMaxWidth()) }
            Column(Modifier.weight(0.55f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                Spacer(Modifier.height(24.dp))
                PlayerDetails(svc, ui, title, artist, album, lyricsUi)
            }
        }
    }
}

/** The cover: square, a fixed size for the screen, cross-fading between tracks. */
@Composable
private fun Cover(art: ImageBitmap?, title: String, album: String, modifier: Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    val shape = Fx.shape(20)
    val glow = if (Fx.t.effects.softShadows) Fx.c.onSurface.copy(alpha = 0.25f) else accent
    androidx.compose.animation.Crossfade(art, modifier.aspectRatio(1f).shadow(24.dp, shape, ambientColor = glow, spotColor = glow), label = "cover",
        animationSpec = androidx.compose.animation.core.tween(com.fidelis.design.Transitions.colour(ThemeState.reduceMotion) * 2)) { a ->
        if (a != null) Image(a, title, Modifier.fillMaxSize().fxCard(shape).clip(shape), contentScale = ContentScale.Crop)
        else Box(Modifier.fillMaxSize()) { Artwork(null, album.ifBlank { title }, shape, Modifier.fillMaxSize()) }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun PlayerDetails(svc: PlayerService, ui: PlayerUiState, title: String, artist: String, album: String, lyricsUi: LyricsUiState) {
    var details by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(artist, style = MaterialTheme.typography.titleMedium, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (album.isNotBlank()) Text(album, style = MaterialTheme.typography.bodyMedium, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(12.dp))
        val dur = ui.durationMs.coerceAtLeast(1)
        val seekColors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Fx.c.divider)
        Slider(
            value = dragging ?: (ui.positionMs.toFloat() / dur).coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { svc.seekTo((it * dur).toLong()) }; dragging = null },
            colors = seekColors,
            // A small dot that grows while dragging; a thicker track than the default.
            thumb = { Box(Modifier.size(if (dragging != null) 20.dp else 12.dp).fxGlow(CircleShape).background(accent, CircleShape)) },
            track = { st -> SliderDefaults.Track(st, colors = seekColors, modifier = Modifier.height(6.dp), drawStopIndicator = null, thumbTrackGapSize = 0.dp) },
        )
        Row(Modifier.fillMaxWidth()) {
            Text(fmtTime(dragging?.let { (it * dur).toLong() } ?: ui.positionMs), style = MaterialTheme.typography.labelMedium, color = Fx.c.textSecondary, modifier = Modifier.weight(1f))
            Text(fmtTime(ui.durationMs), style = MaterialTheme.typography.labelMedium, color = Fx.c.textSecondary)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = svc::toggleShuffle) { Icon(FIcons.Shuffle, if (ui.shuffle) "Shuffle on" else "Shuffle off", tint = if (ui.shuffle) accent else Fx.c.textTertiary) }
            IconButton(onClick = svc::previous, Modifier.size(56.dp)) { Icon(FIcons.Prev, "Previous", tint = Fx.c.onSurface, modifier = Modifier.size(34.dp)) }
            Box(Modifier.size(76.dp).fxGlow(CircleShape).background(accent, if (Fx.t.shapes.pill) CircleShape else Fx.shape(8)).clip(if (Fx.t.shapes.pill) CircleShape else Fx.shape(8)).clickable(onClick = svc::toggle), contentAlignment = Alignment.Center) {
                Icon(if (ui.state == PlayState.PLAYING) FIcons.Pause else FIcons.Play, "Play or pause", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(40.dp))
            }
            IconButton(onClick = svc::next, Modifier.size(56.dp)) { Icon(FIcons.Next, "Next", tint = Fx.c.onSurface, modifier = Modifier.size(34.dp)) }
            IconButton(onClick = svc::cycleRepeat) {
                Icon(if (ui.repeat == RepeatMode.ONE) FIcons.RepeatOne else FIcons.Repeat, "Repeat ${ui.repeat.name.lowercase()}",
                    tint = if (ui.repeat == RepeatMode.OFF) Fx.c.textTertiary else accent)
            }
        }
        // Secondary actions: queue, sleep timer, signal path.
        var queueOpen by remember { mutableStateOf(false) }
        val accentColor = accent
        var sleepOpen by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = svc::toggleFavourite) { Text(if (ui.favourite) "♥" else "♡", color = if (ui.favourite) accentColor else Fx.c.textSecondary, style = MaterialTheme.typography.titleLarge) }
            var playlistOpen by remember { mutableStateOf(false) }
            IconButton(onClick = { playlistOpen = true }) { Text("+", color = Fx.c.textSecondary, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { contentDescription = "Add to playlist" }) }
            if (playlistOpen) PlaylistPicker(svc.collections, onPick = { svc.addCurrentToPlaylist(it) }) { playlistOpen = false }
            IconButton(onClick = { queueOpen = true }) { Icon(FIcons.Queue, "Queue", tint = Fx.c.textSecondary) }
            Box {
                IconButton(onClick = { sleepOpen = true }) { Icon(FIcons.Timer, "Sleep timer", tint = if (ui.sleepAt != null || ui.sleepAtTrackEnd) accent else Fx.c.textSecondary) }
                DropdownMenu(sleepOpen, { sleepOpen = false }, containerColor = Fx.c.surfaceOverlay) {
                    listOf(15, 30, 45, 60, 90).forEach { m -> DropdownMenuItem({ Text("$m minutes") }, { sleepOpen = false; svc.setSleepTimer(m) }) }
                    DropdownMenuItem({ Text("End of this track") }, { sleepOpen = false; svc.setSleepTimer(null, endOfTrack = true) })
                    if (ui.sleepAt != null || ui.sleepAtTrackEnd) DropdownMenuItem({ Text("Cancel timer") }, { sleepOpen = false; svc.setSleepTimer(null) })
                }
            }
            IconButton(onClick = { details = !details }) { Icon(FIcons.Wave, "Signal path", tint = if (details) accent else Fx.c.textSecondary) }
        }
        ui.sleepAt?.let { at -> Text("Sleep in ${((at - System.currentTimeMillis()) / 60_000).coerceAtLeast(0) + 1} min", style = MaterialTheme.typography.labelSmall, color = accent, modifier = Modifier.align(Alignment.CenterHorizontally)) }
        if (ui.sleepAtTrackEnd) Text("Pauses at the end of this track", style = MaterialTheme.typography.labelSmall, color = accent, modifier = Modifier.align(Alignment.CenterHorizontally))
        if (queueOpen) QueueSheet(svc, ui) { queueOpen = false }
        Spacer(Modifier.height(20.dp))
        StreamStrip(ui, svc)
        Spacer(Modifier.height(8.dp))
        HiFiReadout(ui) { details = !details }
        if (details) OutputDetails(ui, svc)
        Spacer(Modifier.height(12.dp))
        LyricsCard(lyricsUi.holder, lyricsUi.pos, lyricsUi.online, lyricsUi.onEnableOnline, lyricsUi.onOpen)
        ui.error?.let { Text(it, color = Fx.c.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * A streamed track (spec §8): where it comes from, its state and integrity label, how much is buffered,
 * Retry when the source is stuck or gone, and Save to library.
 */
@Composable
fun StreamStrip(ui: PlayerUiState, service: com.fidelis.player.service.PlayerService?) {
    val hub = com.fidelis.player.acquire.StreamingController.hub ?: return
    val item = ui.queue.getOrNull(ui.index) ?: return
    val label = hub.label(item, ui.state) ?: return
    StreamStripView(label, ui.state, hub.bufferedSeconds(item), hub.status(item)?.note, hub.streamInfo(item), hub.saveSource(item) != null,
        onRetry = { service?.retryStream() }, onSave = { com.fidelis.player.acquire.AcquireController.saveStream(item) })
}

/** Picks a playlist (or makes a new one) for the song playing now; a streamed song is saved first. */
@Composable
fun PlaylistPicker(collections: com.fidelis.library.Collections, onPick: (Long) -> Unit, onClose: () -> Unit) {
    val lists = remember { collections.playlists().filter { it.name != "Favourites" } }
    var name by remember { mutableStateOf("") }
    androidx.compose.material3.AlertDialog(onDismissRequest = onClose, containerColor = Fx.c.surfaceOverlay,
        title = { Text("Add to playlist") },
        text = {
            Column {
                lists.forEach { p -> Text(p.name + " · ${p.entries}", Modifier.fillMaxWidth().clickable { onPick(p.id); onClose() }.padding(vertical = 10.dp)) }
                OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text("New playlist name") }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = { if (name.isNotBlank()) { onPick(collections.create(name.trim())); onClose() } }, enabled = name.isNotBlank()) { Text("Create and add") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}

/** The stream strip from plain values (also rendered by the screenshot tests). */
@Composable
fun StreamStripView(label: String, state: com.fidelis.playback.PlayState, bufferedSeconds: Double?, note: String?,
                    info: com.fidelis.torrent.stream.StreamingHub.StreamInfo?, canSave: Boolean,
                    onRetry: () -> Unit, onSave: () -> Unit, infoOpen: Boolean = false) {
    val accent = MaterialTheme.colorScheme.primary
    Column(Modifier.fillMaxWidth().fxCard(Fx.shape(16)).padding(16.dp, 12.dp)) {
        Text("STREAM", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = when (state) {
            com.fidelis.playback.PlayState.SOURCE_UNAVAILABLE -> Fx.c.error
            com.fidelis.playback.PlayState.RETRY_REQUIRED, com.fidelis.playback.PlayState.BUFFERING -> Fx.c.warning
            else -> Fx.c.onSurface })
        bufferedSeconds?.let { secs ->
            Text("%.0f s buffered ahead".format(java.util.Locale.ROOT, secs), style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
        }
        note?.takeIf { it != label && !label.contains(it) }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
        }
        var open by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(infoOpen) }
        if (open) info?.let { si ->
            val lines = listOfNotNull(
                si.rateBytesPerSecond?.let { "Rate: ${"%.0f".format(java.util.Locale.ROOT, it / 1024.0)} KB/s" },
                si.bufferedSeconds?.let { "Buffered: ${"%.0f".format(java.util.Locale.ROOT, it)} s ahead" },
                "Cache: ${si.cache}", si.integrity?.let { "Integrity: $it" }, si.mode?.takeIf { it != note })
            Column(Modifier.padding(top = 6.dp)) { for (l in lines) Text(l, style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary) }
        }
        // One row: the info toggle and the actions (no empty row when there is nothing to do).
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 2.dp)) {
            if (info != null) androidx.compose.material3.TextButton(onClick = { open = !open }, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp)) {
                Text(if (open) "Hide stream info" else "Stream info", color = accent) }
            if (state == com.fidelis.playback.PlayState.RETRY_REQUIRED || state == com.fidelis.playback.PlayState.SOURCE_UNAVAILABLE)
                androidx.compose.material3.TextButton(onClick = onRetry) { Text("Retry", color = accent) }
            if (canSave) androidx.compose.material3.TextButton(onClick = onSave) { Text("Save to library", color = accent) }
        }
    }
}

/** The hi-fi strip: what the file is, where it goes, and whether that path is bit-perfect. */
@Composable
private fun HiFiReadout(ui: PlayerUiState, onClick: () -> Unit) {
    val src = ui.plan?.source
    val out = ui.output
    Column(Modifier.fillMaxWidth().fxCard(Fx.shape(16)).clickable(onClick = onClick).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("SOURCE", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
                Text(ui.sourceLabel ?: src?.let { "${it.sourceBits}-bit / ${khz(it.sampleRate)} kHz" } ?: "—", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            Column(Modifier.weight(1f)) {
                Text("OUTPUT", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
                Text(out?.device ?: ui.dspDevice, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusBadge(out, ui.plan?.mode?.label, ui.report)
            when (ui.md5) {
                Md5Status.VERIFIED -> Pill("MD5 ✓", Fx.c.success)
                Md5Status.MISMATCH -> Pill("MD5 MISMATCH", Fx.c.error, filled = true)
                else -> {}
            }
            if (ui.dsp.active) Pill("DSP", Fx.c.warning)
        }
    }
}

@Composable
private fun StatusBadge(status: AudioOutputStatus?, planLabel: String?, report: com.fidelis.audio.api.pipeline.PlaybackReport? = null) {
    // One rule for every claim: the playback report's assessment. Until it exists, the mode.
    if (report != null) {
        val st = report.assessment.bitPerfect
        val mixerNote = status?.mixerNote?.takeIf { st != E.VERIFIED }
        Pill(report.badge + (mixerNote?.let { " · $it" } ?: ""), when (st) { E.VERIFIED -> Fx.c.success; E.FAILED -> Fx.c.error; else -> Fx.c.warning }, filled = st == E.VERIFIED)
        return
    }
    val text = status?.badge ?: (planLabel?.let { "$it · checking…" } ?: "Checking output…")
    val color = when {
        status?.showBitPerfectBadge == true -> Fx.c.success
        status?.problems?.isNotEmpty() == true -> Fx.c.error
        else -> Fx.c.warning
    }
    Pill(text, color, filled = status?.showBitPerfectBadge == true)
}

/** The pipeline as the report sees it: each check with its scope and evidence state. */
@Composable
private fun PipelineView(r: com.fidelis.audio.api.pipeline.PlaybackReport) {
    var open by remember { mutableStateOf<com.fidelis.audio.api.pipeline.VerificationScope?>(null) }
    Text("PIPELINE", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
    Text(r.assessment.summary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
        color = when (r.assessment.bitPerfect) { E.VERIFIED -> Fx.c.success; E.FAILED -> Fx.c.error; else -> Fx.c.warning })
    if (r.processing.isNotEmpty()) Text("Processing: " + r.processing.joinToString("; ") { it.description }, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
    r.checks.forEach { c ->
        val mark = when (c.state) { E.VERIFIED -> "✓"; E.FAILED -> "✗"; E.UNKNOWN -> "?"; else -> "~" }
        val color = when (c.state) { E.VERIFIED -> Fx.c.success; E.FAILED -> Fx.c.error; else -> Fx.c.textSecondary }
        Column(Modifier.fillMaxWidth().clickable { open = if (open == c.scope) null else c.scope }.padding(vertical = 2.dp)) {
            Text("$mark ${c.scope.label} · ${c.state.label}", style = MaterialTheme.typography.bodySmall, color = color)
            if (open == c.scope) Text(c.detail, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        }
    }
    r.assessment.notProven.forEach { Text("Not proven: $it", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary) }
}

@Composable
private fun OutputDetails(ui: PlayerUiState, svc: PlayerService) {
    val ctx = LocalContext.current
    val advanced by svc.advanced.collectAsState()
    Column(Modifier.fillMaxWidth().padding(top = 12.dp).fxCard(Fx.shape(16)).padding(16.dp)) {
        val s = ui.output
        if (!advanced) {
            // The plain version: what is happening, in one sentence; the checks are in Settings → Advanced.
            Text(ui.report?.assessment?.summary ?: s?.let { "Output: ${it.output ?: it.level}" } ?: "Checking the output…", style = MaterialTheme.typography.bodyMedium)
            ui.report?.processing?.filter { !it.lossless }?.takeIf { it.isNotEmpty() }?.let { p ->
                Text("Changed on the way: " + p.joinToString(", ") { it.description }, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            }
        } else if (s == null) Text("Checking the output…", style = MaterialTheme.typography.bodySmall)
        else {
            Text("Verification: ${s.level}", style = MaterialTheme.typography.titleSmall)
            s.problems.forEach { Text("✗ $it", style = MaterialTheme.typography.bodySmall, color = Fx.c.error) }
            s.reasons.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
            if (s.output != null) Text("Output format: ${s.output}", style = MaterialTheme.typography.bodySmall)
        }
        ui.directHint?.let { dac ->
            Spacer(Modifier.height(10.dp))
            Text("This phone's mixer is not bit-perfect, so Android resamples what $dac receives. Direct USB sends the file to the DAC untouched.",
                style = MaterialTheme.typography.bodySmall, color = Fx.c.warning)
            TextButton(onClick = { svc.setDirectEnabled(true) }) { Text("Turn on Direct USB") }
        }
        if (advanced) ui.report?.let { Spacer(Modifier.height(10.dp)); PipelineView(it) }
        if (advanced) {
            Spacer(Modifier.height(10.dp))
            Text("SIGNAL PATH", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
            SignalPathView(ui.signalPath)
        }
        if (advanced && !ui.dumpGranted) Text(
            "To let Fidelis confirm bit-perfect output with Android itself, run once from a computer:\n" +
                "adb shell pm grant ${ctx.packageName} android.permission.DUMP",
            style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, modifier = Modifier.padding(top = 6.dp))
        if (ui.plan?.mode?.name?.startsWith("BIT_PERFECT") == true) Text(
            "Bit-perfect output bypasses Android volume: set the level on the DAC or start low.",
            style = MaterialTheme.typography.bodySmall, color = Fx.c.warning, modifier = Modifier.padding(top = 4.dp))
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
                    if (com.fidelis.codec.flac.Decoders.sniff(src) !in com.fidelis.codec.flac.Decoders.PCM_KINDS) null
                    else com.fidelis.library.inspect.Inspector.inspect(src)
                }
            }.onSuccess { r -> if (r == null) failed = "Inspection covers PCM files (FLAC, WAV, AIFF). DSD is not inspected as PCM." else report = r }
             .onFailure { failed = it.message ?: "inspection failed" }
        }
    }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    AlertDialog(onDismissRequest = onClose, containerColor = Fx.c.surfaceOverlay,
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        dismissButton = { report?.let { r -> TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(r.toText())) }) { Text("Copy") } } },
        title = { Text("Inspect: ${item.title}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val r = report
                when {
                    failed != null -> Text(failed!!, color = Fx.c.warning)
                    r == null -> Text("Decoding the whole file and measuring…", color = Fx.c.textSecondary)
                    else -> {
                        Text(r.chip, fontWeight = FontWeight.SemiBold, color = if (r.findings.any { it.problem && it.confidence != com.fidelis.library.inspect.Confidence.WEAK }) Fx.c.warning else Fx.c.success)
                        Spectrum(r.spectrum)
                        r.findings.forEach { f ->
                            Text("${f.property}: ${f.verdict}", style = MaterialTheme.typography.bodyMedium, color = if (f.problem) Fx.c.warning else Fx.c.onSurface, modifier = Modifier.padding(top = 8.dp))
                            Text(f.confidence.label, style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
                            f.evidence.forEach { e -> Text("· $e", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
                        }
                        Text("Cannot be established: " + r.cannotEstablish.joinToString("; "), style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        })
}

@Composable
private fun Spectrum(points: List<Pair<Double, Double>>) {
    if (points.isEmpty()) return
    val line = MaterialTheme.colorScheme.primary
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
    Text("Average spectrum, 0 to ${"%.1f".format(java.util.Locale.ROOT, points.last().first / 1000)} kHz", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
}

/** Lyrics, following the playback position when they are synced. Hidden until asked for. */
/** Finds DLNA/UPnP renderers and casts the current track to the chosen one. */
@Composable
private fun CastDialog(svc: PlayerService, onClose: () -> Unit) {
    var found by remember { mutableStateOf<List<com.fidelis.cast.Renderer>?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(Unit) { found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { svc.discoverRenderers() }.getOrDefault(emptyList()) } }
    AlertDialog(onDismissRequest = onClose, containerColor = Fx.c.surfaceOverlay,
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        title = { Text("Cast to a streamer") },
        text = {
            Column {
                val f = found
                when {
                    f == null -> Text("Looking for DLNA/UPnP renderers on this Wi-Fi…", color = Fx.c.textSecondary)
                    f.isEmpty() -> Text("None found. The streamer must be on the same network, with DLNA/UPnP on.", color = Fx.c.textSecondary)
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
                status?.let { Text(it, color = Fx.c.warning, style = MaterialTheme.typography.bodySmall) }
                Text("Fidelis sends the original FLAC (or bit-exact WAV/L16 if the streamer cannot take FLAC). It never transcodes lossily.",
                    style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary, modifier = Modifier.padding(top = 8.dp))
            }
        })
}

@Composable
private fun CastPanel(svc: PlayerService, st: com.fidelis.cast.CastState) {
    Column(Modifier.fillMaxWidth().padding(16.dp).fxCard(Fx.shape(16)).padding(16.dp)) {
        Text("Casting to ${st.renderer}", style = MaterialTheme.typography.titleSmall)
        Text(st.status, color = if (st.status.contains("delivered") && !st.status.contains("%")) Fx.c.success else Fx.c.warning, style = MaterialTheme.typography.bodySmall)
        Text("${st.title} · ${st.transport.lowercase().replace('_', ' ')} · ${st.positionMs / 1000 / 60}:${"%02d".format(st.positionMs / 1000 % 60)}" +
            (if (!st.connected) " · reconnecting" else ""), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        Text(st.note, style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
        if (st.count > 1) Text("Track ${st.index + 1} of ${st.count}", style = MaterialTheme.typography.labelSmall, color = Fx.c.textSecondary)
        Row {
            TextButton(onClick = { Thread { runCatching { svc.cast.previous() } }.start() }) { Text("‹") }
            TextButton(onClick = { Thread { runCatching { if (st.transport == "PLAYING") svc.cast.pause() else svc.cast.play() } }.start() }) { Text(if (st.transport == "PLAYING") "Pause" else "Play") }
            TextButton(onClick = { Thread { runCatching { svc.cast.next() } }.start() }, enabled = st.index + 1 < st.count) { Text("›") }
            TextButton(onClick = { Thread { svc.cast.stop() }.start() }) { Text("Stop casting") }
        }
        st.volume?.let { v ->
            var vol by remember(v) { mutableStateOf(v.toFloat()) }
            Text("Streamer volume: ${vol.toInt()}", style = MaterialTheme.typography.labelSmall, color = Fx.c.textSecondary)
            androidx.compose.material3.Slider(vol, { vol = it }, valueRange = 0f..100f, onValueChangeFinished = { Thread { runCatching { svc.cast.setVolume(vol.toInt()) } }.start() })
        }
    }
}

/** The play queue: jump to a track, move tracks up or down, remove them. The playing track stays put. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun QueueSheet(svc: PlayerService, ui: PlayerUiState, onClose: () -> Unit) {
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onClose, containerColor = Fx.c.surfaceOverlay) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Queue · ${ui.queue.size} tracks", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = svc::toggleShuffle) { Text(if (ui.shuffle) "Shuffle: on" else "Shuffle: off", color = if (ui.shuffle) MaterialTheme.colorScheme.primary else Fx.c.textSecondary) }
        }
        val listState = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = ui.index.coerceAtLeast(0))
        Text("Drag ≡ to reorder · tap to play", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary, modifier = Modifier.padding(horizontal = 20.dp))
        QueueList(ui.queue.mapIndexed { i, q -> QueueRow("${q.id}#$i", q.title, com.fidelis.player.dj.DjController.autoplay.reasons[q.id]?.let { r -> "Autoplay · ${q.artist} · $r" } ?: q.artist) }, ui.index,
            onJump = { svc.jumpTo(it) }, onMove = { from, to -> svc.moveInQueue(from, to) }, onRemove = { svc.removeFromQueue(it) },
            modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp), state = listState)
    }
}

/** Lyrics state handed from the screen to the player column. */
class LyricsUiState(val holder: LyricsHolder, val pos: androidx.compose.runtime.MutableLongState, val online: Boolean, val onEnableOnline: () -> Unit, val onOpen: () -> Unit)
