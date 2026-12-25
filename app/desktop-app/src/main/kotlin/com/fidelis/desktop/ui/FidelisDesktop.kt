package com.fidelis.desktop.ui

import androidx.compose.foundation.layout.heightIn

import androidx.compose.ui.graphics.toArgb

import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material.icons.filled.Share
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

enum class Page(val label: String) { NOW("Now Playing"), LIBRARY("Library"), PLAYLISTS("Playlists"), DJ("DJ"), SEARCH("Search"), SPOTIFY("Spotify"), DOWNLOADS("Downloads"), TORRENTS("Torrents"), NETWORK("Network"), SOUND("Sound"), SETTINGS("Settings") }

/** Rail groups: Listen, Discover, Tools; Settings is pinned at the bottom. */
private val RAIL_GROUPS = listOf(
    "Listen" to listOf(Page.NOW, Page.LIBRARY, Page.PLAYLISTS, Page.DJ),
    "Discover" to listOf(Page.SEARCH, Page.SPOTIFY, Page.DOWNLOADS, Page.TORRENTS, Page.NETWORK),
    "Tools" to listOf(Page.SOUND),
)

@Composable
fun FidelisDesktop(app: DesktopApp, nav: NavRequests = remember { NavRequests() }) {
    val st by app.state.collectAsState()
    val acq by app.acquire.state.collectAsState()
    val ui by (app.player?.ui ?: remember { MutableStateFlow(PlayerUi()) }).collectAsState()
    val sp by app.spotify.ui.collectAsState()
    val spState by (app.spotify.provider?.state ?: remember { MutableStateFlow(StreamingState()) }).collectAsState()
    var page by remember { mutableStateOf(Page.NOW) }
    LaunchedEffect(nav) { nav.pages.collect { page = it } }

    val current = ui.current
    val cover by produceState<Cover?>(null, current?.key) { value = current?.let { ArtCache.load(it.key, open = it.open) } }
    // Album accent: computed once per cover (ArtCache), so the palette changes only when the track does.
    LaunchedEffect(current?.key, cover) { ThemeState.albumAccent = cover?.accent?.toArgb() }

    FidelisTheme {
        val fx = Fx.t
        Box(Modifier.fillMaxSize().fxBackground()) {
            // Glass: the playing cover, small (96 px, cached) and blurred, behind everything.
            val backdrop = current?.let { if (cover != null) BackdropCache.get(it.key) else null }
            if (fx.effects.blurArtwork && backdrop != null)
                Image(backdrop, null, Modifier.fillMaxSize().blur(48.dp), contentScale = ContentScale.Crop, alpha = fx.effects.artworkAlpha)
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
                            Page.TORRENTS -> TorrentPage(app) { page = Page.SETTINGS }
                            Page.SOUND -> DspPane(app, ui, Modifier.fillMaxSize())
                            Page.NETWORK -> NetworkPage(app)
                            Page.PLAYLISTS -> PlaylistsPage(app, st)
                            Page.DJ -> DjPage(app)
                            Page.SPOTIFY -> SpotifyPane(app, sp, Modifier.fillMaxSize())
                            Page.SETTINGS -> SettingsPage(app)
                        }
                        acq.message?.let { Toast(it) { app.acquire.dismissMessage() } }
                    }
                    // Spotify gets its own surface with attribution; it never shares the local Now Playing.
                    if (st.session == Session.SPOTIFY && spState.item != null) Box(Modifier.fxCard(androidx.compose.ui.graphics.RectangleShape)) { SpotifyNowPlaying(app, spState) }
                    else if (page != Page.NOW) PlayerBar(app, ui, cover) { page = Page.NOW }
                }
            }
        }
    }
}

/** Page requests from keyboard shortcuts (Ctrl+F, Ctrl+L, Ctrl+,). */
class NavRequests { val pages = kotlinx.coroutines.flow.MutableSharedFlow<Page>(extraBufferCapacity = 4); fun go(p: Page) { pages.tryEmit(p) } }

