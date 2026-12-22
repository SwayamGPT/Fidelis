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
    private val lib = Library.open(com.fidelis.desktop.acquire.DesktopAcquisition.openDb(dbFile))
    val collections = Collections(lib)
    @Volatile var all: List<AllTracks> = emptyList(); private set
    @Volatile private var byPath: Map<String, AllTracks> = emptyMap()

    /** Indexes [folder] (new or changed files only); files elsewhere stay, so playlists survive switching folders. */
    @Synchronized fun index(folder: File) {
        runCatching { lib.scan(FileEntries.walk(folder)) }
        refresh()
    }

    @Synchronized fun refresh() {
        all = lib.db.catalogQueries.allTracks().executeAsList()
        byPath = all.associateBy { it.path }
    }

    private fun real(key: String): String? = key.removePrefix("path:").takeIf { key.startsWith("path:") }
        ?.let { runCatching { File(it).toPath().toRealPath().toString() }.getOrNull() }

    fun trackOf(t: DesktopTrack): AllTracks? = real(t.key)?.let { byPath[it] }

    /** The desktop tracks for [tracks], from the albums loaded now (tracks of other folders are skipped). */
    fun desktopTracks(tracks: List<AllTracks>, albums: List<DesktopAlbum>): List<DesktopTrack> {
        val loaded = albums.flatMap { it.tracks }.mapNotNull { t -> real(t.key)?.let { it to t } }.toMap()
        return tracks.mapNotNull { loaded[it.path] }
    }
}
