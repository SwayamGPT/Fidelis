package com.fidelis.desktop.bridge

import com.fidelis.desktop.library.DesktopAlbum
import com.fidelis.desktop.library.DesktopCollections
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.library.Collections
import com.fidelis.library.PlaylistInfo
import com.fidelis.library.db.AllTracks
import java.io.File

/** A playlist (or Recently played / Most played) as the Windows front end shows it. */
data class PlaylistView(
    /** Null for Recently played and Most played (built from history, not editable). */
    val id: Long?,
    val name: String,
    val favourites: Boolean,
    val tracks: List<PlaylistTrack>,
)

/** One entry; [key] is the playable track's key when it is in the albums loaded now, else null. */
data class PlaylistTrack(val recordingId: Long, val title: String, val artist: String, val key: String?)

/**
 * Favourites, history and playlists over [dc], as the old Playlists page did it: entries are matched to the
 * [albums] loaded now; those in another folder are listed but cannot play until that folder is open.
 */
class PlaylistsBridge(
    private val dc: DesktopCollections,
    private val albums: () -> List<DesktopAlbum>,
    private val playQueue: (List<DesktopTrack>, Int) -> Unit,
    private val shufflePlay: (List<DesktopTrack>) -> Unit,
    /** The streamed song playing now with this key, if any (it is saved before it can join a playlist). */
    private val streamed: (String) -> com.fidelis.playback.QueueItem? = { null },
    /** Saves a streamed song, liking it or adding it to a playlist once imported; returns what to tell the user. */
    private val saveStream: (com.fidelis.playback.QueueItem, Boolean, Long?) -> String = { _, _, _ -> error("saving is not available") },
) {
    private val c get() = dc.collections

    fun list(): List<PlaylistInfo> = c.playlists()

    /** [id] a playlist, or [kind] "recent" or "most". */
    fun open(id: Long?, kind: String?): PlaylistView {
        val (name, rows) = rows(id, kind)
        val playable = playable(rows)
        return PlaylistView(id, name, name == Collections.FAVOURITES,
            rows.map { t -> PlaylistTrack(t.recording_id, t.title, t.artist_name, playable[t.file_id]?.key) })
    }

    /** Plays the playable entries from entry [index] (or shuffled). */
    fun play(id: Long?, kind: String?, index: Int, shuffle: Boolean) {
        val (_, rows) = rows(id, kind)
        val playable = playable(rows)
        val tracks = rows.mapNotNull { playable[it.file_id] }.ifEmpty { error("nothing in this list is in the folder open now") }
        if (shuffle) shufflePlay(tracks)
        else playQueue(tracks, rows.getOrNull(index)?.let { r -> tracks.indexOfFirst { it == playable[r.file_id] } }?.coerceAtLeast(0) ?: 0)
    }

    fun create(name: String): Long { require(name.isNotBlank()) { "a playlist needs a name" }; return c.create(name) }
    fun delete(id: Long) { require(c.playlists().firstOrNull { it.id == id }?.favourites != true) { "Favourites cannot be deleted" }; c.delete(id) }
    fun remove(id: Long, recording: Long) = c.removeRecording(id, recording)

    /** Adds library or queue tracks (by key) to playlist [id]; returns how many were added. */
    fun add(id: Long, keys: List<String>): Int {
        dc.refresh()
        val rows = keys.mapNotNull { dc.trackOfKey(it) }
        // Streamed songs are saved first and join the playlist once imported.
        val saving = keys.filter { dc.trackOfKey(it) == null }.mapNotNull(streamed)
        saving.forEach { saveStream(it, false, id) }
        if (rows.isEmpty() && saving.isEmpty()) error("those tracks are not in the library index yet")
        if (rows.isNotEmpty()) c.add(id, rows)
        return rows.size + saving.size
    }

    fun isFavourite(key: String): Boolean = dc.trackOfKey(key)?.let { c.isFavourite(it) } ?: false
    fun toggleFavourite(key: String): Boolean {
        dc.refresh()
        dc.trackOfKey(key)?.let { return c.toggleFavourite(it) }
        // A streamed song: liking it saves it, and it joins Favourites once imported.
        val item = streamed(key) ?: error("this track is not in the library index yet")
        saveStream(item, true, null)
        return true
    }

    /** Writes the list as M3U8 to [path]; returns the file name. */
    fun export(id: Long?, kind: String?, path: String): String {
        val (name, rows) = rows(id, kind)
        val f = File(path)
        f.writeText(c.m3u8(name, rows))
        return f.name
    }

    private fun rows(id: Long?, kind: String?): Pair<String, List<AllTracks>> {
        dc.refresh()
        return when {
            id != null -> (c.playlists().firstOrNull { it.id == id }?.name ?: error("no playlist $id")) to c.tracks(id, dc.all)
            kind == "recent" -> "Recently played" to c.recentlyPlayed(dc.all)
            kind == "most" -> "Most played" to c.mostPlayed(dc.all)
            else -> error("missing \"id\" or \"kind\"")
        }
    }

    /** file_id → the loaded desktop track for it. */
    private fun playable(rows: List<AllTracks>): Map<Long, DesktopTrack> {
        val tracks = dc.desktopTracks(rows, albums())
        return tracks.mapNotNull { t -> dc.trackOf(t)?.let { it.file_id to t } }.toMap()
    }
}
