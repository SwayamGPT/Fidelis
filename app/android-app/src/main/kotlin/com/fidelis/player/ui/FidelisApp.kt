package com.fidelis.player.ui

import androidx.compose.material.icons.automirrored.filled.ArrowBack

import com.fidelis.player.ui.theme.ThemeState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.draw.blur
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
import com.fidelis.player.ui.theme.fxBackground
import com.fidelis.player.ui.theme.fxCard
import com.fidelis.playback.PlayState
import kotlinx.coroutines.delay

enum class Dest(val label: String, val short: String = label) { NOW("Now Playing", "Playing"), LIBRARY("Library"), SEARCH("Search"), DOWNLOADS("Downloads") }
enum class Overlay { SOUND, HUB, SPOTIFY, SOURCES, SETTINGS, DJ }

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
    // Album accent: extracted once per track (cached by track id), off the main thread.
    LaunchedEffect(current?.id, art) {
        val id = current?.id; val img = art
        ThemeState.albumAccent = if (id == null || img == null) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { ArtCache.accentFor(id, img) }
    }

    BackHandler(enabled = overlay != null) { overlay = null }
    BackHandler(enabled = overlay == null && dest != Dest.NOW) { dest = Dest.NOW }

    FidelisTheme {
        // Status and navigation bar icons follow the theme's brightness.
        val view = androidx.compose.ui.platform.LocalView.current
        val dark = Fx.t.dark
        androidx.compose.runtime.SideEffect {
            (view.context as? android.app.Activity)?.window?.let { w ->
                androidx.core.view.WindowCompat.getInsetsController(w, view).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark }
            }
        }
        val fx = Fx.t
        BoxWithConstraints(Modifier.fillMaxSize().fxBackground()) {
            val size = SizeClass.of(maxWidth)
            // Glass: the playing cover, small and blurred (cached per track), behind every screen.
            if (fx.effects.blurArtwork && !ThemeState.lowRam && current != null) {
                val backdrop by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, current.id, art) {
                    value = art?.let { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { BackdropCache.get(current.id, it) } }
                }
                backdrop?.let { androidx.compose.foundation.Image(it, null, Modifier.fillMaxSize().blur(40.dp),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop, alpha = fx.effects.artworkAlpha) }
            }
            Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
                Row(Modifier.fillMaxSize().safeDrawingPadding()) {
                    if (size != SizeClass.COMPACT) SideRail(dest, acq.activeDownloads) { overlay = null; dest = it }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Box(Modifier.weight(1f)) {
                            val o = overlay
                            when {
                                o == Overlay.SOUND && service != null -> SoundScreen(service, ui) { overlay = null }
                                o == Overlay.SPOTIFY && service != null -> SpotifyScreen(service.spotify) { overlay = null }
                                o == Overlay.HUB && service != null -> HubScreen(service.hub, { overlay = null }) { items, i -> service.playQueue(items, i) }
                                o == Overlay.SETTINGS && service != null -> SettingsScreen(service) { overlay = null }
                                o == Overlay.DJ && service != null -> DjScreen(service, ui) { overlay = null }
                                o == Overlay.SOURCES && service != null -> NetSourcesScreen(service.sources, { overlay = null }) { items, i -> service.playQueue(items, i) }
                                else -> when (dest) {
                                    Dest.NOW -> NowPlayingScreen(service, ui, art, onOverlay = { overlay = it }, onRescan = onRescan, onBrowse = { dest = Dest.LIBRARY }, onSearch = { dest = Dest.SEARCH }, size = size)
                                    Dest.LIBRARY -> LibraryScreen(library, permissionDenied, onRescan, ui.queue.getOrNull(ui.index)?.id, LibraryActions(
                                        play = { list, i -> service?.let { svc -> svc.playQueue(list.map { it.toQueueItem(svc) }, i) } },
                                        shuffle = { list -> service?.let { svc -> svc.shufflePlay(list.map { it.toQueueItem(svc) }) } },
                                        playNext = { list -> service?.let { svc -> svc.playNext(list.map { it.toQueueItem(svc) }) } },
                                        addToQueue = { list -> service?.let { svc -> svc.addToQueue(list.map { it.toQueueItem(svc) }) } },
                                        delete = { list -> onDelete(list.map { it.path }) },
                                        collections = service?.collections,
                                    ))
                                    Dest.SEARCH -> SearchScreen(acq) { items -> service?.playQueue(items, 0) }
                                    Dest.DOWNLOADS -> DownloadsScreen(acq, service?.advanced?.collectAsState()?.value ?: false) { items -> service?.playQueue(items, 0) }
                                }
                            }
                            acq.message?.let { Banner(it) }
                        }
                        UpdateBanner()
                        ExitNotice()
                        if (overlay == null && dest != Dest.NOW && service != null && current != null) MiniPlayer(ui, service) { dest = Dest.NOW }
                        if (size == SizeClass.COMPACT) BottomBar(dest, acq.activeDownloads) { overlay = null; dest = it }
                    }
                }
            }
        }
        acq.question?.let { q ->
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Use mobile data?") },
                text = { Text("${q.hit.album} is ${mb(q.bytes)}. You're on mobile data. Fidelis can download it now, or queue it and start when you're back on Wi-Fi.") },
                confirmButton = { Button(onClick = { AcquireController.answer(true) }) { Text("Download on mobile data") } },
                dismissButton = { TextButton(onClick = { AcquireController.answer(false) }) { Text("Wait for Wi-Fi") } },
                containerColor = Fx.c.surfaceOverlay,
            )
        }
    }
}

