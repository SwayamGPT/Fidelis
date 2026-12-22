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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.library.db.AllReleases
import com.fidelis.library.db.AllTracks
import com.fidelis.player.library.LibrarySnapshot
import com.fidelis.player.ui.theme.Fx

private enum class LibTab(val label: String) { ALBUMS("Albums"), ARTISTS("Artists"), TRACKS("Tracks") }

@Composable
fun LibraryScreen(library: LibrarySnapshot?, denied: Boolean, onRescan: () -> Unit, playingId: String?, onPlay: (List<AllTracks>, Int) -> Unit) {
    var tab by rememberSaveable { mutableStateOf(LibTab.ALBUMS) }
    var query by rememberSaveable { mutableStateOf("") }
    var filtering by rememberSaveable { mutableStateOf(false) }
    var album by remember { mutableStateOf<AllReleases?>(null) }
    var artist by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = album != null) { album = null }
    BackHandler(enabled = album == null && artist != null) { artist = null }

    val tracks = library?.tracks
    when {
        denied -> EmptyState("Allow access to music", "Fidelis needs to read your music files to play them.", "Allow", onRescan)
        tracks == null -> EmptyState("Indexing your library…", "Reading tags and checking every FLAC file.")
        tracks.isEmpty() -> EmptyState("No FLAC files yet", "Copy music to the phone (for example Music/), or find albums on Soulseek in Search.", "Rescan", onRescan)
        album != null -> AlbumPage(album!!, tracks, playingId, onBack = { album = null }, onPlay = onPlay)
        else -> Column(Modifier.fillMaxSize()) {
            val releases = library.releases
            ScreenTitle(artist ?: "Library", if (artist == null) "${releases.size} albums · ${tracks.size} tracks" else null) {
                if (artist != null) IconButton(onClick = { artist = null }) { Icon(Icons.Default.Close, "Clear artist", tint = Fx.TextDim) }
                IconButton(onClick = { filtering = !filtering; if (!filtering) query = "" }) { Icon(if (filtering) Icons.Default.Close else Icons.Default.Search, "Filter", tint = Fx.TextDim) }
            }
            if (filtering) OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true,
                placeholder = { Text("Filter albums, artists, tracks") }, shape = RoundedCornerShape(14.dp))
            if (artist == null) Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LibTab.entries.forEach { t ->
                    FilterChip(tab == t, { tab = t }, { Text(t.label) }, shape = RoundedCornerShape(50),
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primary, selectedLabelColor = Fx.Bg, labelColor = Fx.TextDim, containerColor = Fx.Surface),
                        border = null)
                }
            }
            val q = query.trim().lowercase()
            val firstTrack = remember(tracks) { tracks.groupBy { it.release_id }.mapValues { it.value.first().path } }
            when {
                artist != null || tab == LibTab.ALBUMS -> {
                    val shown = remember(releases, q, artist) {
                        releases.filter { (artist == null || it.artist_name == artist) && (q.isEmpty() || q in it.title.lowercase() || q in it.artist_name.lowercase()) }
                    }
                    LazyVerticalGrid(GridCells.Adaptive(156.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        items(shown, key = { it.id }) { r -> AlbumTile(r, firstTrack[r.id]) { album = r } }
                        if (shown.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Text("Nothing matches “$query”.", color = Fx.TextDim) }
                    }
                }
                tab == LibTab.ARTISTS -> {
                    val artists = remember(releases, q) { releases.groupBy { it.artist_name }.filterKeys { q.isEmpty() || q in it.lowercase() }.toList() }
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(artists, key = { it.first }) { (name, rs) ->
                            Row(Modifier.fillMaxWidth().clickable { artist = name }.padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Artwork(firstTrack[rs.first().id], name, CircleShape, Modifier.size(52.dp))
                                Spacer(Modifier.width(14.dp))
                                Column {
                                    Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${rs.size} ${if (rs.size == 1) "album" else "albums"}", style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
                                }
                            }
                        }
                    }
                }
                else -> {
                    val shown = remember(tracks, q) {
                        if (q.isEmpty()) tracks else tracks.filter { q in it.title.lowercase() || q in it.artist_name.lowercase() || q in (it.album ?: "").lowercase() }
                    }
                    TrackRows(shown, playingId, numbered = false, onPlay)
                }
            }
        }
    }
}

