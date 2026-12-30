package com.fidelis.player.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.acquisition.AlbumHit
import com.fidelis.player.acquire.AcquireController
import com.fidelis.player.acquire.AcquireUi
import com.fidelis.player.ui.theme.Fx
import com.fidelis.player.ui.theme.fxCard

@Composable
fun SearchScreen(acq: AcquireUi, play: (List<com.fidelis.playback.QueueItem>) -> Unit = {}) {
    if (acq.username == null || (!acq.connected && acq.loginError != null)) { SignIn(acq); return }
    var open by remember { mutableStateOf<AlbumHit?>(null) }
    BackHandler(enabled = open != null) { open = null }
    open?.let { AlbumHitPage(it, acq, { open = null }, play); return }

    var query by rememberSaveable { mutableStateOf(acq.search?.query ?: "") }
    var losslessOnly by rememberSaveable { mutableStateOf(true) }
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Search", if (acq.connected) "Soulseek · signed in as ${acq.username}" else "Soulseek · ${acq.status}")
        OutlinedTextField(
            query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true,
            placeholder = { Text("Artist, album or track") }, shape = Fx.shape(16),
            leadingIcon = { Icon(Icons.Default.Search, null, tint = Fx.c.textSecondary) },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = ""; AcquireController.clearSearch() }) { Icon(Icons.Default.Close, "Clear", tint = Fx.c.textSecondary) } },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { AcquireController.search(query) }),
            enabled = acq.connected,
        )
        Row(Modifier.padding(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(losslessOnly, { losslessOnly = !losslessOnly }, { Text("Lossless only") }, shape = Fx.pill, border = null,
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primary, selectedLabelColor = MaterialTheme.colorScheme.onPrimary, containerColor = Fx.c.surface, labelColor = Fx.c.textSecondary))
            val s = acq.search
            if (s != null) Text(
                (if (s.searching) "Searching… " else "") + "${s.albums.size} ${if (s.albums.size == 1) "album" else "albums"} · ${s.responses} users answered",
                style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        }
        val s = acq.search
        if (s?.searching == true) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(2.dp), color = MaterialTheme.colorScheme.primary, trackColor = Fx.c.surface)
        when {
            !acq.connected -> EmptyState("Connecting to Soulseek…", acq.status)
            s == null -> EmptyState("Find music on Soulseek", "Search for an artist or album. Results are grouped into albums with their format and how good the source is. Downloads are fully decoded and checked before they reach your library.")
            else -> {
                val shown = remember(s.albums, losslessOnly) { if (losslessOnly) s.albums.filter { it.lossless } else s.albums }
                if (shown.isEmpty() && !s.searching) EmptyState(
                    if (s.blocked != null) "Blocked by Soulseek" else "No ${if (losslessOnly) "lossless " else ""}results",
                    when {
                        s.blocked != null -> "Soulseek's server bans “${s.blocked}” from its search network, so no client returns results for it. Searching an album or track title on its own may still work."
                        com.fidelis.acquisition.SearchText.hasCjk(s.query) && (s.responses == 0 || !losslessOnly) -> com.fidelis.acquisition.SearchText.CJK_HINT
                        s.responses == 0 -> "Nobody answered. Check that you're online; if other searches also get no answers, peers may not be reaching this phone (see Downloads → diagnostics)."
                        else -> "${s.responses} users answered with ${s.files} files, but none as a lossless album. Turn off “Lossless only” to see them, or try fewer words."
                    })
                else LazyColumn(Modifier.fillMaxSize(), state = pinnedToTop(shown.firstOrNull()?.key), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(shown, key = { it.key }) { hit -> AlbumHitCard(hit) { open = hit } }
                }
            }
        }
    }
}

@Composable
private fun AlbumHitCard(hit: AlbumHit, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    Row(Modifier.fillMaxWidth().fxCard(Fx.shape(16)).clickable(onClick = onClick).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(72.dp)) { AlbumArt(hit.artist, hit.album, hit.album, Fx.shape(10), Modifier.size(72.dp)) }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(hit.album, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(hit.artist, hit.year).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Pill(hit.format, if (hit.lossless) accent else Fx.c.warning)
                Pill("${hit.tracks.size} tr")
                Pill(mb(hit.totalSize))
            }
            Spacer(Modifier.height(6.dp))
            SourceLine(hit)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text("${hit.score}", style = MaterialTheme.typography.titleLarge, color = scoreColor(hit.score))
            Text("SCORE", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
        }
    }
}

