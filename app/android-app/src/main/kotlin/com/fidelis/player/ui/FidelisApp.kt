package com.fidelis.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.player.acquire.AcquireController
import com.fidelis.player.library.LibrarySnapshot
import com.fidelis.player.library.toQueueItem
import com.fidelis.player.service.PlayerService
import com.fidelis.player.service.PlayerUiState
import com.fidelis.player.ui.theme.FidelisTheme
import com.fidelis.player.ui.theme.Fx
import com.fidelis.playback.PlayState
import kotlinx.coroutines.delay

enum class Dest(val label: String) { NOW("Now Playing"), LIBRARY("Library"), SEARCH("Search"), DOWNLOADS("Downloads") }
enum class Overlay { SOUND, HUB, SPOTIFY, SOURCES, SETTINGS }

/**
 * The app shell: Now Playing first, a bottom bar (Now Playing, Library, Search, Downloads), a
 * mini-player above it everywhere else, and the accent taken from the playing album's cover.
 */
@Composable
fun FidelisApp(service: PlayerService?, library: LibrarySnapshot?, permissionDenied: Boolean, onRescan: () -> Unit, startDest: Dest = Dest.NOW,
               onDelete: (List<String>) -> Unit = {}) {
    val ui by (service?.ui ?: remember { kotlinx.coroutines.flow.MutableStateFlow(PlayerUiState()) }).collectAsState()
    val acq by AcquireController.ui.collectAsState()
    var dest by rememberSaveable { mutableStateOf(startDest) }
    var overlay by remember { mutableStateOf<Overlay?>(null) }
    LaunchedEffect(startDest) { dest = startDest }

    val current = ui.queue.getOrNull(ui.index)
    val art by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, current?.id) {
        value = current?.let { ArtCache.load(it.id, open = it.open) }
    }
    val accent = remember(art) { if (art == null) Fx.DefaultAccent else ArtCache.accentOf(art) }

    BackHandler(enabled = overlay != null) { overlay = null }
    BackHandler(enabled = overlay == null && dest != Dest.NOW) { dest = Dest.NOW }

    FidelisTheme(accent) {
        Surface(Modifier.fillMaxSize(), color = Fx.Bg) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Box(Modifier.weight(1f)) {
                    val o = overlay
                    when {
                        o == Overlay.SOUND && service != null -> SoundScreen(service, ui) { overlay = null }
                        o == Overlay.SPOTIFY && service != null -> SpotifyScreen(service.spotify) { overlay = null }
                        o == Overlay.HUB && service != null -> HubScreen(service.hub, { overlay = null }) { items, i -> service.playQueue(items, i) }
                        o == Overlay.SETTINGS && service != null -> SettingsScreen(service) { overlay = null }
                        o == Overlay.SOURCES && service != null -> NetSourcesScreen(service.sources, { overlay = null }) { items, i -> service.playQueue(items, i) }
                        else -> when (dest) {
                            Dest.NOW -> NowPlayingScreen(service, ui, art, onOverlay = { overlay = it }, onRescan = onRescan, onBrowse = { dest = Dest.LIBRARY }, onSearch = { dest = Dest.SEARCH })
                            Dest.LIBRARY -> LibraryScreen(library, permissionDenied, onRescan, ui.queue.getOrNull(ui.index)?.id, LibraryActions(
                                play = { list, i -> service?.let { svc -> svc.playQueue(list.map { it.toQueueItem(svc) }, i) } },
                                shuffle = { list -> service?.let { svc -> svc.shufflePlay(list.map { it.toQueueItem(svc) }) } },
                                playNext = { list -> service?.let { svc -> svc.playNext(list.map { it.toQueueItem(svc) }) } },
                                addToQueue = { list -> service?.let { svc -> svc.addToQueue(list.map { it.toQueueItem(svc) }) } },
                                delete = { list -> onDelete(list.map { it.path }) },
                                collections = service?.collections,
                            ))
                            Dest.SEARCH -> SearchScreen(acq)
                            Dest.DOWNLOADS -> DownloadsScreen(acq, service?.advanced?.collectAsState()?.value ?: false)
                        }
                    }
                    acq.message?.let { Banner(it) }
                    UpdateBanner()
                }
                if (overlay == null && dest != Dest.NOW && service != null && current != null) MiniPlayer(ui, service, art) { dest = Dest.NOW }
                BottomBar(dest, acq.activeDownloads) { overlay = null; dest = it }
            }
        }
        acq.question?.let { q ->
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Use mobile data?") },
                text = { Text("${q.hit.album} is ${mb(q.bytes)}. You're on mobile data. Fidelis can download it now, or queue it and start when you're back on Wi-Fi.") },
                confirmButton = { Button(onClick = { AcquireController.answer(true) }) { Text("Download on mobile data") } },
                dismissButton = { TextButton(onClick = { AcquireController.answer(false) }) { Text("Wait for Wi-Fi") } },
                containerColor = Fx.Surface,
            )
        }
    }
}