@Composable
private fun Banner(text: String) {
    LaunchedEffect(text) { delay(3500); AcquireController.dismissMessage() }
    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
        Text(text, color = Fx.c.onSurface, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.fxCard(Fx.shape(12), overlay = true).clickable { AcquireController.dismissMessage() }.padding(16.dp, 12.dp))
    }
}

/** Phone width classes: compact < 600 dp (bottom bar), medium 600–840 dp and expanded > 840 dp (side rail, wider layouts). */
enum class SizeClass {
    COMPACT, MEDIUM, EXPANDED;
    companion object { fun of(w: androidx.compose.ui.unit.Dp) = when { w < 600.dp -> COMPACT; w < 840.dp -> MEDIUM; else -> EXPANDED } }
}

private fun Dest.icon(): ImageVector = when (this) { Dest.NOW -> FIcons.NowPlaying; Dest.LIBRARY -> FIcons.Library; Dest.SEARCH -> Icons.Default.Search; Dest.DOWNLOADS -> FIcons.Download }

@Composable
private fun DestIcon(d: Dest, active: Int) {
    Box {
        Icon(d.icon(), d.label)
        if (d == Dest.DOWNLOADS && active > 0) Text("$active", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.TopEnd).padding(start = 14.dp).background(MaterialTheme.colorScheme.primary, Fx.pill).padding(horizontal = 4.dp))
    }
}

/** Bottom navigation: a floating card in styles that float it, otherwise a bar in the theme's colours. */
@Composable
private fun BottomBar(dest: Dest, active: Int, onSelect: (Dest) -> Unit) {
    val t = Fx.t
    val floating = t.effects.floatingNavigation
    val shape = if (floating) Fx.shape(24) else androidx.compose.ui.graphics.RectangleShape
    val container = when { floating -> Color.Transparent; t.effects.translucent -> Fx.c.surface; else -> Fx.c.background }
    var m: Modifier = Modifier.fillMaxWidth()
    if (floating) m = m.padding(horizontal = 12.dp, vertical = 6.dp).fxCard(shape, high = true)
    else if (t.border.width > 0f) m = m.drawBehind { drawLine(Color(t.border.color), androidx.compose.ui.geometry.Offset(0f, 0f), androidx.compose.ui.geometry.Offset(size.width, 0f), t.border.width.dp.toPx()) }
    NavigationBar(m, containerColor = container, tonalElevation = 0.dp, windowInsets = androidx.compose.foundation.layout.WindowInsets(0)) {
        Dest.entries.forEach { d ->
            NavigationBarItem(
                selected = dest == d, onClick = { onSelect(d) },
                icon = { DestIcon(d, active) },
                // Short labels that fit four items in the floating bar too (full name for accessibility).
                label = { Text(d.short, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary, selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer, unselectedIconColor = Fx.c.textSecondary, unselectedTextColor = Fx.c.textSecondary,
                ),
            )
        }
    }
}

/** Side rail on wide screens (tablets, foldables, landscape). */
@Composable
private fun SideRail(dest: Dest, active: Int, onSelect: (Dest) -> Unit) {
    androidx.compose.material3.NavigationRail(containerColor = if (Fx.t.effects.translucent) Fx.c.surface else Fx.c.background,
        windowInsets = androidx.compose.foundation.layout.WindowInsets(0)) {
        Spacer(Modifier.height(12.dp))
        Dest.entries.forEach { d ->
            androidx.compose.material3.NavigationRailItem(selected = dest == d, onClick = { onSelect(d) }, icon = { DestIcon(d, active) },
                label = { Text(d.label, style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                colors = androidx.compose.material3.NavigationRailItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary, selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer, unselectedIconColor = Fx.c.textSecondary, unselectedTextColor = Fx.c.textSecondary))
        }
    }
}

@Composable
private fun MiniPlayer(ui: PlayerUiState, svc: PlayerService, onOpen: () -> Unit) {
    val item = ui.queue.getOrNull(ui.index) ?: return
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).fxCard(Fx.shape(16), high = true).clip(Fx.shape(16)).clickable(onClick = onOpen)) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Artwork(item.id, item.album.ifBlank { item.title }, Fx.shape(10), Modifier.size(46.dp), open = item.open)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(item.artist, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = svc::toggle) { Icon(if (ui.state == PlayState.PLAYING) FIcons.Pause else FIcons.Play, "Play or pause", tint = Fx.c.onSurface) }
            IconButton(onClick = svc::next) { Icon(FIcons.Next, "Next", tint = Fx.c.textSecondary) }
        }
        LinearProgressIndicator(progress = { (ui.positionMs.toFloat() / ui.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(3.dp), color = MaterialTheme.colorScheme.primary, trackColor = Color.Transparent, drawStopIndicator = {})
    }
}

