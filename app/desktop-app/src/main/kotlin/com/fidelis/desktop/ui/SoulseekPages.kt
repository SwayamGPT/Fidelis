package com.fidelis.desktop.ui

import androidx.compose.foundation.border

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.acquisition.AlbumHit
import com.fidelis.acquisition.States
import com.fidelis.desktop.AppState
import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.acquire.AcquireState
import com.fidelis.hub.api.DownloadDto

// ---- Search --------------------------------------------------------------------------------------

@Composable
fun SearchPage(app: DesktopApp, acq: AcquireState) {
    if (acq.username == null || (!acq.connected && acq.loginError != null)) { SignIn(app, acq); return }
    var query by remember { mutableStateOf(acq.search?.query ?: "") }
    var losslessOnly by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf<AlbumHit?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    Column(Modifier.fillMaxSize()) {
        PageTitle("Search", "Soulseek · ${if (acq.connected) "signed in as ${acq.username}" else acq.status} · imports into ${acq.musicDir}")
        Row(Modifier.padding(horizontal = Fx.t.spacing.page.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(query, { query = it }, Modifier.widthIn(max = 560.dp).weight(1f), singleLine = true, enabled = acq.connected,
                placeholder = { Text("Artist, album or track") }, leadingIcon = { Icon(Icons.Default.Search, null, tint = Fx.c.textSecondary) }, shape = Fx.shape(14),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { app.acquire.search(query) }))
            Button(onClick = { app.acquire.search(query) }, enabled = acq.connected && com.fidelis.acquisition.SearchText.searchable(query), shape = Fx.pill) { Text("Search") }
            FilterChip(losslessOnly, { losslessOnly = !losslessOnly }, { Text("Lossless only") }, shape = Fx.pill, border = null,
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Fx.c.background, containerColor = Fx.c.surface, labelColor = Fx.c.textSecondary))
        }
        val s = acq.search
        Spacer(Modifier.height(8.dp))
        if (s?.searching == true) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = Fx.t.spacing.page.dp).height(2.dp), color = accent, trackColor = Fx.c.surface)
        if (s == null) { Hint("Search Soulseek from this PC: results are grouped into albums with their format and how good the source is. Every download is fully decoded and MD5-checked before it reaches your library."); return@Column }
        val shown = remember(s.albums, losslessOnly) { if (losslessOnly) s.albums.filter { it.lossless } else s.albums }
        Text((if (s.searching) "Searching… " else "") + "${shown.size} albums · ${s.responses} users answered · ${s.files} files", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, modifier = Modifier.padding(Fx.t.spacing.page.dp, 8.dp))
        if (shown.isEmpty() && !s.searching) Hint(when {
            s.blocked != null -> "Soulseek's server bans “${s.blocked}” from its search network, so no client returns results for it. Searching an album or track title on its own may still work."
            s.responses == 0 -> "Nobody answered. If other searches also get no answers, peers may not be reaching this PC (see Downloads → diagnostics)."
            else -> "${s.responses} users answered with ${s.files} files, but none as a lossless album. Turn off “Lossless only” to see them."
        })
        Row(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.weight(1f).fillMaxSize(), state = pinnedToTop(shown.firstOrNull()?.key), contentPadding = PaddingValues(Fx.t.spacing.page.dp, 0.dp, 12.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(shown, key = { it.key }) { hit -> HitCard(app, hit, hit.key == selected?.key) { selected = hit } }
            }
            selected?.takeIf { sel -> shown.any { it.key == sel.key } }?.let { HitDetail(app, it, Modifier.weight(1f).fillMaxSize()) }
        }
    }
}

@Composable
private fun Hint(text: String) { Text(text, color = Fx.c.textSecondary, modifier = Modifier.padding(Fx.t.spacing.page.dp).widthIn(max = 640.dp)) }

@Composable
private fun scoreColor(s: Int) = when { s >= 70 -> Fx.c.success; s >= 45 -> Fx.c.warning; else -> Fx.c.error }

