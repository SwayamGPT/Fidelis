@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package com.fidelis.player.ui

import androidx.compose.animation.core.animateFloat

import com.fidelis.player.ui.theme.fxCard
import androidx.compose.ui.draw.clip
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.library.db.AllTracks
import com.fidelis.library.db.ReleasesWithFiles
import com.fidelis.player.library.LibrarySnapshot
import com.fidelis.player.ui.theme.Fx

private enum class LibTab(val label: String) { ALBUMS("Albums"), ARTISTS("Artists"), TRACKS("Tracks"), PLAYLISTS("Playlists") }
private enum class AlbumSort(val label: String) { ARTIST("Artist"), TITLE("Title"), YEAR("Year"), FORMAT("Quality") }
private enum class TrackSort(val label: String) { ARTIST("Artist"), TITLE("Title"), ALBUM("Album"), FORMAT("Quality") }

/** What the library can do with tracks (an album, an artist's tracks, one track). */
class LibraryActions(
    val play: (List<AllTracks>, Int) -> Unit,
    val shuffle: (List<AllTracks>) -> Unit = {},
    val playNext: (List<AllTracks>) -> Unit = {},
    val addToQueue: (List<AllTracks>) -> Unit = {},
    /** Removes the files from the device (the system asks for confirmation). */
    val delete: (List<AllTracks>) -> Unit = {},
    /** Playlists, favourites and history (null before the library is open). */
    val collections: com.fidelis.library.Collections? = null,
)

