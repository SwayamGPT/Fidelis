package com.fidelis.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.codec.flac.Md5Status
import com.fidelis.desktop.AppState
import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.library.DesktopAlbum
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.desktop.player.PlayerUi
import com.fidelis.playback.PlayState
import com.fidelis.playback.RepeatMode
import com.fidelis.spotify.Session
import com.fidelis.spotify.StreamingState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import javax.swing.JFileChooser
import com.fidelis.audio.api.pipeline.EvidenceState as E

fun formatMs(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }
fun khz(rate: Int): String = if (rate % 1000 == 0) "${rate / 1000}" else "%.1f".format(java.util.Locale.ROOT, rate / 1000.0)
fun mb(bytes: Long): String = if (bytes >= 1_000_000_000) "%.2f GB".format(bytes / 1e9) else "%.0f MB".format(bytes / 1e6)

enum class Page(val label: String) { NOW("Now Playing"), LIBRARY("Library"), SEARCH("Search"), DOWNLOADS("Downloads"), PLAYLISTS("Playlists"), SOUND("Sound"), NETWORK("Network"), SPOTIFY("Spotify") }

@Composable
fun FidelisDesktop(app: DesktopApp) {
    val st by app.state.collectAsState()
    val acq by app.acquire.state.collectAsState()
    val ui by (app.player?.ui ?: remember { MutableStateFlow(PlayerUi()) }).collectAsState()
    val sp by app.spotify.ui.collectAsState()
    val spState by (app.spotify.provider?.state ?: remember { MutableStateFlow(StreamingState()) }).collectAsState()
    var page by remember { mutableStateOf(Page.NOW) }

    val current = ui.current
    val cover by produceState<Cover?>(null, current?.key) { value = current?.let { ArtCache.load(it.key, open = it.open) } }

    FidelisTheme(cover?.accent ?: Fx.DefaultAccent) {
        Surface(Modifier.fillMaxSize(), color = Fx.Bg) {
            Row(Modifier.fillMaxSize()) {
                Rail(page, acq.active) { page = it }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    (st.engineError ?: ui.error ?: st.message ?: if (page == Page.SPOTIFY) sp.message ?: spState.error else null)?.let { Banner(it) }
                    UpdateBanner(app)
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (page) {
                            Page.NOW -> NowPlayingPage(app, ui, cover) { page = Page.LIBRARY }
                            Page.LIBRARY -> LibraryPage(app, st, ui)
                            Page.SEARCH -> SearchPage(app, acq)
                            Page.DOWNLOADS -> DownloadsPage(app, acq, st)
                            Page.SOUND -> DspPane(app, ui, Modifier.fillMaxSize())
                            Page.NETWORK -> NetworkPage(app)
                            Page.PLAYLISTS -> PlaylistsPage(app, st)
                            Page.SPOTIFY -> SpotifyPane(app, sp, Modifier.fillMaxSize())
                        }
                        acq.message?.let { Toast(it) { app.acquire.dismissMessage() } }
                    }
                    // Spotify gets its own surface with attribution; it never shares the local Now Playing.
                    if (st.session == Session.SPOTIFY && spState.item != null) Box(Modifier.background(Fx.Surface)) { SpotifyNowPlaying(app, spState) }
                    else if (page != Page.NOW) PlayerBar(app, ui, cover) { page = Page.NOW }
                }
            }
        }
    }
}

@Composable
private fun Rail(page: Page, active: Int, onSelect: (Page) -> Unit) {
    NavigationRail(containerColor = Fx.Bg, modifier = Modifier.fillMaxHeight().padding(vertical = 8.dp), header = {
        Text("Fidelis", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 12.dp))
    }) {
        Page.entries.forEach { p ->
            val icon: ImageVector = when (p) {
                Page.NOW -> FIcons.NowPlaying; Page.LIBRARY -> FIcons.Library; Page.SEARCH -> Icons.Default.Search
                Page.DOWNLOADS -> FIcons.Download; Page.SOUND -> FIcons.Tune; Page.SPOTIFY -> FIcons.Spotify; Page.NETWORK -> FIcons.Library; Page.PLAYLISTS -> FIcons.Queue
            }
            NavigationRailItem(
                selected = page == p, onClick = { onSelect(p) },
                icon = { Box { Icon(icon, p.label); if (p == Page.DOWNLOADS && active > 0) Box(Modifier.size(8.dp).align(Alignment.TopEnd).background(MaterialTheme.colorScheme.primary, CircleShape)) } },
                label = { Text(p.label, style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                colors = NavigationRailItemDefaults.colors(selectedIconColor = MaterialTheme.colorScheme.primary, selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f), unselectedIconColor = Fx.TextDim, unselectedTextColor = Fx.TextDim),
            )
        }
    }
}

