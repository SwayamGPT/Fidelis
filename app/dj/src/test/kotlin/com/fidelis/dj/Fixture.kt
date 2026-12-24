package com.fidelis.dj

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.analysis.TrackAnalyzer
import com.fidelis.library.Library

/** A library of catalogue rows (no audio needed) with optional analysis features, for DJ tests. */
class Fixture(driver: JdbcSqliteDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY), var now: Long = 400L * Taste.DAY) {
    val lib = Library.open(driver) { now }
    val store = DjStore(lib, { now }, { java.util.TimeZone.getTimeZone("UTC") })
    private var seq = 0L
    private val artists = HashMap<String, Long>()
    private val releases = HashMap<String, Long>()
    private fun exec(sql: String, vararg a: Any?) = lib.driver.execute(null, sql, a.size) { a.forEachIndexed { i, v -> when (v) { null -> bindString(i, null); is Long -> bindLong(i, v); is Int -> bindLong(i, v.toLong()); is Double -> bindDouble(i, v); else -> bindString(i, v.toString()) } } }

    fun add(title: String, artist: String, album: String? = null, genre: String? = null, year: Int? = null, live: Boolean = false,
            features: Features? = null, addedAt: Long = now - 100 * Taste.DAY): Long {
        val id = ++seq
        val a = artists.getOrPut(artist) { val n = artists.size + 1L; exec("INSERT INTO artists(id, name, sort_name, name_key) VALUES (?, ?, ?, ?)", n, artist, artist, artist.lowercase()); n }
        exec("INSERT INTO recordings(id, artist_id, title, title_key, kind, genre, duration_ms) VALUES (?, ?, ?, ?, ?, ?, ?)", id, a, title, title.lowercase(), if (live) "LIVE" else "STUDIO", genre, 200_000L)
        exec("INSERT INTO mastering_variants(id, recording_id, label) VALUES (?, ?, 'unknown')", id, id)
        val rt = album?.let { al ->
            val r = releases.getOrPut("$artist|$al") { val n = releases.size + 1L; exec("INSERT INTO releases(id, artist_id, title, title_key, year) VALUES (?, ?, ?, ?, ?)", n, a, al, al.lowercase(), year); n }
            exec("INSERT INTO release_tracks(id, release_id, position, recording_id) VALUES (?, ?, ?, ?)", id, r, id, id); id
        }
        exec("INSERT INTO audio_files(id, path, variant_id, release_track_id, file_size, modified_at, sample_rate, bits_per_sample, channels, total_samples, scan_state, metadata_source, added_at) VALUES (?, ?, ?, ?, 1, 1, 44100, 16, 2, 1, 'OK', 'TAGS', ?)",
            id, "/m/$id.flac", id, rt, addedAt)
        if (features != null) {
            val key = "pcm:$id"
            exec("INSERT INTO track_analysis(file_id, analysis_key, state, priority, updated_at) VALUES (?, ?, 'DONE', 0, 1)", id, key)
            exec("INSERT INTO audio_features(analysis_key, analysis_version, energy_calibration_version, finalised, bpm, musical_key, mode, energy, brightness, updated_at) VALUES (?, ?, 1, 1, ?, ?, ?, ?, ?, 1)",
                key, TrackAnalyzer.VERSION.toLong(), features.bpm, features.key?.toLong(), features.minor?.let { if (it) "minor" else "major" }, features.energy, features.brightnessHz)
            features.energyFirst?.let { exec("INSERT INTO audio_feature_windows(analysis_key, window_index, start_ms, length_ms, silent, energy, result_json, analysis_version) VALUES (?, 0, 0, 30000, 0, ?, '{}', ?)", key, it, TrackAnalyzer.VERSION.toLong()) }
            features.energyLast?.let { exec("INSERT INTO audio_feature_windows(analysis_key, window_index, start_ms, length_ms, silent, energy, result_json, analysis_version) VALUES (?, 2, 170000, 30000, 0, ?, '{}', ?)", key, it, TrackAnalyzer.VERSION.toLong()) }
        }
        return id
    }

    fun favourite(id: Long) = lib.db.transaction {
        val pid = lib.db.playlistsQueries.playlistByName("Favourites").executeAsOneOrNull()?.id ?: run {
            lib.db.playlistsQueries.insertPlaylist("Favourites", now, now); lib.db.playlistsQueries.lastPlaylistId().executeAsOne() }
        lib.db.playlistsQueries.insertEntry(pid, (lib.db.playlistsQueries.maxPosition(pid).executeAsOne().pos ?: 0) + 1, id, now)
    }

    fun listen(id: Long, at: Long, ended: Ended, ms: Long = 200_000, chosen: ChosenBy = ChosenBy.QUEUE, seeks: Int = 0, hour: Int? = null) {
        val tz = java.util.TimeZone.getTimeZone("UTC")
        val atFixed = if (hour != null) at - (at % Taste.DAY) + hour * 3_600_000L else at
        DjStore(lib, { now }, { tz }).record(id, id, "test", atFixed, ms, 200_000, null, ended, chosen, null, seeks, historyOn = true)
    }

    fun recommender(kind: SessionKind = SessionKind.MIX, seed: Long? = null, controls: Controls = Controls(), hour: Int = 20, session: String = "s1"): Recommender {
        val tracks = store.tracks()
        return Recommender(tracks, store.taste(tracks), now, hour, session, kind, seed, controls)
    }
}
