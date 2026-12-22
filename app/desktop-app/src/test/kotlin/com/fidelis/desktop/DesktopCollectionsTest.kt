package com.fidelis.desktop

import com.fidelis.codec.flac.FlacWriter
import com.fidelis.desktop.library.DesktopCollections
import com.fidelis.desktop.library.FolderLibrarySource
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopCollectionsTest {
    @Test fun folderTracksMapToPlaylistsAndFavourites() {
        val dir = Files.createTempDirectory("dcoll").toFile()
        for (i in 1..2) FlacWriter.write(File(dir, "$i.flac"), IntArray(4410 * 2) { it % 50 }, 44100, 2, 16,
            mapOf("TITLE" to listOf("S$i"), "ARTIST" to listOf("A"), "ALBUM" to listOf("Al"), "TRACKNUMBER" to listOf("$i")))
        val albums = FolderLibrarySource(dir).load()
        val dc = DesktopCollections(File(Files.createTempDirectory("db").toFile(), "c.db"))
        dc.index(dir)
        val t = albums.single().tracks
        val a0 = dc.trackOf(t[0])!!
        assertTrue(dc.collections.toggleFavourite(a0))
        val fav = dc.collections.playlists().first()
        assertEquals(listOf(t[0].key), dc.desktopTracks(dc.collections.tracks(fav.id, dc.all), albums).map { it.key })
        val p = dc.collections.create("Mix"); dc.collections.add(p, t.mapNotNull { dc.trackOf(it) })
        assertEquals(2, dc.desktopTracks(dc.collections.tracks(p, dc.all), albums).size)
    }
}