@Composable
private fun Banner(text: String) {
    Text(text, Modifier.fillMaxWidth().background(Fx.Warn.copy(alpha = 0.12f)).padding(12.dp, 8.dp), color = Fx.Warn, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Toast(text: String, onDismiss: () -> Unit) {
    LaunchedEffect(text) { delay(3500); onDismiss() }
    Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.BottomCenter) {
        Text(text, Modifier.background(Fx.SurfaceHigh, RoundedCornerShape(12.dp)).clickable(onClick = onDismiss).padding(16.dp, 10.dp), color = Fx.Text)
    }
}

@Composable
fun PageTitle(title: String, subtitle: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(28.dp, 24.dp, 20.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        trailing()
    }
}

// ---- Now Playing ---------------------------------------------------------------------------------

@Composable
private fun NowPlayingPage(app: DesktopApp, ui: PlayerUi, cover: Cover?, onBrowse: () -> Unit) {
    val t = ui.current
    val accent = MaterialTheme.colorScheme.primary
    Box(Modifier.fillMaxSize()) {
        if (cover != null) {
            Image(cover.image, null, Modifier.fillMaxSize().blur(90.dp), contentScale = ContentScale.Crop, alpha = 0.5f)
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Fx.Bg.copy(alpha = 0.5f), Fx.Bg.copy(alpha = 0.9f)))))
        }
        if (t == null) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(FIcons.Disc, null, tint = Fx.TextFaint, modifier = Modifier.size(72.dp))
                Spacer(Modifier.height(16.dp))
                Text("Nothing playing", style = MaterialTheme.typography.headlineSmall)
                Text("Pick an album from your library, or find one on Soulseek.", color = Fx.TextDim)
                Spacer(Modifier.height(16.dp))
                Button(onClick = onBrowse, shape = RoundedCornerShape(50)) { Text("Browse library") }
            }
            return@Box
        }
        Row(Modifier.fillMaxSize().padding(48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(48.dp)) {
            Box(Modifier.weight(1f).widthIn(max = 560.dp).aspectRatio(1f)) {
                Artwork(t.key, t.album.ifBlank { t.title }, RoundedCornerShape(20.dp), Modifier.fillMaxSize(), open = t.open)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Text("NOW PLAYING", style = MaterialTheme.typography.labelSmall, color = Fx.TextDim)
                Spacer(Modifier.height(8.dp))
                Text(t.title, style = MaterialTheme.typography.displaySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(t.artist, style = MaterialTheme.typography.headlineSmall, color = accent, maxLines = 1)
                if (t.album.isNotBlank()) Text(t.album, style = MaterialTheme.typography.titleMedium, color = Fx.TextDim, maxLines = 1)
                Spacer(Modifier.height(24.dp))
                Seek(app, ui)
                Spacer(Modifier.height(12.dp))
                Transport(app, ui, big = true)
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FavouriteButton(app, t)
                    app.player?.let { QueueAndTimer(it, ui) }
                }
                Spacer(Modifier.height(20.dp))
                HiFiReadout(ui)
                app.player?.let { p -> LyricsPanel(p, t, ui.positionMs) }
                app.player?.let { p -> CastSection(p, t, ui.positionMs) }
            }
        }
    }
}

