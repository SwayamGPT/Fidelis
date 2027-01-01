package com.fidelis.acquisition

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.hub.api.CandidateDto
import com.fidelis.hub.api.DownloadDto
import com.fidelis.library.Library
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SaveIntentsTest {
    private val dir = createTempDirectory("saves").toFile()
    private val lib = Library.open(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
    private fun exec(sql: String, vararg a: Any?) = lib.driver.execute(null, sql, a.size) {
        a.forEachIndexed { i, v -> when (v) { is Long -> bindLong(i, v); is Int -> bindLong(i, v.toLong()); else -> bindString(i, v?.toString()) } }
    }

    /** A library recording whose file is at [path]. */
    private fun track(id: Long, path: String) {
        exec("INSERT INTO artists(id, name, sort_name, name_key) VALUES (?, 'A', 'A', 'a')", id)
        exec("INSERT INTO recordings(id, artist_id, title, title_key, kind, duration_ms) VALUES (?, ?, 'Song', 'song', 'STUDIO', 1000)", id, id)
        exec("INSERT INTO mastering_variants(id, recording_id, label) VALUES (?, ?, 'unknown')", id, id)
        exec("INSERT INTO audio_files(id, path, variant_id, file_size, modified_at, sample_rate, bits_per_sample, channels, total_samples, scan_state, metadata_source, added_at) VALUES (?, ?, ?, 1, 1, 44100, 16, 2, 1, 'OK', 'TAGS', 1)", id, path, id)
    }

    private fun download(id: String, state: String, path: String, size: Long, error: String? = null) =
        DownloadDto(id, state, "A", "Song", null, error, 1, listOf(CandidateDto("c0", "user", path, size, 1.0)), 1, 2)

    private fun intent(path: String, size: Long = 100, fav: Boolean = false, lists: Set<Long> = emptySet()) =
        SaveIntents.Intent(path, size, "Song", "A", fav, lists)

    @Test fun a_saved_stream_joins_favourites_and_a_playlist_once_imported() {
        track(1, "/music/A/Song.flac")
        lib.db.playlistsQueries.insertPlaylist("Road trip", 1, 1)
        val road = lib.db.playlistsQueries.lastPlaylistId().executeAsOne()
        val s = SaveIntents(lib, File(dir, "a.json"))
        s.add(intent("@@user\\Music\\Song.flac", fav = true))
        s.add(intent("@@user\\Music\\Song.flac", lists = setOf(road)))
        assertEquals(1, s.pending().size, "two wishes for one song are merged")

        assertTrue(s.reconcile(listOf(download("d1", States.DOWNLOADING, "@@user\\Music\\Song.flac", 100))) { null }.isEmpty())
        assertEquals(1, s.pending().size, "still downloading: kept")

        val said = s.reconcile(listOf(download("d1", States.AVAILABLE, "@@user\\Music\\Song.flac", 100))) { "/music/A/Song.flac" }
        assertEquals(listOf("Saved Song and added it to Favourites, Road trip"), said)
        assertTrue(s.pending().isEmpty())
        val fav = lib.db.playlistsQueries.playlistByName("Favourites").executeAsOne().id
        assertEquals(listOf(1L), lib.db.playlistsQueries.entriesOf(fav).executeAsList().map { it.recording_id })
        assertEquals(listOf(1L), lib.db.playlistsQueries.entriesOf(road).executeAsList().map { it.recording_id })
        // Applying again never adds a duplicate.
        s.apply(1, intent("x", fav = true, lists = setOf(road)))
        assertEquals(1, lib.db.playlistsQueries.entriesOf(road).executeAsList().size)
    }

    @Test fun a_failed_download_drops_its_wish_and_another_source_does_not_match() {
        val s = SaveIntents(lib, File(dir, "b.json"))
        s.add(intent("t/Album/01.flac", size = 5))
        assertTrue(s.reconcile(listOf(download("d1", States.AVAILABLE, "t/Album/01.flac", 6))) { "/x" }.isEmpty(), "another size: not this song")
        val said = s.reconcile(listOf(download("d2", States.FAILED, "t/Album/01.flac", 5, error = "peer left")))
        assertEquals(listOf("Could not save Song: peer left"), said)
        assertTrue(s.pending().isEmpty())
    }

    @Test fun wishes_survive_a_restart() {
        val f = File(dir, "c.json")
        SaveIntents(lib, f).add(intent("p", lists = setOf(7)))
        assertEquals(setOf(7L), SaveIntents(lib, f).pending().single().playlists)
    }
}
