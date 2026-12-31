package com.fidelis.desktop.library

import com.fidelis.library.Collections
import com.fidelis.library.FileEntries
import com.fidelis.library.Library
import com.fidelis.library.db.AllTracks
import java.io.File

/**
 * Playlists, Favourites and history on Windows: a small library database of the folder library
 * (paths as keys), so the shared [Collections] works the same as on the phone.
 */
class DesktopCollections(dbFile: File) {
    val lib = Library.open(com.fidelis.desktop.acquire.DesktopAcquisition.openDb(dbFile))
    val collections = Collections(lib)
    @Volatile var all: List<AllTracks> = emptyList(); private set
    @Volatile private var byPath: Map<String, AllTracks> = emptyMap()

    /** Indexes [folder] (new or changed files only); files elsewhere stay, so playlists survive switching folders. */
    @Synchronized fun index(folder: File) {
        // Only this folder's files can go missing: tracks of other folders stay, so their playlist entries do too.
        runCatching {
            val root = folder.toPath().toRealPath().toString().let { if (it.endsWith(File.separator)) it else it + File.separator }
            lib.scan(FileEntries.walk(folder), missingUnder = root)
        }
        refresh()
    }

    @Synchronized fun refresh() {
        all = lib.db.catalogQueries.allTracks().executeAsList()
        byPath = all.associateBy { it.path }
    }

    private fun real(key: String): String? = key.removePrefix("path:").takeIf { key.startsWith("path:") }
        ?.let { runCatching { File(it).toPath().toRealPath().toString() }.getOrNull() }

    fun trackOf(t: DesktopTrack): AllTracks? = real(t.key)?.let { byPath[it] }
    /** The library row for a queue key ("path:…"). */
    fun trackOfKey(key: String): AllTracks? = real(key)?.let { byPath[it] }
    /** A library row as a playable desktop track (for DJ sessions, which may reach outside the loaded albums). */
    fun desktopTrack(t: AllTracks): DesktopTrack = DesktopTrack("path:${t.path}", t.title, t.artist_name, t.album ?: "", t.disc?.toInt() ?: 1, t.position?.toInt() ?: 0,
        if (t.sample_rate > 0) t.total_samples * 1000 / t.sample_rate else 0, "${t.bits_per_sample}/${t.sample_rate / 1000.0}".removeSuffix(".0"), t.codec) {
        com.fidelis.codec.flac.ChannelSource.open(File(t.path)) }

    /** The desktop tracks for [tracks], from the albums loaded now (tracks of other folders are skipped). */
    fun desktopTracks(tracks: List<AllTracks>, albums: List<DesktopAlbum>): List<DesktopTrack> {
        val loaded = albums.flatMap { it.tracks }.mapNotNull { t -> real(t.key)?.let { it to t } }.toMap()
        return tracks.mapNotNull { loaded[it.path] }
    }
}