@Composable
private fun Seek(app: DesktopApp, ui: PlayerUi) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    Column {
        Slider(drag ?: ui.positionMs.toFloat(), { drag = it }, valueRange = 0f..ui.durationMs.coerceAtLeast(1).toFloat(),
            onValueChangeFinished = { drag?.let { app.player?.seek(it.toLong()) }; drag = null },
            colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Fx.Line))
        Row(Modifier.fillMaxWidth()) {
            Text(formatMs(drag?.toLong() ?: ui.positionMs), style = MaterialTheme.typography.labelMedium, color = Fx.TextDim, modifier = Modifier.weight(1f))
            Text(formatMs(ui.durationMs), style = MaterialTheme.typography.labelMedium, color = Fx.TextDim)
        }
    }
}

@Composable
private fun Transport(app: DesktopApp, ui: PlayerUi, big: Boolean) {
    val p = app.player
    val accent = MaterialTheme.colorScheme.primary
    val size = if (big) 72.dp else 48.dp
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (big) 20.dp else 8.dp)) {
        IconButton(onClick = { p?.toggleShuffle() }) { Icon(FIcons.Shuffle, if (ui.shuffle) "Shuffle on" else "Shuffle off", tint = if (ui.shuffle) accent else Fx.TextFaint) }
        IconButton(onClick = { p?.previous() }, enabled = p != null) { Icon(FIcons.Prev, "Previous", tint = Fx.Text, modifier = Modifier.size(if (big) 34.dp else 26.dp)) }
        Box(Modifier.size(size).background(accent, CircleShape).clickable(enabled = p != null && ui.queue.isNotEmpty()) { app.toggleLocal() }, contentAlignment = Alignment.Center) {
            Icon(if (ui.state == PlayState.PLAYING) FIcons.Pause else FIcons.Play, "Play or pause", tint = Fx.Bg, modifier = Modifier.size(size * 0.5f))
        }
        IconButton(onClick = { p?.next() }, enabled = p != null) { Icon(FIcons.Next, "Next", tint = Fx.Text, modifier = Modifier.size(if (big) 34.dp else 26.dp)) }
        IconButton(onClick = { p?.setRepeat(RepeatMode.entries[(ui.repeat.ordinal + 1) % RepeatMode.entries.size]) }) {
            Icon(if (ui.repeat == RepeatMode.ONE) FIcons.RepeatOne else FIcons.Repeat, "Repeat", tint = if (ui.repeat == RepeatMode.OFF) Fx.TextFaint else accent)
        }
    }
}

/** Sleep timer menu and the play queue (jump, reorder, remove). */
@Composable
private fun QueueAndTimer(p: com.fidelis.desktop.player.DesktopPlayer, ui: PlayerUi) {
    val accent = MaterialTheme.colorScheme.primary
    var sleep by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { showQueue = !showQueue }) { Icon(FIcons.Queue, null, tint = Fx.TextDim, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (showQueue) "Hide queue" else "Queue (${ui.queue.size})") }
        Box {
            TextButton(onClick = { sleep = true }) {
                Icon(FIcons.Timer, null, tint = if (ui.sleepAt != null || ui.sleepAtTrackEnd) accent else Fx.TextDim, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                Text(ui.sleepAt?.let { "Sleep in ${((it - System.currentTimeMillis()) / 60_000).coerceAtLeast(0) + 1} min" } ?: if (ui.sleepAtTrackEnd) "Sleep after this track" else "Sleep timer")
            }
            DropdownMenu(sleep, { sleep = false }, containerColor = Fx.SurfaceHigh) {
                listOf(15, 30, 45, 60, 90).forEach { m -> DropdownMenuItem(text = { Text("$m minutes") }, onClick = { sleep = false; p.setSleepTimer(m) }) }
                DropdownMenuItem(text = { Text("End of this track") }, onClick = { sleep = false; p.setSleepTimer(null, endOfTrack = true) })
                if (ui.sleepAt != null || ui.sleepAtTrackEnd) DropdownMenuItem(text = { Text("Cancel timer") }, onClick = { sleep = false; p.setSleepTimer(null) })
            }
        }
    }
    if (showQueue) Column(Modifier.fillMaxWidth().background(Fx.Surface, RoundedCornerShape(12.dp)).padding(8.dp)) {
        ui.queue.forEachIndexed { i, t ->
            val cur = i == ui.index
            Row(Modifier.fillMaxWidth().clickable { p.jumpTo(i) }.padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}", Modifier.width(32.dp), color = Fx.TextFaint, style = MaterialTheme.typography.labelSmall)
                Text(t.title + " · " + t.artist, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (cur) accent else if (i < ui.index) Fx.TextFaint else Fx.Text, fontWeight = if (cur) FontWeight.SemiBold else FontWeight.Normal)
                if (!cur) {
                    TextButton(onClick = { p.moveInQueue(i, i - 1) }, enabled = i > 0) { Text("↑") }
                    TextButton(onClick = { p.moveInQueue(i, i + 1) }, enabled = i < ui.queue.size - 1) { Text("↓") }
                    IconButton(onClick = { p.removeFromQueue(i) }) { Icon(FIcons.Delete, "Remove from queue", tint = Fx.TextFaint, modifier = Modifier.size(18.dp)) }
                }
            }
        }
    }
}