@Composable
private fun AlbumTile(r: AllReleases, artPath: String?, onClick: () -> Unit) {
    Column(Modifier.clickable(onClick = onClick)) {
        Artwork(artPath, r.title, RoundedCornerShape(12.dp), Modifier.fillMaxWidth().aspectRatio(1f).background(Fx.Surface))
        Spacer(Modifier.height(8.dp))
        Text(r.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(listOfNotNull(r.artist_name, r.year?.toString()).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Fx.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun AlbumPage(a: AllReleases, all: List<AllTracks>, playingId: String?, onBack: () -> Unit, onPlay: (List<AllTracks>, Int) -> Unit) {
    val tracks = remember(all, a.id) { all.filter { it.release_id == a.id } }
    val fmt = tracks.firstOrNull()?.let { com.fidelis.library.FormatLabel.long(it.sample_rate.toInt(), it.bits_per_sample.toInt()) }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            IconButton(onClick = onBack, Modifier.padding(4.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Fx.Text) }
            Column(Modifier.fillMaxWidth().padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Artwork(tracks.firstOrNull()?.path, a.title, RoundedCornerShape(16.dp), Modifier.fillMaxWidth().aspectRatio(1f).background(Fx.Surface))
            }
            Column(Modifier.padding(20.dp, 16.dp, 20.dp, 8.dp)) {
                Text(a.title, style = MaterialTheme.typography.headlineSmall)
                Text(a.artist_name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    a.year?.let { Pill(it.toString()) }
                    fmt?.let { Pill(it, MaterialTheme.colorScheme.primary) }
                    Pill("${tracks.size} tracks")
                }
                Spacer(Modifier.height(14.dp))
                Button(onClick = { if (tracks.isNotEmpty()) onPlay(tracks, 0) }, shape = RoundedCornerShape(50)) {
                    Icon(FIcons.Play, null, Modifier.size(20.dp)); Spacer(Modifier.width(6.dp)); Text("Play")
                }
            }
        }
        itemsIndexed(tracks, key = { _, t -> t.file_id }) { i, t -> TrackRow(t, t.path == playingId, numbered = true) { onPlay(tracks, i) } }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun TrackRows(tracks: List<AllTracks>, playingId: String?, numbered: Boolean, onPlay: (List<AllTracks>, Int) -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        itemsIndexed(tracks, key = { _, t -> t.file_id }) { i, t -> TrackRow(t, t.path == playingId, numbered) { onPlay(tracks, i) } }
    }
}

@Composable
private fun TrackRow(t: AllTracks, playing: Boolean, numbered: Boolean, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(20.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (numbered) Box(Modifier.width(30.dp)) {
            if (playing) Icon(FIcons.NowPlaying, "Playing", tint = accent, modifier = Modifier.size(16.dp))
            else Text(t.position?.toString() ?: "", style = MaterialTheme.typography.bodySmall, color = Fx.TextFaint)
        } else { Artwork(t.path, t.album ?: t.title, RoundedCornerShape(6.dp), Modifier.size(44.dp)); Spacer(Modifier.width(12.dp)) }
        Column(Modifier.weight(1f)) {
            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, color = if (playing) accent else Fx.Text)
            Text(listOfNotNull(t.artist_name, t.album?.takeIf { !numbered }).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(com.fidelis.library.FormatLabel.short(t.sample_rate.toInt(), t.bits_per_sample.toInt()), style = MaterialTheme.typography.labelMedium, color = Fx.TextFaint)
            com.fidelis.library.inspect.InspectionCode.chip(t.quality_code)?.let { chip ->
                val bad = com.fidelis.library.inspect.InspectionCode.problem(t.quality_code)
                Text(if (bad) chip else "✓ verified", style = MaterialTheme.typography.labelSmall, color = if (bad) Fx.Warn else Fx.Good)
            }
        }
    }
}