private fun Page.icon(): ImageVector = when (this) {
    Page.NOW -> FIcons.NowPlaying; Page.LIBRARY -> FIcons.Library; Page.SEARCH -> Icons.Default.Search
    Page.DOWNLOADS -> FIcons.Download; Page.TORRENTS -> Icons.Default.Share; Page.SOUND -> FIcons.Tune; Page.SPOTIFY -> FIcons.Spotify; Page.NETWORK -> FIcons.Network
    Page.PLAYLISTS -> FIcons.Queue; Page.SETTINGS -> Icons.Default.Settings; Page.DJ -> FIcons.Wave
}

/** Fixed-width rail: grouped pages, a selected indicator bar, tooltips, Settings at the bottom. Floats as a card in Glass and Neon. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun Rail(page: Page, active: Int, onSelect: (Page) -> Unit) {
    val fx = Fx.t
    val floating = fx.effects.floatingNavigation
    val outer = if (floating) Modifier.padding(10.dp).fxCard(Fx.shape(18), high = true) else Modifier.background(if (fx.effects.translucent) Fx.c.surface else Fx.c.background)
    Column(Modifier.width(if (floating) 116.dp else 100.dp).fillMaxHeight().then(outer).padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Image(androidx.compose.ui.res.painterResource("fidelis-icon.png"), "Fidelis", Modifier.size(40.dp))
        Text("Fidelis", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 2.dp, bottom = 8.dp))
        RAIL_GROUPS.forEachIndexed { gi, (group, pages) ->
            if (gi > 0) Box(Modifier.padding(vertical = 6.dp).width(36.dp).height(1.dp).background(Fx.c.divider))
            Text(group.uppercase(), style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary, modifier = Modifier.padding(vertical = 4.dp))
            pages.forEach { p -> RailItem(p, page == p, active) { onSelect(p) } }
        }
        Spacer(Modifier.weight(1f))
        RailItem(Page.SETTINGS, page == Page.SETTINGS, 0) { onSelect(Page.SETTINGS) }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun RailItem(p: Page, selected: Boolean, active: Int, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    val ms = com.fidelis.design.Transitions.selection(ThemeState.prefs.reduceMotion)
    val bar by androidx.compose.animation.core.animateDpAsState(if (selected) 18.dp else 0.dp, androidx.compose.animation.core.tween(ms), label = "rail")
    androidx.compose.foundation.TooltipArea(tooltip = {
        Text(p.label, Modifier.fxCard(Fx.shape(6), overlay = true).padding(8.dp, 4.dp), style = MaterialTheme.typography.bodySmall)
    }, delayMillis = 500) {
        Row(Modifier.width(96.dp).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).height(bar).background(accent, Fx.pill))
            Column(Modifier.weight(1f).padding(horizontal = 6.dp).clip(Fx.shape(10)).background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                .then(if (selected) Modifier.fxGlow(Fx.shape(10)) else Modifier).clickable(onClick = onClick).padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Box {
                    Icon(p.icon(), p.label, tint = if (selected) accent else Fx.c.textSecondary)
                    if (p == Page.DOWNLOADS && active > 0) Box(Modifier.size(8.dp).align(Alignment.TopEnd).background(accent, CircleShape))
                }
                Text(if (p == Page.NOW) "Playing" else p.label, style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp), color = if (selected) accent else Fx.c.textSecondary, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun Banner(text: String) {
    Text(text, Modifier.fillMaxWidth().background(Fx.c.warning.copy(alpha = 0.12f)).padding(12.dp, 8.dp), color = Fx.c.warning, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Toast(text: String, onDismiss: () -> Unit) {
    LaunchedEffect(text) { delay(3500); onDismiss() }
    Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.BottomCenter) {
        Text(text, Modifier.fxCard(Fx.shape(12), overlay = true).clickable(onClick = onDismiss).padding(16.dp, 10.dp), color = Fx.c.onSurface)
    }
}

@Composable
fun PageTitle(title: String, subtitle: String? = null, inset: Boolean = true, trailing: @Composable () -> Unit = {}) {
    // inset = false when the page already pads its content (the title then lines up with it).
    Row(Modifier.fillMaxWidth().padding(if (inset) Fx.t.spacing.page.dp else 0.dp, 24.dp, if (inset) 20.dp else 0.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        trailing()
    }
}

// ---- Now Playing ---------------------------------------------------------------------------------

/** A streamed track (spec §8): source, state and integrity label, buffered seconds, Retry and Save to library. */
@Composable
private fun StreamStrip(app: DesktopApp, ui: PlayerUi) {
    val item = ui.queue.getOrNull(ui.index)?.streamed ?: return
    val hub = app.acquire.streaming
    val label = hub.label(item, ui.state) ?: return
    val accent = MaterialTheme.colorScheme.primary
    Column(Modifier.fillMaxWidth().fxCard(Fx.shape(16)).padding(16.dp, 12.dp)) {
        Text("STREAM", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
        Text(label, color = when (ui.state) {
            PlayState.SOURCE_UNAVAILABLE -> Fx.c.error
            PlayState.RETRY_REQUIRED, PlayState.BUFFERING -> Fx.c.warning
            else -> Fx.c.onSurface })
        hub.bufferedSeconds(item)?.let { Text("%.0f s buffered ahead".format(java.util.Locale.ROOT, it), style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary) }
        hub.status(item)?.note?.takeIf { !label.contains(it) }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary) }
        var info by remember { mutableStateOf(false) }
        TextButton(onClick = { info = !info }) { Text(if (info) "Hide stream info" else "Stream info", color = accent) }
        if (info) hub.streamInfo(item)?.let { si ->
            listOfNotNull(si.rateBytesPerSecond?.let { "Rate: ${"%.0f".format(java.util.Locale.ROOT, it / 1024.0)} KB/s" },
                si.bufferedSeconds?.let { "Buffered: ${"%.0f".format(java.util.Locale.ROOT, it)} s ahead" },
                "Cache: ${si.cache}", si.integrity?.let { "Integrity: $it" }, si.mode).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ui.state == PlayState.RETRY_REQUIRED || ui.state == PlayState.SOURCE_UNAVAILABLE)
                TextButton(onClick = { app.player?.retryStream() }) { Text("Retry", color = accent) }
            if (hub.soulseekSource(item) != null) TextButton(onClick = { app.acquire.saveStreamed(item) }) { Text("Save to library", color = accent) }
        }
    }
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun NowPlayingPage(app: DesktopApp, ui: PlayerUi, cover: Cover?, onBrowse: () -> Unit) {
    val t = ui.current
    // Synced lyrics: loaded per track, positioned by a smooth clock; the full view covers the page.
    var lyricsOpen by remember { mutableStateOf(false) }
    var lyricsOnline by remember { mutableStateOf(app.player?.lyricsOnline ?: false) }
    val lyrics = rememberLyrics(t?.key) { val p = app.player; if (p != null && t != null) p.loadLyrics(t) else null }
    val lyricPos = rememberSmoothPosition(ui.positionMs, ui.state == PlayState.PLAYING)
    val accent = MaterialTheme.colorScheme.primary
    Box(Modifier.fillMaxSize()) {
        val small = t?.let { BackdropCache.get(it.key) }
        if (cover != null && small != null && !Fx.t.effects.translucent && !ThemeState.prefs.reduceTransparency) {
            Image(small, null, Modifier.fillMaxSize().blur(48.dp), contentScale = ContentScale.Crop, alpha = if (Fx.t.dark) 0.5f else 0.3f)
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Fx.c.background.copy(alpha = 0.5f), Fx.c.background.copy(alpha = 0.9f)))))
        }
        if (t == null) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(FIcons.Disc, null, tint = Fx.c.textTertiary, modifier = Modifier.size(72.dp))
                Spacer(Modifier.height(16.dp))
                Text("Nothing playing", style = MaterialTheme.typography.headlineSmall)
                Text("Pick an album from your library, or find one on Soulseek.", color = Fx.c.textSecondary)
                Spacer(Modifier.height(16.dp))
                Button(onClick = onBrowse, shape = Fx.pill) { Text("Browse library") }
            }
            return@Box
        }
        // Responsive: stacked below 1000 dp; otherwise artwork (clamped) beside the details, with a maximum content width.
        // Modern Media (large artwork) gives the cover more of the page and oversized controls.
        val large = Fx.t.effects.largeArtwork
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          val wide = maxWidth >= 1000.dp
          val pad = if (wide) 48.dp else Fx.t.spacing.page.dp
          val artMax = if (large) 640.dp else 560.dp
          val art = @Composable { m: Modifier ->
              Box(m.aspectRatio(1f).shadow(28.dp, Fx.shape(20), ambientColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f), spotColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))) {
                  androidx.compose.animation.Crossfade(t.key, label = "cover", animationSpec = androidx.compose.animation.core.tween(com.fidelis.design.Transitions.colour(ThemeState.prefs.reduceMotion) * 2)) { k ->
                      Artwork(k, t.album.ifBlank { t.title }, Fx.shape(20), Modifier.fillMaxSize(), open = t.open)
                  }
              }
          }
          val layout = @Composable { content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit ->
              if (wide) Row(Modifier.widthIn(max = 1500.dp).fillMaxSize().padding(pad), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(pad)) {
                  art(Modifier.weight(if (large) 1.2f else 1f).widthIn(min = 320.dp, max = artMax))
                  Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), content = content)
              } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(pad)) {
                  art(Modifier.fillMaxWidth(if (large) 0.85f else 0.7f).widthIn(max = artMax).align(Alignment.CenterHorizontally))
                  Spacer(Modifier.height(24.dp))
                  content()
              }
          }
          layout {
                Text("NOW PLAYING", style = MaterialTheme.typography.labelSmall, color = Fx.c.textSecondary)
                Spacer(Modifier.height(8.dp))
                Text(t.title, style = if (Fx.t.effects.largeArtwork) MaterialTheme.typography.displaySmall.copy(fontSize = MaterialTheme.typography.displaySmall.fontSize * 1.25f) else MaterialTheme.typography.displaySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(t.artist, style = MaterialTheme.typography.headlineSmall, color = accent, maxLines = 1)
                if (t.album.isNotBlank()) Text(t.album, style = MaterialTheme.typography.titleMedium, color = Fx.c.textSecondary, maxLines = 1)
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
                StreamStrip(app, ui)
                HiFiReadout(ui)
                Spacer(Modifier.height(16.dp))
                LyricsCard(lyrics, lyricPos, lyricsOnline, onEnableOnline = { app.player?.lyricsOnline = true; lyricsOnline = true; lyrics.generation++ }, onOpen = { lyricsOpen = true })
                app.player?.let { p -> CastSection(p, t, ui.positionMs) }
          }
        }
        val lx = lyrics.lyrics
        if (lyricsOpen && lx != null) LyricsFullView(lx, lyricPos, t.title, t.artist, onSeek = { app.player?.seek(it) }, onClose = { lyricsOpen = false }, textSize = 34f)
    }
}

