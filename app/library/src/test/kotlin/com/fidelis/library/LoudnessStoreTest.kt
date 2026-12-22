package com.fidelis.library

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.FlacWriter
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoudnessStoreTest {
    private fun tone(f: File, dbfs: Double, title: String, track: Int) {
        val n = 48000 * 6
        val amp = 10.0.pow(dbfs / 20) * 32767
        val pcm = IntArray(n * 2) { (amp * sin(2 * PI * 1000 * (it / 2) / 48000)).toInt() }
        FlacWriter.write(f, pcm, 48000, 2, 16, mapOf("TITLE" to listOf(title), "ARTIST" to listOf("A"), "ALBUM" to listOf("Al"), "TRACKNUMBER" to listOf("$track")))
    }

    @Test fun measuresStoresAndGivesTrackAndAlbumGain() {
        val dir = Files.createTempDirectory("loud").toFile()
        tone(File(dir, "1.flac"), -20.0, "one", 1); tone(File(dir, "2.flac"), -30.0, "two", 2)
        val lib = Library.open(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
        lib.scan(FileEntries.walk(dir))
        val paths = lib.db.catalogQueries.allTracks().executeAsList().map { it.path }
        assertNull(lib.loudnessGain(paths[0], album = false), "not measured yet")
        assertEquals(2, lib.scanLoudness(10) { ChannelSource.open(File(it.path)) })
        assertEquals(0, lib.scanLoudness(10) { ChannelSource.open(File(it.path)) }, "measured once")
        val g1 = lib.loudnessGain(paths.first { it.endsWith("1.flac") }, album = false)!!
        val g2 = lib.loudnessGain(paths.first { it.endsWith("2.flac") }, album = false)!!
        assertEquals(10.0, g2 - g1, 0.2, "track gain follows each track's loudness")
        val a1 = lib.loudnessGain(paths.first { it.endsWith("1.flac") }, album = true)!!
        val a2 = lib.loudnessGain(paths.first { it.endsWith("2.flac") }, album = true)!!
        assertEquals(a1, a2, 1e-9, "album gain is the same for the whole album")
        assertTrue(a1 in g1..g2)
    }

    @Test fun aVersion2LibraryMigratesToTheLoudnessTable() {
        val file = Files.createTempFile("v2", ".db").toFile()
        JdbcSqliteDriver("jdbc:sqlite:${file.path}").use { d ->
            com.fidelis.library.db.LibraryDatabase.Schema.create(d)
            d.execute(null, "DROP TABLE loudness", 0)
            d.execute(null, "DROP TABLE tag_rewrites", 0)      // added in v4
            d.execute(null, "PRAGMA user_version = 2", 0)
        }
        val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${file.path}"))
        assertEquals(0, lib.scanLoudness(10) { error("no files") }, "the loudness table exists after opening")
        lib.driver.close()
    }
}