@Composable
private fun HitCard(app: DesktopApp, hit: AlbumHit, selected: Boolean, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    Row(Modifier.fillMaxWidth().background(if (selected) Fx.c.surfaceRaised else Fx.c.surface, Fx.shape(14)).clickable(onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(64.dp)) { AlbumArt(app.acquire.art, hit.artist, hit.album, hit.album, Fx.shape(10), Modifier.size(64.dp)) }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(hit.album, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(hit.artist, hit.year).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Pill(hit.format, if (hit.lossless) accent else Fx.c.warning); Pill("${hit.tracks.size} tracks"); Pill(mb(hit.totalSize)) }
            Spacer(Modifier.height(4.dp))
            Source(hit)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text("${hit.score}", style = MaterialTheme.typography.headlineSmall, color = scoreColor(hit.score))
            Text("SCORE", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
        }
    }
}

@Composable
private fun Source(hit: AlbumHit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(if (hit.slotFree) Fx.c.success else Fx.c.warning, CircleShape))
        Spacer(Modifier.width(6.dp))
        Text("${hit.user} · " + (if (hit.slotFree) "free slot" else "queue ${hit.queueLength}") + " · %.1f MB/s".format(hit.uploadSpeed / 1e6),
            style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun HitDetail(app: DesktopApp, hit: AlbumHit, modifier: Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    LazyColumn(modifier.padding(end = Fx.t.spacing.page.dp, bottom = 16.dp).fxCard(Fx.shape(16)), contentPadding = PaddingValues(20.dp)) {
        item {
            AlbumArt(app.acquire.art, hit.artist, hit.album, hit.album, Fx.shape(14), Modifier.size(180.dp))
            Spacer(Modifier.height(12.dp))
            Text(hit.album, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(hit.artist, hit.year).joinToString(" · "), style = MaterialTheme.typography.titleMedium, color = accent)
            Spacer(Modifier.height(6.dp))
            Source(hit)
            Spacer(Modifier.height(12.dp))
            Button(onClick = { app.acquire.download(hit) }, enabled = hit.lossless, shape = Fx.pill) {
                Icon(FIcons.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                Text(if (hit.lossless) "Download album · ${mb(hit.totalSize)}" else "Not lossless: Fidelis only imports FLAC")
            }
            val streamable = hit.tracks.filter { it.extension in setOf("flac", "wav", "aiff", "aif") }
            if (streamable.isNotEmpty()) androidx.compose.material3.OutlinedButton(onClick = { app.player?.playStreams(streamable.map { app.acquire.streamSoulseek(hit, it) }) },
                shape = Fx.pill, modifier = Modifier.padding(top = 8.dp)) {
                Icon(FIcons.Play, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Play album (stream, not saved)")
            }
            Spacer(Modifier.height(12.dp))
            Text("TRACKS", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
        }
        items(hit.tracks, key = { it.path }) { f ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(f.basename.substringBeforeLast('.'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(f.extension.uppercase(), f.bitDepth?.let { b -> f.sampleRate?.let { "$b/${khz(it)}" } }, f.durationSec?.let { formatMs(it * 1000L) }, mb(f.size)).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
                }
                if (f.extension in setOf("flac", "wav", "aiff", "aif")) IconButton(onClick = { app.player?.playStreams(listOf(app.acquire.streamSoulseek(hit, f))) }) { Icon(FIcons.Play, "Play now (stream)", tint = accent) }
                if (f.extension == "flac") IconButton(onClick = { app.acquire.download(hit, listOf(f)) }) { Icon(FIcons.Download, "Download track", tint = accent) }
            }
        }
    }
}

@Composable
private fun SignIn(app: DesktopApp, acq: AcquireState) {
    var user by remember { mutableStateOf(acq.username ?: "") }
    var pass by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        PageTitle("Search", "Soulseek, straight from this PC")
        Column(Modifier.padding(Fx.t.spacing.page.dp, 8.dp).widthIn(max = 520.dp).fxCard(Fx.shape(20)).padding(24.dp)) {
            Text("Sign in to Soulseek", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(6.dp))
            Text("Fidelis has its own Soulseek client: no slskd, no hub. New to Soulseek? Pick a username and password; the account is created on first sign-in. Soulseek cannot reset passwords. The password is sealed with Windows DPAPI.",
                color = Fx.c.textSecondary, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("Username") }, singleLine = true, shape = Fx.shape(12))
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(pass, { pass = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true, shape = Fx.shape(12),
                visualTransformation = PasswordVisualTransformation())
            acq.loginError?.let { Text(it, color = Fx.c.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
            Spacer(Modifier.height(16.dp))
            Button(onClick = { app.acquire.signIn(user, pass) }, enabled = user.isNotBlank() && pass.isNotBlank(), shape = Fx.pill) {
                Text(if (acq.status == "connecting") "Signing in…" else "Sign in")
            }
            Spacer(Modifier.height(12.dp))
            Text("Your music folder (${acq.musicDir}) is shared back with 2 upload slots. Only acquire music you have the right to.",
                style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
        }
    }
}

// ---- Downloads -----------------------------------------------------------------------------------

@Composable
fun DownloadsPage(app: DesktopApp, acq: AcquireState, st: AppState) {
    val list = acq.downloads.sortedWith(compareBy<DownloadDto> { it.state in States.TERMINAL }.thenByDescending { it.updatedAt })
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item { PageTitle("Downloads", if (acq.active > 0) "${acq.active} in progress" else null) }
        if (acq.username != null) item {
            Row(Modifier.padding(Fx.t.spacing.page.dp, 0.dp, Fx.t.spacing.page.dp, 12.dp).widthIn(max = 760.dp).fillMaxWidth().fxCard(Fx.shape(16)).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(if (acq.connected) Fx.c.success else Fx.c.warning, CircleShape))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(acq.username.orEmpty(), style = MaterialTheme.typography.titleMedium)
                    Text("Soulseek · ${acq.status} · sharing ${acq.sharedFiles} files from ${acq.musicDir}", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (acq.diagnostics.isNotEmpty()) Text("Diagnostics: ${acq.diagnostics}", style = MaterialTheme.typography.labelMedium, color = Fx.c.textTertiary)
                }
                TextButton(onClick = {
                    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(app.acquire.connectionLog()), null)
                }) { Text("Copy log") }
                TextButton(onClick = { app.acquire.rescan() }) { Text("Rescan") }
                TextButton(onClick = { app.acquire.signOut() }) { Text("Sign out", color = Fx.c.textSecondary) }
            }
        }
        if (list.isEmpty()) item { Hint("Nothing downloaded yet. Find an album in Search.") }
        items(list, key = { it.id }) { d -> DownloadRow(app, d, onCancel = { app.acquire.cancel(d.id) }, onSelect = { c -> app.acquire.select(d.id, c) }) }
        if (st.downloads != null) item {
            Text("HUB REQUESTS (OPTIONAL)", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary, modifier = Modifier.padding(Fx.t.spacing.page.dp, 24.dp, Fx.t.spacing.page.dp, 0.dp))
            AcquirePane(app, st, Modifier.fillMaxWidth().height(420.dp))
        }
    }
}

@Composable
private fun label(d: DownloadDto): Pair<String, Color> = when (d.state) {
    States.SEARCHING -> (if (d.error != null) "Retrying: ${d.error}" else "Looking for the best source") to Fx.c.textSecondary
    States.CANDIDATES_FOUND -> "Choosing a source" to Fx.c.textSecondary
    States.AWAITING_SELECTION -> "Pick a source" to Fx.c.warning
    States.DOWNLOADING -> when {
        d.bytes > 0 && (d.sizeBytes ?: 0) > 0 -> "Downloading ${d.bytes * 100 / d.sizeBytes!!}% · ${mb(d.bytes)} of ${mb(d.sizeBytes!!)}" to Fx.c.onSurface
        d.error != null -> "Waiting: ${d.error}" to Fx.c.textSecondary
        else -> "Asking the sender" to Fx.c.textSecondary
    }
    States.VERIFYING -> (if (d.format == null || d.format == "FLAC") "Checking: full decode, frame CRCs, MD5" else "Checking: full decode and structural checks") to Fx.c.onSurface
    States.METADATA_MATCHING -> "Tagging" to Fx.c.onSurface
    States.IMPORTING -> "Adding to your library" to Fx.c.onSurface
    States.AVAILABLE -> "In your library ✓" to Fx.c.success
    States.NOT_FOUND -> "Not found${d.error?.let { ": $it" } ?: ""}" to Fx.c.error
    States.REJECTED -> (if (d.error == "cancelled") "Cancelled" else "Rejected: ${d.error}") to Fx.c.textTertiary
    else -> "Failed: ${d.error ?: "unknown error"}" to Fx.c.error
}

@Composable
private fun DownloadRow(app: DesktopApp, d: DownloadDto, onCancel: () -> Unit, onSelect: (String) -> Unit) {
    val (text, color) = label(d)
    Column(Modifier.padding(Fx.t.spacing.page.dp, 8.dp).widthIn(max = 760.dp).fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AlbumArt(app.acquire.art, d.artist, d.album, d.album ?: d.title, Fx.shape(8), Modifier.size(44.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(d.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    MiniChip(if (d.provider == "torrent") "BitTorrent" else "Soulseek")
                    d.format?.let { MiniChip(it) }
                }
                Text(listOfNotNull(d.artist, d.album, d.source).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                d.quality?.let { q -> Text(q, style = MaterialTheme.typography.labelSmall, color = if (q.startsWith("Verified")) Fx.c.success else Fx.c.warning) }
                Text(text, style = MaterialTheme.typography.bodySmall, color = color, maxLines = 2)
            }
            if (d.state !in States.TERMINAL) TextButton(onClick = onCancel) { Text("Cancel", color = Fx.c.textSecondary) }
        }
        if (d.state == States.DOWNLOADING && (d.sizeBytes ?: 0) > 0 && d.bytes > 0) LinearProgressIndicator(
            progress = { (d.bytes.toFloat() / d.sizeBytes!!).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(start = 56.dp, top = 6.dp).height(3.dp),
            color = MaterialTheme.colorScheme.primary, trackColor = Fx.c.surface, drawStopIndicator = {})
        if (d.state == States.AWAITING_SELECTION) d.candidates.forEach { c ->
            Row(Modifier.fillMaxWidth().padding(start = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${c.filename} · ${c.user} · ${c.format ?: ""} · score %.0f".format(c.score), style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary, modifier = Modifier.weight(1f), maxLines = 1)
                TextButton(onClick = { onSelect(c.id) }) { Text("Use") }
            }
        }
    }
}


/**
 * Search results arrive over ~45 s and are kept best-first; a better result lands above the
 * others. Until the user scrolls, the list stays at the top so the best result is always seen.
 */
@androidx.compose.runtime.Composable
private fun pinnedToTop(topKey: Any?): androidx.compose.foundation.lazy.LazyListState {
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    var userScrolled by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(state) {
        androidx.compose.runtime.snapshotFlow { state.isScrollInProgress }.collect { if (it) userScrolled = true }
    }
    androidx.compose.runtime.LaunchedEffect(topKey) {
        if (!userScrolled || state.firstVisibleItemIndex <= 1) state.scrollToItem(0)
        if (state.firstVisibleItemIndex == 0) userScrolled = false
    }
    return state
}

/** A small label: provider or format. */
@Composable
internal fun MiniChip(text: String) {
    Text(text, style = MaterialTheme.typography.labelSmall, color = Fx.c.textSecondary,
        modifier = Modifier.border(1.dp, Fx.c.textTertiary.copy(alpha = 0.5f), Fx.shape(6)).padding(horizontal = 6.dp, vertical = 1.dp))
}