@Composable
private fun Seek(app: DesktopApp, ui: PlayerUi) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    Column {
        Slider(drag ?: ui.positionMs.toFloat(), { drag = it }, valueRange = 0f..ui.durationMs.coerceAtLeast(1).toFloat(),
            onValueChangeFinished = { drag?.let { app.player?.seek(it.toLong()) }; drag = null },
            colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Fx.c.divider))
        Row(Modifier.fillMaxWidth()) {
            Text(formatMs(drag?.toLong() ?: ui.positionMs), style = MaterialTheme.typography.labelMedium, color = Fx.c.textSecondary, modifier = Modifier.weight(1f))
            Text(formatMs(ui.durationMs), style = MaterialTheme.typography.labelMedium, color = Fx.c.textSecondary)
        }
    }
}

@Composable
private fun Transport(app: DesktopApp, ui: PlayerUi, big: Boolean) {
    val p = app.player
    val accent = MaterialTheme.colorScheme.primary
    val size = if (big) 72.dp else 48.dp
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (big) 20.dp else 8.dp)) {
        IconButton(onClick = { p?.toggleShuffle() }) { Icon(FIcons.Shuffle, if (ui.shuffle) "Shuffle on" else "Shuffle off", tint = if (ui.shuffle) accent else Fx.c.textTertiary) }
        IconButton(onClick = { p?.previous() }, enabled = p != null) { Icon(FIcons.Prev, "Previous", tint = Fx.c.onSurface, modifier = Modifier.size(if (big) 34.dp else 26.dp)) }
        Box(Modifier.size(size).background(accent, CircleShape).clickable(enabled = p != null && ui.queue.isNotEmpty()) { app.toggleLocal() }, contentAlignment = Alignment.Center) {
            Icon(if (ui.state == PlayState.PLAYING) FIcons.Pause else FIcons.Play, "Play or pause", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(size * 0.5f))
        }
        IconButton(onClick = { p?.next() }, enabled = p != null) { Icon(FIcons.Next, "Next", tint = Fx.c.onSurface, modifier = Modifier.size(if (big) 34.dp else 26.dp)) }
        IconButton(onClick = { p?.setRepeat(RepeatMode.entries[(ui.repeat.ordinal + 1) % RepeatMode.entries.size]) }) {
            Icon(if (ui.repeat == RepeatMode.ONE) FIcons.RepeatOne else FIcons.Repeat, "Repeat", tint = if (ui.repeat == RepeatMode.OFF) Fx.c.textTertiary else accent)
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
        TextButton(onClick = { showQueue = !showQueue }) { Icon(FIcons.Queue, null, tint = Fx.c.textSecondary, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (showQueue) "Hide queue" else "Queue (${ui.queue.size})") }
        Box {
            TextButton(onClick = { sleep = true }) {
                Icon(FIcons.Timer, null, tint = if (ui.sleepAt != null || ui.sleepAtTrackEnd) accent else Fx.c.textSecondary, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                Text(ui.sleepAt?.let { "Sleep in ${((it - System.currentTimeMillis()) / 60_000).coerceAtLeast(0) + 1} min" } ?: if (ui.sleepAtTrackEnd) "Sleep after this track" else "Sleep timer")
            }
            DropdownMenu(sleep, { sleep = false }, containerColor = Fx.c.surfaceOverlay) {
                listOf(15, 30, 45, 60, 90).forEach { m -> DropdownMenuItem(text = { Text("$m minutes") }, onClick = { sleep = false; p.setSleepTimer(m) }) }
                DropdownMenuItem(text = { Text("End of this track") }, onClick = { sleep = false; p.setSleepTimer(null, endOfTrack = true) })
                if (ui.sleepAt != null || ui.sleepAtTrackEnd) DropdownMenuItem(text = { Text("Cancel timer") }, onClick = { sleep = false; p.setSleepTimer(null) })
            }
        }
    }
    if (showQueue) Column(Modifier.fillMaxWidth().fxCard(Fx.shape(12)).padding(vertical = 8.dp)) {
        Text("Drag ≡ to reorder · click to play", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary, modifier = Modifier.padding(horizontal = 12.dp))
        QueueList(ui.queue.mapIndexed { i, t -> QueueRow("${t.key}#$i", t.title, t.artist) }, ui.index,
            onJump = { p.jumpTo(it) }, onMove = { from, to -> p.moveInQueue(from, to) }, onRemove = { p.removeFromQueue(it) },
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp), rowPadding = 12.dp)
    }
}