@Composable
private fun Banner(text: String) {
    LaunchedEffect(text) { delay(3500); AcquireController.dismissMessage() }
    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
        Text(text, color = Fx.Text, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.background(Fx.SurfaceHigh, RoundedCornerShape(12.dp)).clickable { AcquireController.dismissMessage() }.padding(16.dp, 12.dp))
    }
}

@Composable
private fun BottomBar(dest: Dest, active: Int, onSelect: (Dest) -> Unit) {
    NavigationBar(containerColor = Fx.Bg, tonalElevation = 0.dp) {
        Dest.entries.forEach { d ->
            val icon: ImageVector = when (d) { Dest.NOW -> FIcons.NowPlaying; Dest.LIBRARY -> FIcons.Library; Dest.SEARCH -> Icons.Default.Search; Dest.DOWNLOADS -> FIcons.Download }
            NavigationBarItem(
                selected = dest == d, onClick = { onSelect(d) },
                icon = {
                    Box {
                        Icon(icon, d.label)
                        if (d == Dest.DOWNLOADS && active > 0) Text("$active", color = Fx.Bg, style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.align(Alignment.TopEnd).padding(start = 14.dp).background(MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)).padding(horizontal = 4.dp))
                    }
                },
                label = { Text(d.label, style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary, selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f), unselectedIconColor = Fx.TextDim, unselectedTextColor = Fx.TextDim,
                ),
            )
        }
    }
}

@Composable
private fun MiniPlayer(ui: PlayerUiState, svc: PlayerService, art: androidx.compose.ui.graphics.ImageBitmap?, onOpen: () -> Unit) {
    val item = ui.queue.getOrNull(ui.index) ?: return
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp).background(Fx.SurfaceHigh, RoundedCornerShape(14.dp)).clickable(onClick = onOpen)) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Artwork(item.id, item.album.ifBlank { item.title }, RoundedCornerShape(8.dp), Modifier.size(44.dp), open = item.open)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(item.artist, style = MaterialTheme.typography.bodySmall, color = Fx.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = svc::toggle) { Icon(if (ui.state == PlayState.PLAYING) FIcons.Pause else FIcons.Play, "Play or pause", tint = Fx.Text) }
            IconButton(onClick = svc::next) { Icon(FIcons.Next, "Next", tint = Fx.TextDim) }
        }
        LinearProgressIndicator(progress = { (ui.positionMs.toFloat() / ui.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(2.dp).padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.primary, trackColor = Color.Transparent, drawStopIndicator = {})
        Spacer(Modifier.height(2.dp))
    }
    Spacer(Modifier.height(6.dp))
}

/** A title with an optional trailing action, shared by the top-level screens. */
@Composable
fun ScreenTitle(title: String, subtitle: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(20.dp, 16.dp, 8.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.TextDim) }
        }
        trailing()
    }
}

@Composable
fun EmptyState(title: String, body: String, action: String? = null, onAction: () -> Unit = {}) {
    Column(Modifier.fillMaxSize().padding(36.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(FIcons.Disc, null, tint = Fx.TextFaint, modifier = Modifier.size(56.dp))
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(6.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = Fx.TextDim, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (action != null) { Spacer(Modifier.height(20.dp)); Button(onClick = onAction) { Text(action) } }
    }
}

@Composable
fun Pill(text: String, color: Color = Fx.TextDim, filled: Boolean = false) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = if (filled) Fx.Bg else color, maxLines = 1,
        modifier = Modifier.background(if (filled) color else color.copy(alpha = 0.14f), RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 3.dp))
}

fun mb(bytes: Long): String = if (bytes >= 1_000_000_000) "%.2f GB".format(bytes / 1e9) else "%.0f MB".format(bytes / 1e6)
fun fmtTime(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }
fun khz(rate: Int): String = "%.1f".format(rate / 1000.0).removeSuffix(".0")

/** "Fidelis X is available" with Update / Later; progress while downloading; errors. */
@Composable
private fun UpdateBanner() {
    val st by com.fidelis.player.update.AppUpdater.state.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val text: String; var action: (() -> Unit)? = null; var actionLabel = ""
    when (val s = st) {
        is com.fidelis.player.update.UpdateState.Available -> { text = "Fidelis ${s.release.version} is available"; action = { com.fidelis.player.update.AppUpdater.install(ctx) }; actionLabel = "Update" }
        is com.fidelis.player.update.UpdateState.Downloading -> text = "Downloading Fidelis ${s.release.version}… ${s.percent}%"
        is com.fidelis.player.update.UpdateState.Installing -> text = "Installing Fidelis ${s.release.version}: confirm in the Android dialog"
        is com.fidelis.player.update.UpdateState.Failed -> text = s.message
        else -> return
    }
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().background(Fx.SurfaceHigh).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        action?.let { a -> TextButton(onClick = a) { Text(actionLabel) } }
        if (st is com.fidelis.player.update.UpdateState.Available || st is com.fidelis.player.update.UpdateState.Failed)
            TextButton(onClick = { com.fidelis.player.update.AppUpdater.dismiss() }) { Text("Later", color = Fx.TextDim) }
    }
}