/** Picks a playlist (or makes a new one) and adds [tracks] to it. */
@Composable
private fun AddToPlaylistDialog(tracks: List<AllTracks>, collections: com.fidelis.library.Collections, onClose: () -> Unit) {
    val lists = remember { collections.playlists() }
    var name by remember { mutableStateOf("") }
    androidx.compose.material3.AlertDialog(onDismissRequest = onClose, containerColor = Fx.c.surfaceOverlay,
        title = { Text("Add to playlist") },
        text = {
            Column {
                lists.forEach { p -> Text(p.name + " · ${p.entries}", Modifier.fillMaxWidth().clickable { collections.add(p.id, tracks); onClose() }.padding(vertical = 10.dp)) }
                OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text("New playlist name") }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = { if (name.isNotBlank()) { collections.add(collections.create(name), tracks); onClose() } }, enabled = name.isNotBlank()) { Text("Create and add") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}

/** The menu for a set of tracks: play next, add to queue, shuffle, delete (with our own confirmation first). */
@Composable
private fun TracksMenu(open: Boolean, onDismiss: () -> Unit, what: String, tracks: List<AllTracks>, actions: LibraryActions) {
    var confirm by remember { mutableStateOf(false) }
    var toPlaylist by remember { mutableStateOf(false) }
    DropdownMenu(open, onDismiss, containerColor = Fx.c.surfaceOverlay) {
        DropdownMenuItem({ Text("Play next") }, { onDismiss(); actions.playNext(tracks) })
        DropdownMenuItem({ Text("Add to queue") }, { onDismiss(); actions.addToQueue(tracks) })
        if (actions.collections != null) DropdownMenuItem({ Text("Add to playlist…") }, { onDismiss(); toPlaylist = true })
        if (tracks.size > 1) DropdownMenuItem({ Text("Shuffle") }, { onDismiss(); actions.shuffle(tracks) })
        DropdownMenuItem({ Text("Delete from device…", color = Fx.c.error) }, { onDismiss(); confirm = true })
    }
    if (toPlaylist) actions.collections?.let { AddToPlaylistDialog(tracks, it) { toPlaylist = false } }
    if (confirm) androidx.compose.material3.AlertDialog(onDismissRequest = { confirm = false }, containerColor = Fx.c.surfaceOverlay,
        title = { Text("Delete $what?") },
        text = { Text("${tracks.size} file${if (tracks.size == 1) "" else "s"} will be removed from this phone. This cannot be undone.") },
        confirmButton = { TextButton(onClick = { confirm = false; actions.delete(tracks) }) { Text("Delete", color = Fx.c.error) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}

@Composable
private fun <T> SortChips(current: T, options: List<T>, label: (T) -> String, onPick: (T) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Sort", style = MaterialTheme.typography.labelMedium, color = Fx.c.textTertiary)
        options.forEach { o ->
            Text(label(o), style = MaterialTheme.typography.labelMedium, color = if (o == current) MaterialTheme.colorScheme.primary else Fx.c.textSecondary,
                modifier = Modifier.clickable { onPick(o) }.padding(horizontal = 4.dp, vertical = 6.dp))
        }
    }
}

@Composable
fun LibraryScreen(library: LibrarySnapshot?, denied: Boolean, onRescan: () -> Unit, playingId: String?, actions: LibraryActions) {
    val onPlay = actions.play
    var albumSort by rememberSaveable { mutableStateOf(AlbumSort.ARTIST) }
    var trackSort by rememberSaveable { mutableStateOf(TrackSort.ARTIST) }
    var tab by rememberSaveable { mutableStateOf(LibTab.ALBUMS) }
    var query by rememberSaveable { mutableStateOf("") }
    var filtering by rememberSaveable { mutableStateOf(false) }
    var album by remember { mutableStateOf<ReleasesWithFiles?>(null) }
    var artist by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = album != null) { album = null }
    BackHandler(enabled = album == null && artist != null) { artist = null }

    // Deleting the last song of the open album (or artist) goes back to the list.
    LaunchedEffect(library) {
        val releases = library?.releases ?: return@LaunchedEffect
        if (album != null && releases.none { it.id == album?.id }) album = null
        if (artist != null && releases.none { it.artist_name == artist }) artist = null
    }

    val tracks = library?.tracks
    when {
        denied -> EmptyState("Allow access to music", "Fidelis needs to read your music files to play them.", "Allow", onRescan)
        tracks == null -> SkeletonGrid("Indexing your library…")
        tracks.isEmpty() -> EmptyState("No FLAC files yet", "Copy music to the phone (for example Music/), or find albums on Soulseek in Search.", "Rescan", onRescan)
        album != null -> AlbumPage(album!!, tracks, playingId, onBack = { album = null }, actions = actions)
        else -> Column(Modifier.fillMaxSize()) {
            val releases = library.releases
            ScreenTitle(artist ?: "Library", if (artist == null) "${releases.size} albums · ${tracks.size} tracks" else null) {
                IconButton(onClick = { actions.shuffle(if (artist == null) tracks else tracks.filter { it.artist_name == artist }) }) {
                    Icon(FIcons.Shuffle, if (artist == null) "Shuffle all" else "Shuffle $artist", tint = MaterialTheme.colorScheme.primary)
                }
                if (artist != null) IconButton(onClick = { artist = null }) { Icon(Icons.Default.Close, "Clear artist", tint = Fx.c.textSecondary) }
                IconButton(onClick = { filtering = !filtering; if (!filtering) query = "" }) { Icon(if (filtering) Icons.Default.Close else Icons.Default.Search, "Filter", tint = Fx.c.textSecondary) }
            }
            val page = Fx.t.spacing.page.dp
            // One header layout everywhere: sections, then the filter field, then (per section) sort.
            if (artist == null) PillTabs(LibTab.entries, tab, { it.label }, Modifier.fillMaxWidth().padding(horizontal = page, vertical = 4.dp)) { tab = it }
            if (filtering) OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = page, vertical = 4.dp), singleLine = true,
                placeholder = { Text("Filter albums, artists, tracks") }, shape = Fx.shape(14))
            val q = query.trim().lowercase()
            val firstTrack = remember(tracks) { tracks.groupBy { it.release_id }.mapValues { it.value.first().path } }
            when {
                artist != null || tab == LibTab.ALBUMS -> {
                    val best = remember(tracks) { tracks.groupBy { it.release_id }.mapValues { (_, ts) -> ts.maxOf { it.bits_per_sample * 1_000_000L + it.sample_rate } } }
                    val shown = remember(releases, q, artist, albumSort) {
                        releases.filter { (artist == null || it.artist_name == artist) && (q.isEmpty() || q in it.title.lowercase() || q in it.artist_name.lowercase()) }
                            .let { l -> when (albumSort) {
                                AlbumSort.ARTIST -> l
                                AlbumSort.TITLE -> l.sortedBy { it.title.lowercase() }
                                AlbumSort.YEAR -> l.sortedByDescending { it.year ?: 0 }
                                AlbumSort.FORMAT -> l.sortedByDescending { best[it.id] ?: 0 }
                            } }
                    }
                    LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(page, 4.dp, page, 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(Fx.t.spacing.gap.dp), verticalArrangement = Arrangement.spacedBy(Fx.t.spacing.gap.dp)) {
                        item(span = { GridItemSpan(maxLineSpan) }) { SortChips(albumSort, AlbumSort.entries.toList(), { it.label }) { albumSort = it } }
                        items(shown, key = { it.id }) { r -> AlbumTile(r, firstTrack[r.id], tracks.filter { it.release_id == r.id }, actions) { album = r } }
                        if (shown.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Text("Nothing matches “$query”.", color = Fx.c.textSecondary) }
                    }
                }
                tab == LibTab.PLAYLISTS -> PlaylistsTab(tracks, playingId, actions)
                tab == LibTab.ARTISTS -> {
                    val artists = remember(releases, q) { releases.groupBy { it.artist_name }.filterKeys { q.isEmpty() || q in it.lowercase() }.toList() }
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(artists, key = { it.first }) { (name, rs) ->
                            Row(Modifier.fillMaxWidth().clickable { artist = name }.padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Artwork(firstTrack[rs.first().id], name, CircleShape, Modifier.size(52.dp))
                                Spacer(Modifier.width(14.dp))
                                Column {
                                    Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${rs.size} ${if (rs.size == 1) "album" else "albums"}", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                                }
                            }
                        }
                    }
                }
                else -> {
                    val shown = remember(tracks, q, trackSort) {
                        (if (q.isEmpty()) tracks else tracks.filter { q in it.title.lowercase() || q in it.artist_name.lowercase() || q in (it.album ?: "").lowercase() })
                            .let { l -> when (trackSort) {
                                TrackSort.ARTIST -> l
                                TrackSort.TITLE -> l.sortedBy { it.title.lowercase() }
                                TrackSort.ALBUM -> l.sortedWith(compareBy({ (it.album ?: "").lowercase() }, { it.disc }, { it.position }))
                                TrackSort.FORMAT -> l.sortedByDescending { it.bits_per_sample * 1_000_000L + it.sample_rate }
                            } }
                    }
                    Row(Modifier.padding(horizontal = page), verticalAlignment = Alignment.CenterVertically) {
                        SortChips(trackSort, TrackSort.entries.toList(), { it.label }) { trackSort = it }
                    }
                    TrackRows(shown, playingId, numbered = false, actions)
                }
            }
        }
    }
}

@Composable
private fun AlbumTile(r: ReleasesWithFiles, artPath: String?, tracks: List<AllTracks>, actions: LibraryActions, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val shape = Fx.shape(14)
    Column(Modifier.fxCard(shape).clip(shape).combinedClickable(onClick = onClick, onLongClick = { menu = true }).padding(8.dp)) {
        TracksMenu(menu, { menu = false }, "the album “${r.title}”", tracks, actions)
        Artwork(artPath, r.title, Fx.shape(10), Modifier.fillMaxWidth().aspectRatio(1f).background(Fx.c.surfaceRaised))
        Spacer(Modifier.height(8.dp))
        Text(r.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(listOfNotNull(r.artist_name, r.year?.toString()).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun AlbumPage(a: ReleasesWithFiles, all: List<AllTracks>, playingId: String?, onBack: () -> Unit, actions: LibraryActions) {
    val onPlay = actions.play
    val tracks = remember(all, a.id) { all.filter { it.release_id == a.id } }
    val fmt = tracks.firstOrNull()?.let { com.fidelis.library.FormatLabel.long(it.sample_rate.toInt(), it.bits_per_sample.toInt(), it.codec) }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            IconButton(onClick = onBack, Modifier.padding(4.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Fx.c.onSurface) }
            Column(Modifier.fillMaxWidth().padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Artwork(tracks.firstOrNull()?.path, a.title, Fx.shape(16), Modifier.fillMaxWidth().aspectRatio(1f).background(Fx.c.surface))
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
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { if (tracks.isNotEmpty()) onPlay(tracks, 0) }, shape = Fx.pill) {
                        Icon(FIcons.Play, null, Modifier.size(20.dp)); Spacer(Modifier.width(6.dp)); Text("Play")
                    }
                    androidx.compose.material3.OutlinedButton(onClick = { actions.shuffle(tracks) }, shape = Fx.pill) {
                        Icon(FIcons.Shuffle, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Shuffle")
                    }
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = Fx.c.textSecondary) }
                        TracksMenu(menu, { menu = false }, "the album “${a.title}”", tracks, actions)
                    }
                }
            }
        }
        itemsIndexed(tracks, key = { _, t -> t.file_id }) { i, t -> TrackRow(t, t.path == playingId, numbered = true, actions) { onPlay(tracks, i) } }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun TrackRows(tracks: List<AllTracks>, playingId: String?, numbered: Boolean, actions: LibraryActions) {
    LazyColumn(Modifier.fillMaxSize()) {
        itemsIndexed(tracks, key = { _, t -> t.file_id }) { i, t -> TrackRow(t, t.path == playingId, numbered, actions) { actions.play(tracks, i) } }
    }
}

@Composable
private fun TrackRow(t: AllTracks, playing: Boolean, numbered: Boolean, actions: LibraryActions, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = { menu = true }).padding(20.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
        TracksMenu(menu, { menu = false }, "“${t.title}”", listOf(t), actions)
        if (numbered) Box(Modifier.width(30.dp)) {
            if (playing) Icon(FIcons.NowPlaying, "Playing", tint = accent, modifier = Modifier.size(16.dp))
            else Text(t.position?.toString() ?: "", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
        } else { Artwork(t.path, t.album ?: t.title, Fx.shape(6), Modifier.size(44.dp)); Spacer(Modifier.width(12.dp)) }
        Column(Modifier.weight(1f)) {
            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, color = if (playing) accent else Fx.c.onSurface)
            Text(listOfNotNull(t.artist_name, t.album?.takeIf { !numbered }).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(com.fidelis.library.FormatLabel.short(t.sample_rate.toInt(), t.bits_per_sample.toInt()), style = MaterialTheme.typography.labelMedium, color = Fx.c.textTertiary)
            com.fidelis.library.inspect.InspectionCode.chip(t.quality_code)?.let { chip ->
                val bad = com.fidelis.library.inspect.InspectionCode.problem(t.quality_code)
                Text(if (bad) chip else "✓ verified", style = MaterialTheme.typography.labelSmall, color = if (bad) Fx.c.warning else Fx.c.success)
            }
        }
    }
}

/** Favourites, history and your playlists. */
@Composable
private fun PlaylistsTab(all: List<AllTracks>, playingId: String?, actions: LibraryActions) {
    val c = actions.collections ?: run { Text("Playlists appear once the library is open.", color = Fx.c.textSecondary, modifier = Modifier.padding(20.dp)); return }
    var refresh by remember { mutableStateOf(0) }
    var open by remember { mutableStateOf<Pair<String, Long?>?>(null) } // name, playlist id (null = a smart list)
    val o = open
    if (o != null) {
        BackHandler { open = null }
        val tracks = remember(o, refresh, all) {
            when {
                o.second != null -> c.tracks(o.second!!, all)
                o.first == "Recently played" -> c.recentlyPlayed(all)
                else -> c.mostPlayed(all)
            }
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { open = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Fx.c.onSurface) }
                Text(o.first, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = { actions.shuffle(tracks) }, enabled = tracks.isNotEmpty()) { Icon(FIcons.Shuffle, "Shuffle", tint = MaterialTheme.colorScheme.primary) }
                IconButton(onClick = { actions.play(tracks, 0) }, enabled = tracks.isNotEmpty()) { Icon(FIcons.Play, "Play", tint = MaterialTheme.colorScheme.primary) }
                if (o.second != null && o.first != com.fidelis.library.Collections.FAVOURITES)
                    IconButton(onClick = { c.delete(o.second!!); open = null; refresh++ }) { Icon(FIcons.Delete, "Delete playlist", tint = Fx.c.textTertiary) }
            }
            if (tracks.isEmpty()) Text(if (o.second == null) "Nothing played yet." else "Empty. Add tracks with a long press in the library.", color = Fx.c.textSecondary, modifier = Modifier.padding(20.dp))
            LazyColumn(Modifier.fillMaxSize()) {
                itemsIndexed(tracks, key = { i, t -> "${t.file_id}#$i" }) { i, t ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { TrackRow(t, t.path == playingId, numbered = false, actions) { actions.play(tracks, i) } }
                        if (o.second != null) IconButton(onClick = { c.removeRecording(o.second!!, t.recording_id); refresh++ }) { Icon(Icons.Default.Close, "Remove from playlist", tint = Fx.c.textTertiary) }
                    }
                }
            }
        }
        return
    }
    val lists = remember(refresh) { c.playlists() }
    var naming by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Row(Modifier.fillMaxWidth().padding(16.dp, 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.OutlinedButton(onClick = { open = "Recently played" to null }, shape = Fx.pill) { Text("Recently played") }
                androidx.compose.material3.OutlinedButton(onClick = { open = "Most played" to null }, shape = Fx.pill) { Text("Most played") }
            }
        }
        items(lists, key = { it.id }) { p ->
            Row(Modifier.fillMaxWidth().clickable { open = p.name to p.id }.padding(20.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (p.favourites) "♥" else "≡", color = if (p.favourites) MaterialTheme.colorScheme.primary else Fx.c.textSecondary, modifier = Modifier.width(28.dp))
                Column(Modifier.weight(1f)) {
                    Text(p.name, style = MaterialTheme.typography.titleMedium)
                    Text("${p.entries} tracks", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                }
            }
        }
        item {
            if (naming) Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text("Playlist name") }, modifier = Modifier.weight(1f))
                TextButton(onClick = { if (name.isNotBlank()) { c.create(name); name = ""; naming = false; refresh++ } }) { Text("Create") }
            } else TextButton(onClick = { naming = true }, modifier = Modifier.padding(8.dp)) { Text("+ New playlist") }
        }
    }
}

