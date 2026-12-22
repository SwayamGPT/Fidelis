package com.fidelis.library

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.codec.flac.FlacWriter
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CollectionsTest {
    @Test fun playlistsFavouritesAndHistory() {
        val dir = Files.createTempDirectory("coll").toFile()
        for (i in 1..3) FlacWriter.write(File(dir, "$i.flac"), IntArray(4410 * 2) { it % 100 }, 44100, 2, 16,
            mapOf("TITLE" to listOf("Song $i"), "ARTIST" to listOf("A"), "ALBUM" to listOf("Al"), "TRACKNUMBER" to listOf("$i")))
        val lib = Library.open(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
        lib.scan(FileEntries.walk(dir))
        val all = lib.db.catalogQueries.allTracks().executeAsList()
        var now = 1000L
        val c = Collections(lib) { now++ }
        val id = c.create("Road trip")
        c.add(id, listOf(all[2], all[0]))
        c.add(id, listOf(all[0])) // already there
        assertEquals(listOf(all[2].title, all[0].title), c.tracks(id, all).map { it.title })
        c.setOrder(id, listOf(all[0].recording_id, all[2].recording_id))
        assertEquals(listOf(all[0].title, all[2].title), c.tracks(id, all).map { it.title })
        assertTrue(c.toggleFavourite(all[1])); assertTrue(c.isFavourite(all[1]))
        assertEquals(Collections.FAVOURITES, c.playlists().first().name)
        assertFalse(c.toggleFavourite(all[1])); assertFalse(c.isFavourite(all[1]))
        c.recordPlay(all[0], "phone", 60_000, "DIRECT_USB"); c.recordPlay(all[2], "phone", 60_000, null); c.recordPlay(all[0], "phone", 60_000, null)
        assertEquals(listOf(all[0].title, all[2].title), c.recentlyPlayed(all).map { it.title })
        assertEquals(all[0].title, c.mostPlayed(all).first().title)
        assertTrue(c.m3u8("Road trip", c.tracks(id, all)).startsWith("#EXTM3U"))
        c.delete(id); assertEquals(listOf(Collections.FAVOURITES), c.playlists().map { it.name })
    }
}
