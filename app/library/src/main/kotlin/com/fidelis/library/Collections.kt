package com.fidelis.library

import com.fidelis.library.db.AllTracks

/** A playlist as the apps show it. */
data class PlaylistInfo(val id: Long, val name: String, val entries: Long, val favourites: Boolean)

/**
 * Playlists, favourites and listening history on top of the library database. Entries point at
 * recordings (not files), so a playlist survives re-imports and better copies of a track.
 */
class Collections(private val lib: Library, private val clock: () -> Long = System::currentTimeMillis) {
    private val q get() = lib.db.playlistsQueries

    companion object { const val FAVOURITES = "Favourites" }

    fun playlists(): List<PlaylistInfo> = q.allPlaylists().executeAsList()
        .map { PlaylistInfo(it.id, it.name, it.entries, it.name == FAVOURITES) }
        .sortedWith(compareBy({ !it.favourites }, { it.name.lowercase() }))

    fun create(name: String): Long = lib.db.transactionWithResult {
        val now = clock()
        q.insertPlaylist(name.trim().ifEmpty { "Playlist" }, now, now)
        q.lastPlaylistId().executeAsOne()
    }

    fun rename(id: Long, name: String) = q.renamePlaylist(name.trim(), clock(), id)
    fun delete(id: Long) = q.deletePlaylist(id)

    private fun favouritesId(): Long = q.playlistByName(FAVOURITES).executeAsOneOrNull()?.id ?: create(FAVOURITES)

    /** Appends [tracks] (their recordings) to playlist [id], skipping ones already in it. */
    fun add(id: Long, tracks: List<AllTracks>) = lib.db.transaction {
        var pos = (q.maxPosition(id).executeAsOneOrNull()?.pos ?: -1L) + 1
        for (t in tracks) {
            if (q.containsRecording(id, t.recording_id).executeAsOne() > 0) continue
            q.insertEntry(id, pos++, t.recording_id, clock())
        }
        q.touchPlaylist(clock(), id)
    }

    /** Rewrites the playlist in [recordings] order (remove and reorder). */
    fun setOrder(id: Long, recordings: List<Long>) = lib.db.transaction {
        q.deleteEntries(id)
        recordings.forEachIndexed { i, r -> q.insertEntry(id, i.toLong(), r, clock()) }
        q.touchPlaylist(clock(), id)
    }

    fun removeRecording(id: Long, recording: Long) { q.deleteRecording(id, recording); q.touchPlaylist(clock(), id) }

    /** The playlist's tracks, resolved to files in the library (missing recordings are skipped). */
    fun tracks(id: Long, all: List<AllTracks>): List<AllTracks> {
        val byRec = all.groupBy { it.recording_id }.mapValues { (_, ts) -> ts.maxBy { it.bits_per_sample * 1_000_000L + it.sample_rate } }
        return q.entriesOf(id).executeAsList().mapNotNull { byRec[it.recording_id] }
    }

    fun isFavourite(t: AllTracks): Boolean =
        q.playlistByName(FAVOURITES).executeAsOneOrNull()?.let { q.containsRecording(it.id, t.recording_id).executeAsOne() > 0 } ?: false

    /** Toggles [t] in Favourites; returns the new state. */
    fun toggleFavourite(t: AllTracks): Boolean {
        val id = favouritesId()
        return if (q.containsRecording(id, t.recording_id).executeAsOne() > 0) { removeRecording(id, t.recording_id); false }
        else { add(id, listOf(t)); true }
    }

    /** Records that [t] played (called once a track has played for a while). */
    fun recordPlay(t: AllTracks, device: String, msPlayed: Long, outputMode: String?) =
        q.recordPlay(t.recording_id, t.file_id, device, clock(), msPlayed, outputMode)

    fun recentlyPlayed(all: List<AllTracks>, limit: Long = 50): List<AllTracks> {
        val byRec = all.groupBy { it.recording_id }.mapValues { it.value.first() }
        return q.recentRecordings(limit).executeAsList().mapNotNull { byRec[it.recording_id] }
    }

    fun mostPlayed(all: List<AllTracks>, limit: Long = 50): List<AllTracks> {
        val byRec = all.groupBy { it.recording_id }.mapValues { it.value.first() }
        return q.playCounts(limit).executeAsList().mapNotNull { byRec[it.recording_id] }
    }

    /** M3U8 text for [tracks] (paths as stored: file paths, or content URIs on Android). */
    fun m3u8(name: String, tracks: List<AllTracks>): String = buildString {
        append("#EXTM3U\n#PLAYLIST:").append(name).append('\n')
        for (t in tracks) append("#EXTINF:").append((t.total_samples * 1000 / maxOf(1, t.sample_rate)) / 1000).append(',')
            .append(t.artist_name).append(" - ").append(t.title).append('\n').append(t.path).append('\n')
    }
}