/** Placeholder tiles while the library is being read. */
@Composable
private fun SkeletonGrid(label: String) {
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "skeleton")
    val a by pulse.animateFloat(0.35f, 0.7f, androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(900), androidx.compose.animation.core.RepeatMode.Reverse), label = "a")
    val page = Fx.t.spacing.page.dp
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Library", label)
        LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(page, 4.dp, page, 16.dp),
            horizontalArrangement = Arrangement.spacedBy(Fx.t.spacing.gap.dp), verticalArrangement = Arrangement.spacedBy(Fx.t.spacing.gap.dp), userScrollEnabled = false) {
            items(8) {
                Column(Modifier.fxCard(Fx.shape(14)).padding(8.dp)) {
                    Box(Modifier.fillMaxWidth().aspectRatio(1f).background(Fx.c.surfaceRaised.copy(alpha = Fx.c.surfaceRaised.alpha * a), Fx.shape(10)))
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth(0.8f).height(12.dp).background(Fx.c.surfaceRaised.copy(alpha = Fx.c.surfaceRaised.alpha * a), Fx.shape(4)))
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.fillMaxWidth(0.5f).height(10.dp).background(Fx.c.surfaceRaised.copy(alpha = Fx.c.surfaceRaised.alpha * a), Fx.shape(4)))
                }
            }
        }
    }
}
