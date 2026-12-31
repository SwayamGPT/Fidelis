package com.fidelis.desktop.bridge

import com.fidelis.codec.flac.FlacWriter
import com.fidelis.desktop.library.DesktopCollections
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.desktop.library.FolderLibrarySource
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaylistsBridgeTest {
    private val tmp = Files.createTempDirectory("plb").toFile()

    private fun album(name: String, vararg titles: String): File {
        val dir = File(tmp, name).apply { mkdirs() }
        titles.forEachIndexed { i, t -> FlacWriter.write(File(dir, "${i + 1}.flac"), IntArray(4410 * 2) { it % 50 }, 44100, 2, 16,
            mapOf("TITLE" to listOf(t), "ARTIST" to listOf("A"), "ALBUM" to listOf(name), "TRACKNUMBER" to listOf("${i + 1}"))) }
        return dir
    }

    @Test fun playlists_favourites_play_and_export() {
        val one = album("One", "S1", "S2"); val two = album("Two", "T1")
        val dc = DesktopCollections(File(tmp, "c.db"))
        dc.index(one); dc.index(two)
        var loaded = FolderLibrarySource(one).load()
        var played: Pair<List<String>, Int>? = null
        var shuffled: List<String>? = null
        val b = PlaylistsBridge(dc, { loaded }, { t, i -> played = t.map(DesktopTrack::key) to i }, { t -> shuffled = t.map(DesktopTrack::key) })
        val keys = loaded.single().tracks.map { it.key }

        val id = b.create("Mix")
        assertEquals(2, b.add(id, keys))
        val other = FolderLibrarySource(two).load().single().tracks.single()
        b.add(id, listOf(other.key))
        val view = b.open(id, null)
        assertEquals(listOf("S1", "S2", "T1"), view.tracks.map { it.title })
        // T1 is in a folder that is not open: listed, not playable.
        assertEquals(listOf(keys[0], keys[1], null), view.tracks.map { it.key })

        b.play(id, null, 1, shuffle = false)
        assertEquals(keys to 1, played)
        b.play(id, null, 0, shuffle = true)
        assertEquals(keys, shuffled)

        assertFalse(b.isFavourite(keys[0]))
        assertTrue(b.toggleFavourite(keys[0]))
        assertTrue(b.isFavourite(keys[0]))
        val fav = b.list().single { it.favourites }
        assertFailsWith<IllegalArgumentException> { b.delete(fav.id) }

        val m3u = File(tmp, "mix.m3u8")
        assertEquals("mix.m3u8", b.export(id, null, m3u.path))
        assertTrue(m3u.readText().startsWith("#EXTM3U\n#PLAYLIST:Mix"))

        b.remove(id, b.open(id, null).tracks.first().recordingId)
        assertEquals(listOf("S2", "T1"), b.open(id, null).tracks.map { it.title })
        b.delete(id)
        assertTrue(b.list().none { it.id == id })

        // With the other folder open, nothing of the first plays.
        loaded = FolderLibrarySource(two).load()
        val f = b.open(fav.id, null)
        assertNull(f.tracks.single().key)
        assertFailsWith<IllegalStateException> { b.play(fav.id, null, 0, false) }
    }
}