/** A title with an optional trailing action, shared by the top-level screens. */
@Composable
fun ScreenTitle(title: String, subtitle: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(Fx.t.spacing.page.dp, 16.dp, 8.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (Fx.t.elevation == com.fidelis.design.Elevation.HARD) title.uppercase() else title, style = MaterialTheme.typography.headlineMedium)
            // Brutalist: a hard accent bar offset under the heading.
            if (Fx.t.elevation == com.fidelis.design.Elevation.HARD) Box(Modifier.padding(start = 24.dp, top = 2.dp).width(72.dp).height(6.dp).background(MaterialTheme.colorScheme.primary))
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
        }
        trailing()
    }
}

@Composable
fun EmptyState(title: String, body: String, action: String? = null, onAction: () -> Unit = {}) {
    Column(Modifier.fillMaxSize().padding(36.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(FIcons.Disc, null, tint = Fx.c.textTertiary, modifier = Modifier.size(56.dp))
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(6.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = Fx.c.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (action != null) { Spacer(Modifier.height(20.dp)); Button(onClick = onAction) { Text(action) } }
    }
}

@Composable
fun Pill(text: String, color: Color = Fx.c.textSecondary, filled: Boolean = false) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = if (filled) MaterialTheme.colorScheme.onPrimary else color, maxLines = 1,
        modifier = Modifier.background(if (filled) color else color.copy(alpha = 0.14f), Fx.pill).padding(horizontal = 8.dp, vertical = 3.dp))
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
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().background(Fx.c.surfaceRaised).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        action?.let { a -> TextButton(onClick = a) { Text(actionLabel) } }
        if (st is com.fidelis.player.update.UpdateState.Available || st is com.fidelis.player.update.UpdateState.Failed)
            TextButton(onClick = { com.fidelis.player.update.AppUpdater.dismiss() }) { Text("Later", color = Fx.c.textSecondary) }
    }
}

/** Why Fidelis was closed last time, when it was not by you (from Android's record). */
@Composable
private fun ExitNotice() {
    val n = com.fidelis.player.service.ExitReport.notice ?: return
    val ctx = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().background(Fx.c.warning.copy(alpha = 0.14f)).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(n, style = MaterialTheme.typography.bodySmall, color = Fx.c.onSurface, modifier = Modifier.weight(1f))
        if (com.fidelis.player.service.ExitReport.suggestBatteryExemption) TextButton(onClick = { BatteryExemption.request(ctx) }) { Text("Allow") }
        TextButton(onClick = { com.fidelis.player.service.ExitReport.notice = null }) { Text("OK", color = Fx.c.textSecondary) }
    }
}

/** Asks Android to let Fidelis run without battery restrictions (playback is then not stopped by the battery manager). */
object BatteryExemption {
    fun exempt(ctx: android.content.Context) = ctx.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
    @android.annotation.SuppressLint("BatteryLife")
    fun request(ctx: android.content.Context) {
        runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:${ctx.packageName}")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

/** Header for pages opened over the main tabs: a back arrow, the title (and a subtitle), actions on the right. */
@Composable
fun PageHeader(title: String, onBack: () -> Unit, subtitle: String? = null, actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {}) {
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Fx.c.onSurface) }
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        actions()
    }
}