@Composable
private fun SourceLine(hit: AlbumHit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(if (hit.slotFree) Fx.c.success else Fx.c.warning, CircleShape))
        Spacer(Modifier.width(6.dp))
        Text(
            "${hit.user} · " + (if (hit.slotFree) "free slot" else "queue ${hit.queueLength}") + " · %.1f MB/s".format(hit.uploadSpeed / 1e6),
            style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun scoreColor(s: Int) = when { s >= 70 -> Fx.c.success; s >= 45 -> Fx.c.warning; else -> Fx.c.error }

@Composable
private fun AlbumHitPage(hit: AlbumHit, acq: AcquireUi, onBack: () -> Unit, play: (List<com.fidelis.playback.QueueItem>) -> Unit) {
    // Streaming (spec §8): lossless tracks can be played now, from the stream cache, without downloading.
    fun streamItem(f: com.fidelis.soulseek.FileInfo) = com.fidelis.player.acquire.StreamingController.soulseekItem(
        hit.user, f.path, f.size, f.bitRate, f.durationSec, f.basename.substringBeforeLast('.'), hit.artist, hit.album)
    val streamable = hit.tracks.filter { it.extension in setOf("flac", "wav", "aiff", "aif") }
    val accent = MaterialTheme.colorScheme.primary
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            IconButton(onClick = onBack, Modifier.padding(4.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Fx.c.onSurface) }
            Row(Modifier.padding(20.dp, 0.dp, 20.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
                AlbumArt(hit.artist, hit.album, hit.album, Fx.shape(14), Modifier.size(112.dp))
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(hit.album, style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(hit.artist, hit.year).joinToString(" · "), style = MaterialTheme.typography.bodyMedium, color = accent)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Pill(hit.format, if (hit.lossless) accent else Fx.c.warning); Pill(mb(hit.totalSize)) }
                }
            }
            Column(Modifier.padding(horizontal = 20.dp)) {
                SourceLine(hit)
                Spacer(Modifier.height(12.dp))
                Button(onClick = { AcquireController.download(hit); onBack() }, Modifier.fillMaxWidth(), shape = Fx.pill, enabled = hit.lossless) {
                    Icon(FIcons.Download, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp))
                    Text(if (hit.lossless) "Download album" else "Not lossless: Fidelis only imports FLAC")
                }
                if (streamable.isNotEmpty()) OutlinedButton(onClick = { streamable.mapNotNull { streamItem(it) }.takeIf { it.isNotEmpty() }?.let(play) },
                    Modifier.fillMaxWidth().padding(top = 8.dp), shape = Fx.pill) {
                    Icon(FIcons.Play, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Play album (stream, not saved)")
                }
                if (acq.conditions.metered && !acq.mobileDataAllowed) Text("You're on mobile data: Fidelis will ask before downloading.",
                    style = MaterialTheme.typography.bodySmall, color = Fx.c.warning, modifier = Modifier.padding(top = 6.dp))
                Spacer(Modifier.height(12.dp))
                Text("TRACKS", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
            }
        }
        items(hit.tracks, key = { it.path }) { f ->
            Row(Modifier.fillMaxWidth().padding(20.dp, 8.dp, 8.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(f.basename.substringBeforeLast('.'), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(f.extension.uppercase(), f.bitDepth?.let { b -> f.sampleRate?.let { "$b/${khz(it)}" } }, f.durationSec?.let { fmtTime(it * 1000L) }, mb(f.size)).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
                }
                if (f in streamable) IconButton(onClick = { streamItem(f)?.let { play(listOf(it)) } }) { Icon(FIcons.Play, "Play now (stream)", tint = accent) }
                if (f.extension == "flac") IconButton(onClick = { AcquireController.download(hit, listOf(f)) }) { Icon(FIcons.Download, "Download track", tint = accent) }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun SignIn(acq: AcquireUi) {
    var user by rememberSaveable { mutableStateOf(acq.username ?: "") }
    var pass by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        ScreenTitle("Search", "Soulseek, straight from this phone")
        Column(Modifier.padding(16.dp).fxCard(Fx.shape(20)).padding(20.dp)) {
            Text("Sign in to Soulseek", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(6.dp))
            Text("Fidelis connects to Soulseek itself: no computer, no slskd. New to Soulseek? Choose a username and password: the account is created the first time you sign in. Keep the password; Soulseek cannot reset it.",
                style = MaterialTheme.typography.bodyMedium, color = Fx.c.textSecondary)
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("Username") }, singleLine = true, shape = Fx.shape(12))
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(pass, { pass = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true, shape = Fx.shape(12),
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            acq.loginError?.let { Text(it, color = Fx.c.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
            Spacer(Modifier.height(16.dp))
            Button(onClick = { AcquireController.signIn(user, pass) }, Modifier.fillMaxWidth(), shape = Fx.pill, enabled = user.isNotBlank() && pass.isNotBlank()) {
                Text(if (acq.status == "connecting") "Signing in…" else "Sign in")
            }
        }
        Column(Modifier.padding(horizontal = 24.dp)) {
            Text("• Your library is shared back on Wi-Fi only (2 upload slots), never on mobile data or a low battery.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            Text("• On mobile data Fidelis asks before downloading, with the size.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            Text("• Only acquire music you have the right to.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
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