/** Source format, output device, the bit-perfect verdict and the signal path. */
@Composable
private fun HiFiReadout(ui: PlayerUi) {
    var path by remember { mutableStateOf(false) }
    val out = ui.output
    val color = when { out == null -> Fx.TextDim; out.showBitPerfectBadge -> Fx.Good; out.problems.isNotEmpty() -> Fx.Bad; else -> Fx.Warn }
    Column(Modifier.fillMaxWidth().background(Fx.Surface.copy(alpha = 0.85f), RoundedCornerShape(16.dp)).clickable { path = !path }.padding(20.dp)) {
        Row {
            Column(Modifier.weight(1f)) {
                Text("SOURCE", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
                Text(ui.current?.format?.let { "FLAC $it" } ?: "—", style = MaterialTheme.typography.titleLarge)
            }
            Column(Modifier.weight(1f)) {
                Text("OUTPUT", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
                Text(ui.deviceName ?: "No device", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                out?.output?.let { Text("${it.sourceBits}-bit in ${it.encoding.containerBits} · ${khz(it.sampleRate)} kHz", style = MaterialTheme.typography.bodySmall, color = Fx.TextDim) }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill(ui.badge, ui.report?.let { reportColor(it) } ?: color, filled = ui.report?.assessment?.bitPerfect == com.fidelis.audio.api.pipeline.EvidenceState.VERIFIED || (ui.report == null && out?.showBitPerfectBadge == true))
            if (ui.current?.let { ui.md5[it.key] } == Md5Status.VERIFIED) Pill("MD5 ✓", Fx.Good)
            if (ui.dsp.active) Pill("DSP", Fx.Warn)
            if (UiSettings.advanced) ui.engine?.takeIf { it.underrunEvents > 0 }?.let { Pill("underruns ${it.underrunEvents}", Fx.Warn) }
        }
        if (!UiSettings.advanced) ui.report?.assessment?.summary?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.TextDim, modifier = Modifier.padding(top = 6.dp)) }
        if (UiSettings.advanced) out?.let { o -> (o.problems.ifEmpty { o.reasons.drop(1) }).take(3).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = if (o.problems.isNotEmpty()) Fx.Bad else Fx.TextDim, modifier = Modifier.padding(top = 4.dp)) } }
        Text("Volume: set it on the DAC (exclusive mode applies none).", style = MaterialTheme.typography.bodySmall, color = Fx.TextFaint, modifier = Modifier.padding(top = 6.dp))
        if (path && UiSettings.advanced) {
            ui.report?.let { r ->
                Spacer(Modifier.height(12.dp)); Text("PIPELINE", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
                Text(r.assessment.summary, style = MaterialTheme.typography.bodyMedium, color = when (r.assessment.bitPerfect) { E.VERIFIED -> Fx.Good; E.FAILED -> Fx.Bad; else -> Fx.Warn })
                r.checks.forEach { c ->
                    Text("${when (c.state) { E.VERIFIED -> "✓"; E.FAILED -> "✗"; E.UNKNOWN -> "?"; else -> "~" }} ${c.scope.label} · ${c.state.label}: ${c.detail}",
                        style = MaterialTheme.typography.bodySmall, color = when (c.state) { E.VERIFIED -> Fx.Good; E.FAILED -> Fx.Bad; else -> Fx.TextDim })
                }
                r.assessment.notProven.forEach { Text("Not proven: $it", style = MaterialTheme.typography.bodySmall, color = Fx.TextFaint) }
            }
            Spacer(Modifier.height(12.dp)); Text("SIGNAL PATH", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint); SignalPathView(ui.signalPath)
        }
        else if (UiSettings.advanced) Text("Click for the signal path", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun PlayerBar(app: DesktopApp, ui: PlayerUi, cover: Cover?, onOpen: () -> Unit) {
    val t = ui.current
    Column(Modifier.fillMaxWidth().background(Fx.Surface)) {
        LinearProgressIndicator(progress = { (ui.positionMs.toFloat() / ui.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(2.dp),
            color = MaterialTheme.colorScheme.primary, trackColor = Color.Transparent, drawStopIndicator = {})
        Row(Modifier.fillMaxWidth().padding(12.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(onClick = onOpen), verticalAlignment = Alignment.CenterVertically) {
                if (t != null) Artwork(t.key, t.album.ifBlank { t.title }, RoundedCornerShape(8.dp), Modifier.size(52.dp), open = t.open)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(t?.title ?: "Nothing playing", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(t?.let { "${it.artist} · ${it.album}" } ?: "", style = MaterialTheme.typography.bodySmall, color = Fx.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Transport(app, ui, big = false)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                val out = ui.output
                Pill(ui.badge, ui.report?.let { reportColor(it) } ?: when { out == null -> Fx.TextDim; out.showBitPerfectBadge -> Fx.Good; out.problems.isNotEmpty() -> Fx.Bad; else -> Fx.Warn },
                    filled = ui.report?.assessment?.bitPerfect == com.fidelis.audio.api.pipeline.EvidenceState.VERIFIED || (ui.report == null && out?.showBitPerfectBadge == true))
            }
        }
    }
}

// ---- Library -------------------------------------------------------------------------------------

@Composable
private fun LibraryPage(app: DesktopApp, st: AppState, ui: PlayerUi) {
    var open by remember { mutableStateOf<String?>(null) }
    var filter by remember { mutableStateOf("") }
    val album = st.albums.firstOrNull { it.key == open }
    if (album != null) { AlbumPage(app, album, ui) { open = null }; return }
    Column(Modifier.fillMaxSize()) {
        PageTitle("Library", "${st.albums.size} albums · ${st.albums.sumOf { it.tracks.size }} tracks · ${st.source}${if (st.loading) " · loading…" else ""} · ${st.hub}") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { app.player?.shufflePlay(st.albums.flatMap { it.tracks }) }, enabled = st.albums.isNotEmpty(), shape = RoundedCornerShape(50)) {
                    Icon(FIcons.Shuffle, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Shuffle all")
                }
                Spacer(Modifier.width(8.dp))
                LibraryActions(app, st, ui)
            }
        }
        OutlinedTextField(filter, { filter = it }, Modifier.padding(horizontal = 28.dp).widthIn(max = 420.dp).fillMaxWidth(), singleLine = true,
            placeholder = { Text("Filter albums and artists") }, leadingIcon = { Icon(Icons.Default.Search, null, tint = Fx.TextDim) }, shape = RoundedCornerShape(14.dp))
        val q = filter.trim().lowercase()
        var sort by remember { mutableStateOf("Artist") }
        val shown = remember(st.albums, q, sort) {
            (if (q.isEmpty()) st.albums else st.albums.filter { q in it.title.lowercase() || q in it.artist.lowercase() }).let { l -> when (sort) {
                "Title" -> l.sortedBy { it.title.lowercase() }
                "Year" -> l.sortedByDescending { it.year ?: 0 }
                "Quality" -> l.sortedByDescending { a -> a.tracks.maxOfOrNull { it.format } ?: "" }
                else -> l
            } }
        }
        Row(Modifier.padding(horizontal = 28.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Sort", color = Fx.TextFaint, style = MaterialTheme.typography.labelMedium)
            listOf("Artist", "Title", "Year", "Quality").forEach { o -> TextButton(onClick = { sort = o }) { Text(o, color = if (o == sort) MaterialTheme.colorScheme.primary else Fx.TextDim) } }
        }
        if (shown.isEmpty()) Text(if (st.albums.isEmpty()) "No music yet: open a folder, start the hub, or find albums in Search." else "Nothing matches.", color = Fx.TextDim, modifier = Modifier.padding(28.dp))
        LazyVerticalGrid(GridCells.Adaptive(180.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(28.dp, 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            items(shown, key = { it.key }) { a ->
                Column(Modifier.clickable { open = a.key }) {
                    val first = a.tracks.firstOrNull()
                    Artwork(first?.key, a.title, RoundedCornerShape(12.dp), Modifier.fillMaxWidth().aspectRatio(1f), open = first?.open)
                    Spacer(Modifier.height(8.dp))
                    Text(a.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(a.artist + (a.year?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall, color = Fx.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun LibraryActions(app: DesktopApp, st: AppState, ui: PlayerUi) {
    var menu by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { app.useHub() }) { Text("Hub library") }
        TextButton(onClick = {
            val fc = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; dialogTitle = "Music folder" }
            if (fc.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) app.openFolder(fc.selectedFile ?: File("."))
        }) { Text("Open folder…") }
        Box {
            OutlinedButton(onClick = { menu = true }, enabled = st.devices.isNotEmpty(), shape = RoundedCornerShape(50)) { Text(ui.deviceName ?: "Output device", maxLines = 1) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Fx.SurfaceHigh) {
                st.devices.forEach { d -> DropdownMenuItem(text = { Text(d.name + if (d.isDefault) "  (default)" else "") }, onClick = { menu = false; app.selectDevice(d) }) }
            }
        }
    }
}

@Composable
private fun AlbumPage(app: DesktopApp, album: DesktopAlbum, ui: PlayerUi, onBack: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    var addOne by remember { mutableStateOf<DesktopTrack?>(null) }
    addOne?.let { t -> AddToPlaylistDialog(app, listOf(t)) { addOne = null } }
    Column(Modifier.fillMaxSize()) {
        IconButton(onClick = onBack, Modifier.padding(12.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Fx.Text) }
        Row(Modifier.padding(horizontal = 28.dp), verticalAlignment = Alignment.Bottom) {
            val first = album.tracks.firstOrNull()
            Artwork(first?.key, album.title, RoundedCornerShape(16.dp), Modifier.size(220.dp), open = first?.open)
            Spacer(Modifier.width(28.dp))
            Column {
                Text("ALBUM", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
                Text(album.title, style = MaterialTheme.typography.displaySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(album.artist, style = MaterialTheme.typography.titleLarge, color = accent)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    album.year?.let { Pill(it.toString()) }
                    first?.format?.let { Pill("FLAC $it", accent) }
                    Pill("${album.tracks.size} tracks")
                }
                Spacer(Modifier.height(14.dp))
                var confirm by remember { mutableStateOf(false) }
                var note by remember { mutableStateOf<String?>(null) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { app.playLocal(album.tracks, 0) }, shape = RoundedCornerShape(50)) { Icon(FIcons.Play, null, Modifier.size(20.dp)); Spacer(Modifier.width(6.dp)); Text("Play") }
                    OutlinedButton(onClick = { app.player?.shufflePlay(album.tracks) }, shape = RoundedCornerShape(50)) { Icon(FIcons.Shuffle, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Shuffle") }
                    TextButton(onClick = { app.player?.playNext(album.tracks) }) { Text("Play next") }
                    TextButton(onClick = { app.player?.addToQueue(album.tracks) }) { Text("Add to queue") }
                    var toPlaylist by remember { mutableStateOf(false) }
                    TextButton(onClick = { toPlaylist = true }) { Text("Add to playlist…") }
                    if (toPlaylist) AddToPlaylistDialog(app, album.tracks) { toPlaylist = false }
                    TextButton(onClick = { confirm = true }) { Icon(FIcons.Delete, null, tint = Fx.Bad, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Delete album", color = Fx.Bad) }
                }
                note?.let { Text(it, color = Fx.TextDim, style = MaterialTheme.typography.bodySmall) }
                if (confirm) AlertDialog(onDismissRequest = { confirm = false }, containerColor = Fx.SurfaceHigh,
                    title = { Text("Delete “${album.title}”?") },
                    text = { Text("${album.tracks.size} files will be moved to the Recycle Bin.") },
                    confirmButton = { TextButton(onClick = { confirm = false; note = app.deleteTracks(album.tracks); onBack() }) { Text("Delete", color = Fx.Bad) } },
                    dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
            }
        }
        Spacer(Modifier.height(16.dp))
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            itemsIndexed(album.tracks, key = { _, t -> t.key }) { i, t ->
                val playing = ui.current?.key == t.key
                Row(Modifier.fillMaxWidth().clickable { app.playLocal(album.tracks, i) }.padding(12.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(40.dp)) {
                        if (playing) Icon(FIcons.NowPlaying, "Playing", tint = accent, modifier = Modifier.size(16.dp))
                        else Text(if (t.number > 0) t.number.toString() else "", color = Fx.TextFaint, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(t.title, Modifier.weight(1f), color = if (playing) accent else Fx.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (ui.md5[t.key] == Md5Status.VERIFIED) { Pill("MD5 ✓", Fx.Good); Spacer(Modifier.width(10.dp)) }
                    Text(t.format, Modifier.width(64.dp), style = MaterialTheme.typography.labelMedium, color = Fx.TextFaint)
                    Text(formatMs(t.durationMs), Modifier.width(56.dp), style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = Fx.TextFaint) }
                        DropdownMenu(menu, { menu = false }, containerColor = Fx.SurfaceHigh) {
                            DropdownMenuItem(text = { Text("Play next") }, onClick = { menu = false; app.player?.playNext(listOf(t)) })
                            DropdownMenuItem(text = { Text("Add to queue") }, onClick = { menu = false; app.player?.addToQueue(listOf(t)) })
                            DropdownMenuItem(text = { Text("Add to playlist…") }, onClick = { menu = false; addOne = t })
                            DropdownMenuItem(text = { Text("Delete file", color = Fx.Bad) }, onClick = { menu = false; app.deleteTracks(listOf(t)) })
                        }
                    }
                }
            }
        }
    }
}


private fun reportColor(r: com.fidelis.audio.api.pipeline.PlaybackReport) = when (r.assessment.bitPerfect) {
    com.fidelis.audio.api.pipeline.EvidenceState.VERIFIED -> Fx.Good
    com.fidelis.audio.api.pipeline.EvidenceState.FAILED -> Fx.Bad
    else -> Fx.Warn
}

@Composable
private fun LyricsPanel(p: com.fidelis.desktop.player.DesktopPlayer, t: com.fidelis.desktop.library.DesktopTrack, positionMs: Long) {
    var shown by remember { mutableStateOf(false) }
    var lyrics by remember(t.key) { mutableStateOf<com.fidelis.library.lyrics.Lyrics?>(null) }
    var loaded by remember(t.key) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { shown = !shown }) { Text(if (shown) "Hide lyrics" else "Lyrics") }
        if (shown) {
            var online by remember { mutableStateOf(p.lyricsOnline) }
            Checkbox(online, { online = it; p.lyricsOnline = it; loaded = false })
            Text("Look up online (LRCLIB)", style = MaterialTheme.typography.labelSmall, color = Fx.TextDim)
        }
    }
    if (!shown) return
    LaunchedEffect(t.key, loaded) {
        if (!loaded) { lyrics = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { p.loadLyrics(t) }.getOrNull() }; loaded = true }
    }
    val l = lyrics
    when {
        !loaded -> Text("Looking for lyrics…", color = Fx.TextDim)
        l == null || l.lines.isEmpty() -> Text("No lyrics found (embedded tags, a .lrc next to the file" + (if (p.lyricsOnline) ", LRCLIB)" else ")"), color = Fx.TextDim)
        !l.synced -> Text(l.lines.joinToString("\n") { it.text })
        else -> {
            val cur = l.lineAt(positionMs)
            for (i in (cur - 2).coerceAtLeast(0)..minOf(l.lines.size - 1, cur + 4))
                Text(l.lines[i].text.ifBlank { "♪" }, style = if (i == cur) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
                    color = if (i == cur) Fx.Text else Fx.TextFaint)
            Text("Source: ${l.source}", style = MaterialTheme.typography.labelSmall, color = Fx.TextFaint)
        }
    }
}

/** DLNA/UPnP casting of the current track (original FLAC, else bit-exact WAV/L16, else refused). */
@Composable
private fun CastSection(p: com.fidelis.desktop.player.DesktopPlayer, t: com.fidelis.desktop.library.DesktopTrack, positionMs: Long) {
    val st by p.castState.collectAsState()
    var found by remember { mutableStateOf<List<com.fidelis.cast.Renderer>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val s = st
    if (s != null) {
        Text("Casting to ${s.renderer}: ${s.status}", color = if (s.status.contains("delivered") && !s.status.contains("%")) Fx.Good else Fx.Warn)
        Text("${s.transport.lowercase().replace('_', ' ')} · ${formatMs(s.positionMs)}" + (if (!s.connected) " · reconnecting" else ""), color = Fx.TextDim, style = MaterialTheme.typography.bodySmall)
        Text(s.note, color = Fx.TextFaint, style = MaterialTheme.typography.labelSmall)
        if (s.count > 1) Text("Track ${s.index + 1} of ${s.count}: ${s.title}", color = Fx.TextDim, style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { p.cast.previous() } } }) { Text("Previous") }
            TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { if (s.transport == "PLAYING") p.cast.pause() else p.cast.play() } } }) { Text(if (s.transport == "PLAYING") "Pause" else "Play") }
            TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { p.cast.next() } } }, enabled = s.index + 1 < s.count) { Text("Next") }
            TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { p.cast.stop() } }) { Text("Stop casting") }
        }
        s.volume?.let { v ->
            var vol by remember(v) { mutableStateOf(v.toFloat()) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Streamer volume ${vol.toInt()}", color = Fx.TextDim, style = MaterialTheme.typography.bodySmall)
                androidx.compose.material3.Slider(vol, { vol = it }, valueRange = 0f..100f, modifier = Modifier.widthIn(max = 260.dp),
                    onValueChangeFinished = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { p.cast.setVolume(vol.toInt()) } } })
            }
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = {
            searching = true; note = null
            scope.launch { found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { p.cast.discover() }.getOrDefault(emptyList()) }; searching = false }
        }) { Text(if (searching) "Looking for streamers…" else "Cast to a streamer") }
    }
    found?.let { list ->
        if (list.isEmpty()) Text("No DLNA/UPnP renderers found on this network.", color = Fx.TextDim, style = MaterialTheme.typography.bodySmall)
        list.forEach { r ->
            TextButton(onClick = {
                scope.launch {
                    val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { p.castTo(r, t, positionMs) } }
                    note = res.fold({ f -> (f as? com.fidelis.cast.CastFormat.Refused)?.let { "Refused: ${it.why}" } }, { "Failed: ${it.message}" })
                    if (note == null) found = null
                }
            }) { Text(r.name + (r.model?.let { " · $it" } ?: "")) }
        }
    }
    note?.let { Text(it, color = Fx.Warn, style = MaterialTheme.typography.bodySmall) }
}

/** "Fidelis X is available": Install / Later, download progress, errors. */
@Composable
private fun UpdateBanner(app: DesktopApp) {
    val st by app.updates.state.collectAsState()
    val text = when (val s = st) {
        is com.fidelis.desktop.DesktopUpdate.Available -> "Fidelis ${s.release.version} is available (you have ${app.updates.currentVersion})"
        is com.fidelis.desktop.DesktopUpdate.Downloading -> "Downloading Fidelis ${s.release.version}… ${s.percent}%"
        is com.fidelis.desktop.DesktopUpdate.Failed -> s.message
        else -> return
    }
    Row(Modifier.fillMaxWidth().background(Fx.SurfaceHigh).padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        if (st is com.fidelis.desktop.DesktopUpdate.Available) TextButton(onClick = { app.updates.install() }) { Text("Install and restart") }
        if (st is com.fidelis.desktop.DesktopUpdate.Available || st is com.fidelis.desktop.DesktopUpdate.Failed) TextButton(onClick = { app.updates.dismiss() }) { Text("Later", color = Fx.TextDim) }
    }
}
