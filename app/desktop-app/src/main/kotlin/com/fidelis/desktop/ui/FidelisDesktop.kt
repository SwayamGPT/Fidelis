package com.fidelis.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.codec.flac.Md5Status
import com.fidelis.desktop.AppState
import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.library.DesktopAlbum
import com.fidelis.desktop.player.PlayerUi
import com.fidelis.playback.PlayState
import com.fidelis.playback.RepeatMode
import com.fidelis.spotify.Session
import com.fidelis.spotify.StreamingState
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import javax.swing.JFileChooser

private val Good = Color(0xFF4CAF50)
private val Warn = Color(0xFFFFB300)

fun formatMs(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

@Composable
fun FidelisDesktop(app: DesktopApp) {
    val st by app.state.collectAsState()
    val ui by (app.player?.ui ?: remember { MutableStateFlow(PlayerUi()) }).collectAsState()
    var selected by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf(0) }
    val sp by app.spotify.ui.collectAsState()
    val spState by (app.spotify.provider?.state ?: remember { MutableStateFlow(StreamingState()) }).collectAsState()
    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                TopBar(app, st, ui)
                (st.engineError ?: ui.error ?: st.message ?: if (tab == 1) sp.message ?: spState.error else null)?.let { Banner(it) }
                TabRow(selectedTabIndex = tab) {
                    Tab(tab == 0, onClick = { tab = 0 }, text = { Text("Library") })
                    Tab(tab == 1, onClick = { tab = 1 }, text = { Text("Spotify") })
                    Tab(tab == 2, onClick = { tab = 2 }, text = { Text("Sound") })
                    Tab(tab == 3, onClick = { tab = 3 }, text = { Text("Acquire") })
                }
                if (tab == 0) Row(Modifier.weight(1f).fillMaxWidth()) {
                    AlbumList(st.albums, selected, Modifier.width(360.dp).fillMaxHeight()) { selected = it }
                    val album = st.albums.firstOrNull { it.key == selected } ?: st.albums.firstOrNull()
                    TrackList(album, ui, Modifier.weight(1f).fillMaxHeight()) { i -> album?.let { app.playLocal(it.tracks, i) } }
                } else if (tab == 1) SpotifyPane(app, sp, Modifier.weight(1f).fillMaxWidth())
                else if (tab == 2) DspPane(app, ui, Modifier.weight(1f).fillMaxWidth())
                else AcquirePane(app, st, Modifier.weight(1f).fillMaxWidth())
                HorizontalDivider()
                // Spotify gets its own surface with attribution; it never shares the local Now Playing.
                if (st.session == Session.SPOTIFY && spState.item != null) SpotifyNowPlaying(app, spState) else NowPlaying(app, ui)
            }
        }
    }
}

@Composable
private fun TopBar(app: DesktopApp, st: AppState, ui: PlayerUi) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Fidelis", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(st.source + if (st.loading) " (loading…)" else "", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text(st.hub, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { app.useHub() }) { Text("Hub library") }
        TextButton(onClick = {
            val fc = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; dialogTitle = "Music folder" }
            if (fc.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) app.openFolder(fc.selectedFile ?: File("."))
        }) { Text("Open folder…") }
        Box {
            OutlinedButton(onClick = { menu = true }, enabled = st.devices.isNotEmpty()) { Text(ui.deviceName ?: "Output device", maxLines = 1) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                st.devices.forEach { d ->
                    DropdownMenuItem(text = { Text(d.name + if (d.isDefault) "  (default)" else "") }, onClick = { menu = false; app.selectDevice(d) })
                }
            }
        }
    }
}

@Composable
private fun Banner(text: String) {
    Text(text, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(8.dp), color = MaterialTheme.colorScheme.onErrorContainer)
}