/** Source format, output device, the bit-perfect verdict and the signal path. */
@Composable
private fun HiFiReadout(ui: PlayerUi) {
    var path by remember { mutableStateOf(false) }
    val out = ui.output
    val color = when { out == null -> Fx.c.textSecondary; out.showBitPerfectBadge -> Fx.c.success; out.problems.isNotEmpty() -> Fx.c.error; else -> Fx.c.warning }
    Column(Modifier.fillMaxWidth().fxCard(Fx.shape(16)).clickable { path = !path }.padding(20.dp)) {
        Row {
            Column(Modifier.weight(1f)) {
                Text("SOURCE", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
                Text(ui.current?.let { c -> if (c.codec == "DSD") c.format else "${c.codec} ${c.format}" } ?: "—", style = MaterialTheme.typography.titleLarge)
            }
            Column(Modifier.weight(1f)) {
                Text("OUTPUT", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
                Text(ui.deviceName ?: "No device", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                out?.output?.let { Text("${it.sourceBits}-bit in ${it.encoding.containerBits} · ${khz(it.sampleRate)} kHz", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill(ui.badge, ui.report?.let { reportColor(it) } ?: color, filled = ui.report?.assessment?.bitPerfect == com.fidelis.audio.api.pipeline.EvidenceState.VERIFIED || (ui.report == null && out?.showBitPerfectBadge == true))
            if (ui.current?.let { ui.md5[it.key] } == Md5Status.VERIFIED) Pill("MD5 ✓", Fx.c.success)
            if (ui.dsp.active) Pill("DSP", Fx.c.warning)
            if (UiSettings.advanced) ui.engine?.takeIf { it.underrunEvents > 0 }?.let { Pill("underruns ${it.underrunEvents}", Fx.c.warning) }
        }
        if (!UiSettings.advanced) ui.report?.assessment?.summary?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, modifier = Modifier.padding(top = 6.dp)) }
        if (UiSettings.advanced) out?.let { o -> (o.problems.ifEmpty { o.reasons.drop(1) }).take(3).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = if (o.problems.isNotEmpty()) Fx.c.error else Fx.c.textSecondary, modifier = Modifier.padding(top = 4.dp)) } }
        Text("Volume: set it on the DAC (exclusive mode applies none).", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary, modifier = Modifier.padding(top = 6.dp))
        if (path && UiSettings.advanced) {
            ui.report?.let { r ->
                Spacer(Modifier.height(12.dp)); Text("PIPELINE", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
                Text(r.assessment.summary, style = MaterialTheme.typography.bodyMedium, color = when (r.assessment.bitPerfect) { E.VERIFIED -> Fx.c.success; E.FAILED -> Fx.c.error; else -> Fx.c.warning })
                r.checks.forEach { c ->
                    Text("${when (c.state) { E.VERIFIED -> "✓"; E.FAILED -> "✗"; E.UNKNOWN -> "?"; else -> "~" }} ${c.scope.label} · ${c.state.label}: ${c.detail}",
                        style = MaterialTheme.typography.bodySmall, color = when (c.state) { E.VERIFIED -> Fx.c.success; E.FAILED -> Fx.c.error; else -> Fx.c.textSecondary })
                }
                r.assessment.notProven.forEach { Text("Not proven: $it", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary) }
            }
            Spacer(Modifier.height(12.dp)); Text("SIGNAL PATH", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary); SignalPathView(ui.signalPath)
        }
        else if (UiSettings.advanced) Text("Click for the signal path", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun PlayerBar(app: DesktopApp, ui: PlayerUi, cover: Cover?, onOpen: () -> Unit) {
    val t = ui.current
    Column(Modifier.fillMaxWidth().background(Fx.c.surface)) {
        LinearProgressIndicator(progress = { (ui.positionMs.toFloat() / ui.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(2.dp),
            color = MaterialTheme.colorScheme.primary, trackColor = Color.Transparent, drawStopIndicator = {})
        Row(Modifier.fillMaxWidth().padding(12.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(onClick = onOpen), verticalAlignment = Alignment.CenterVertically) {
                if (t != null) Artwork(t.key, t.album.ifBlank { t.title }, Fx.shape(8), Modifier.size(52.dp), open = t.open)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(t?.title ?: "Nothing playing", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(t?.let { "${it.artist} · ${it.album}" } ?: "", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Transport(app, ui, big = false)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                val out = ui.output
                Pill(ui.badge, ui.report?.let { reportColor(it) } ?: when { out == null -> Fx.c.textSecondary; out.showBitPerfectBadge -> Fx.c.success; out.problems.isNotEmpty() -> Fx.c.error; else -> Fx.c.warning },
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
                Button(onClick = { app.player?.shufflePlay(st.albums.flatMap { it.tracks }) }, enabled = st.albums.isNotEmpty(), shape = Fx.pill) {
                    Icon(FIcons.Shuffle, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Shuffle all")
                }
                Spacer(Modifier.width(8.dp))
                LibraryActions(app, st, ui)
            }
        }
        OutlinedTextField(filter, { filter = it }, Modifier.padding(horizontal = Fx.t.spacing.page.dp).widthIn(max = 420.dp).fillMaxWidth(), singleLine = true,
            placeholder = { Text("Filter albums and artists") }, leadingIcon = { Icon(Icons.Default.Search, null, tint = Fx.c.textSecondary) }, shape = Fx.shape(14))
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
        Row(Modifier.padding(horizontal = Fx.t.spacing.page.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Sort", color = Fx.c.textTertiary, style = MaterialTheme.typography.labelMedium)
            listOf("Artist", "Title", "Year", "Quality").forEach { o -> TextButton(onClick = { sort = o }) { Text(o, color = if (o == sort) MaterialTheme.colorScheme.primary else Fx.c.textSecondary) } }
        }
        if (shown.isEmpty()) Text(if (st.albums.isEmpty()) "No music yet: open a folder, start the hub, or find albums in Search." else "Nothing matches.", color = Fx.c.textSecondary, modifier = Modifier.padding(Fx.t.spacing.page.dp))
        LazyVerticalGrid(GridCells.Adaptive(180.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(Fx.t.spacing.page.dp, 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            items(shown, key = { it.key }) { a ->
                Column(Modifier.clickable { open = a.key }) {
                    val first = a.tracks.firstOrNull()
                    Artwork(first?.key, a.title, Fx.shape(12), Modifier.fillMaxWidth().aspectRatio(1f), open = first?.open)
                    Spacer(Modifier.height(8.dp))
                    Text(a.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(a.artist + (a.year?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
            OutlinedButton(onClick = { menu = true }, enabled = st.devices.isNotEmpty(), shape = Fx.pill) { Text(ui.deviceName ?: "Output device", maxLines = 1) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Fx.c.surfaceOverlay) {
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
        IconButton(onClick = onBack, Modifier.padding(12.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Fx.c.onSurface) }
        Row(Modifier.padding(horizontal = Fx.t.spacing.page.dp), verticalAlignment = Alignment.Bottom) {
            val first = album.tracks.firstOrNull()
            Artwork(first?.key, album.title, Fx.shape(16), Modifier.size(220.dp), open = first?.open)
            Spacer(Modifier.width(28.dp))
            Column {
                Text("ALBUM", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
                Text(album.title, style = MaterialTheme.typography.displaySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(album.artist, style = MaterialTheme.typography.titleLarge, color = accent)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    album.year?.let { Pill(it.toString()) }
                    first?.let { Pill(if (it.codec == "DSD") it.format else "${it.codec} ${it.format}", accent) }
                    Pill("${album.tracks.size} tracks")
                }
                Spacer(Modifier.height(14.dp))
                var confirm by remember { mutableStateOf(false) }
                var note by remember { mutableStateOf<String?>(null) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { app.playLocal(album.tracks, 0) }, shape = Fx.pill) { Icon(FIcons.Play, null, Modifier.size(20.dp)); Spacer(Modifier.width(6.dp)); Text("Play") }
                    OutlinedButton(onClick = { app.player?.shufflePlay(album.tracks) }, shape = Fx.pill) { Icon(FIcons.Shuffle, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Shuffle") }
                    TextButton(onClick = { app.player?.playNext(album.tracks) }) { Text("Play next") }
                    TextButton(onClick = { app.player?.addToQueue(album.tracks) }) { Text("Add to queue") }
                    var toPlaylist by remember { mutableStateOf(false) }
                    TextButton(onClick = { toPlaylist = true }) { Text("Add to playlist…") }
                    if (toPlaylist) AddToPlaylistDialog(app, album.tracks) { toPlaylist = false }
                    TextButton(onClick = { confirm = true }) { Icon(FIcons.Delete, null, tint = Fx.c.error, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Delete album", color = Fx.c.error) }
                }
                note?.let { Text(it, color = Fx.c.textSecondary, style = MaterialTheme.typography.bodySmall) }
                if (confirm) AlertDialog(onDismissRequest = { confirm = false }, containerColor = Fx.c.surfaceOverlay,
                    title = { Text("Delete “${album.title}”?") },
                    text = { Text("${album.tracks.size} files will be moved to the Recycle Bin.") },
                    confirmButton = { TextButton(onClick = { confirm = false; note = app.deleteTracks(album.tracks); onBack() }) { Text("Delete", color = Fx.c.error) } },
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
                        else Text(if (t.number > 0) t.number.toString() else "", color = Fx.c.textTertiary, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(t.title, Modifier.weight(1f), color = if (playing) accent else Fx.c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (ui.md5[t.key] == Md5Status.VERIFIED) { Pill("MD5 ✓", Fx.c.success); Spacer(Modifier.width(10.dp)) }
                    Text(t.format, Modifier.width(64.dp), style = MaterialTheme.typography.labelMedium, color = Fx.c.textTertiary)
                    Text(formatMs(t.durationMs), Modifier.width(56.dp), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = Fx.c.textTertiary) }
                        DropdownMenu(menu, { menu = false }, containerColor = Fx.c.surfaceOverlay) {
                            DropdownMenuItem(text = { Text("Play next") }, onClick = { menu = false; app.player?.playNext(listOf(t)) })
                            DropdownMenuItem(text = { Text("Add to queue") }, onClick = { menu = false; app.player?.addToQueue(listOf(t)) })
                            DropdownMenuItem(text = { Text("Add to playlist…") }, onClick = { menu = false; addOne = t })
                            DropdownMenuItem(text = { Text("Delete file", color = Fx.c.error) }, onClick = { menu = false; app.deleteTracks(listOf(t)) })
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun reportColor(r: com.fidelis.audio.api.pipeline.PlaybackReport) = when (r.assessment.bitPerfect) {
    com.fidelis.audio.api.pipeline.EvidenceState.VERIFIED -> Fx.c.success
    com.fidelis.audio.api.pipeline.EvidenceState.FAILED -> Fx.c.error
    else -> Fx.c.warning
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
        Text("Casting to ${s.renderer}: ${s.status}", color = if (s.status.contains("delivered") && !s.status.contains("%")) Fx.c.success else Fx.c.warning)
        Text("${s.transport.lowercase().replace('_', ' ')} · ${formatMs(s.positionMs)}" + (if (!s.connected) " · reconnecting" else ""), color = Fx.c.textSecondary, style = MaterialTheme.typography.bodySmall)
        Text(s.note, color = Fx.c.textTertiary, style = MaterialTheme.typography.labelSmall)
        if (s.count > 1) Text("Track ${s.index + 1} of ${s.count}: ${s.title}", color = Fx.c.textSecondary, style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { p.cast.previous() } } }) { Text("Previous") }
            TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { if (s.transport == "PLAYING") p.cast.pause() else p.cast.play() } } }) { Text(if (s.transport == "PLAYING") "Pause" else "Play") }
            TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { p.cast.next() } } }, enabled = s.index + 1 < s.count) { Text("Next") }
            TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { p.cast.stop() } }) { Text("Stop casting") }
        }
        s.volume?.let { v ->
            var vol by remember(v) { mutableStateOf(v.toFloat()) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Streamer volume ${vol.toInt()}", color = Fx.c.textSecondary, style = MaterialTheme.typography.bodySmall)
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
        if (list.isEmpty()) Text("No DLNA/UPnP renderers found on this network.", color = Fx.c.textSecondary, style = MaterialTheme.typography.bodySmall)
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
    note?.let { Text(it, color = Fx.c.warning, style = MaterialTheme.typography.bodySmall) }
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
    Row(Modifier.fillMaxWidth().background(Fx.c.surfaceRaised).padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        if (st is com.fidelis.desktop.DesktopUpdate.Available) TextButton(onClick = { app.updates.install() }) { Text("Install and restart") }
        if (st is com.fidelis.desktop.DesktopUpdate.Available || st is com.fidelis.desktop.DesktopUpdate.Failed) TextButton(onClick = { app.updates.dismiss() }) { Text("Later", color = Fx.c.textSecondary) }
    }
}