@Composable
private fun AlbumList(albums: List<DesktopAlbum>, selected: String?, modifier: Modifier, onSelect: (String) -> Unit) {
    LazyColumn(modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        itemsIndexed(albums, key = { _, a -> a.key }) { _, a ->
            val sel = a.key == selected
            Column(Modifier.fillMaxWidth().clickable { onSelect(a.key) }
                .background(if (sel) MaterialTheme.colorScheme.primaryContainer else Color.Transparent).padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(a.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(a.artist + (a.year?.let { " · $it" } ?: "") + " · ${a.tracks.size} tracks", style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
        }
    }
}

@Composable
private fun TrackList(album: DesktopAlbum?, ui: PlayerUi, modifier: Modifier, onPlay: (Int) -> Unit) {
    if (album == null) { Box(modifier, contentAlignment = Alignment.Center) { Text("No music yet") }; return }
    Column(modifier.padding(16.dp)) {
        Text(album.title, style = MaterialTheme.typography.headlineSmall)
        Text(album.artist + (album.year?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.padding(4.dp))
        LazyColumn {
            itemsIndexed(album.tracks, key = { _, t -> t.key }) { i, t ->
                val playing = ui.current?.key == t.key
                Row(Modifier.fillMaxWidth().clickable { onPlay(i) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (t.number > 0) t.number.toString() else "", Modifier.width(36.dp), style = MaterialTheme.typography.bodySmall)
                    Text(t.title, Modifier.weight(1f), color = if (playing) MaterialTheme.colorScheme.primary else Color.Unspecified, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (ui.md5[t.key] == Md5Status.VERIFIED) Text("MD5 ✓", Modifier.padding(horizontal = 8.dp), color = Good, style = MaterialTheme.typography.labelSmall)
                    Text(t.format, Modifier.width(64.dp), style = MaterialTheme.typography.labelSmall)
                    Text(formatMs(t.durationMs), Modifier.width(56.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun NowPlaying(app: DesktopApp, ui: PlayerUi) {
    val p = app.player
    var drag by remember { mutableStateOf<Float?>(null) }
    var path by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(ui.current?.title ?: "Nothing playing", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(ui.current?.let { "${it.artist} · ${it.album}" } ?: "", style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
            OutlinedButton(onClick = { p?.previous() }, enabled = p != null) { Text("⏮") }
            Button(onClick = { app.toggleLocal() }, enabled = p != null && ui.queue.isNotEmpty()) { Text(if (ui.state == PlayState.PLAYING) "Pause" else "Play") }
            OutlinedButton(onClick = { p?.next() }, enabled = p != null) { Text("⏭") }
            TextButton(onClick = { p?.setRepeat(RepeatMode.entries[(ui.repeat.ordinal + 1) % RepeatMode.entries.size]) }) {
                Text("Repeat: " + ui.repeat.name.lowercase())
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(formatMs(drag?.toLong() ?: ui.positionMs), style = MaterialTheme.typography.bodySmall)
            Slider(
                value = drag ?: ui.positionMs.toFloat(),
                onValueChange = { drag = it },
                onValueChangeFinished = { drag?.let { p?.seek(it.toLong()) }; drag = null },
                valueRange = 0f..(ui.durationMs.coerceAtLeast(1)).toFloat(),
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            Text(formatMs(ui.durationMs), style = MaterialTheme.typography.bodySmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { OutputLine(ui) }
            TextButton(onClick = { path = !path }) { Text(if (path) "Hide signal path" else "Signal path") }
        }
        if (path) SignalPathView(ui.signalPath)
    }
}

@Composable
private fun OutputLine(ui: PlayerUi) {
    val out = ui.output
    val color = when {
        out == null -> Color.Gray
        out.showBitPerfectBadge -> Good
        out.problems.isNotEmpty() -> MaterialTheme.colorScheme.error
        else -> Warn
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(ui.badge, color = color, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
        out?.let { o ->
            val src = o.source?.let { "${it.sourceBits}-bit/${it.sampleRate} Hz" } ?: ""
            val dst = o.output?.let { "${it.sourceBits}/${it.encoding.containerBits}-bit" } ?: ""
            Text("$src → $dst · ${o.level.name.lowercase().replace('_', ' ')}", style = MaterialTheme.typography.bodySmall)
            Text((o.problems.ifEmpty { o.reasons.drop(1) }).joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        ui.engine?.takeIf { it.underrunEvents > 0 }?.let { Text("underruns: ${it.underrunEvents}", color = Warn, style = MaterialTheme.typography.bodySmall) }
        Text("Volume: set it on the DAC (exclusive mode applies none)", style = MaterialTheme.typography.labelSmall, color = Color.Gray)
    }
}
