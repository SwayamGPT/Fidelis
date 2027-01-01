package com.fidelis.dj

import com.fidelis.analysis.MiniJson
import com.fidelis.analysis.TrackAnalyzer
import com.fidelis.library.Library
import java.util.TimeZone

/**
 * The DJ's data (spec §9, §10, C14): the library as tracks with current features, history with its signals,
 * favourites, retention and roll-ups, forgetting, and sessions. Everything stays on the device.
 */
class DjStore(val lib: Library, private val clock: () -> Long = System::currentTimeMillis, private val zone: () -> TimeZone = TimeZone::getDefault) {
    private val q get() = lib.db.djQueries

    /** Playable recordings; features only when analysed with the current versions (otherwise unknown, C10). */
    fun tracks(calibrationVersion: Long = 1): List<DjTrack> = q.djLibrary().executeAsList().map { r ->
        val current = r.analysis_version == TrackAnalyzer.VERSION.toLong() && r.energy_calibration_version == calibrationVersion
        DjTrack(r.recording_id, r.file_id!!, r.title, r.artist_id, r.artist_name, r.genre?.takeIf { it.isNotBlank() }, r.kind == "LIVE",
            r.release_id, r.album, r.year?.toInt(), r.added_at, r.duration_ms,
            if (!current || r.analysis_key == null) null else Features(r.bpm, r.musical_key?.toInt(), r.mode?.let { it == "minor" }, r.energy,
                r.energy_first, r.energy_last, r.brightness))
    }

    fun history(): List<Listen> = q.djHistory().executeAsList().map { h ->
        Listen(h.recording_id, h.artist_id, h.played_at, h.ms_played, h.duration_ms, h.ended?.let { runCatching { Ended.valueOf(it) }.getOrNull() },
            h.chosen_by?.let { runCatching { ChosenBy.valueOf(it) }.getOrNull() }, h.seeks.toInt(), h.replay != 0L, h.local_hour?.toInt())
    }

    fun favourites(): Set<Long> = q.djFavourites().executeAsList().toSet()

    fun rollups(): Map<Long, Pair<Double, Long?>> = q.rollupTracks().executeAsList().associate { it.recording_id to (it.affinity_long to it.last_played) }

    fun taste(tracks: List<DjTrack> = tracks()): Taste = Taste.build(tracks.associateBy { it.recordingId }, history(), favourites(), clock(), rollups())

    /**
     * An autoplay run seeded by the last songs of the queue ([seeds], oldest first, by recording) that never picks
     * anything in [queued]. Seeds outside the library are ignored; with none left it follows the user's taste.
     */
    fun autoplay(seeds: List<Long>, queued: Collection<Long>, runId: String, hour: Int): Autoplay {
        val tracks = tracks(); val byId = tracks.associateBy { it.recordingId }
        val history = history()
        val taste = Taste.build(byId, history, favourites(), clock(), rollups())
        return Autoplay(tracks, taste, CoListen.build(history, clock()), seeds.mapNotNull { byId[it] }, queued, clock(), hour, runId)
    }

    // ---- recording (spec §9) ----------------------------------------------------------------------

    /** Records one finished listen. Nothing is recorded while listening history is off (C14). */
    fun record(recordingId: Long, fileId: Long?, device: String, startedAt: Long, msPlayed: Long, durationMs: Long?, outputMode: String?,
               ended: Ended, chosenBy: ChosenBy, context: String?, seeks: Int, historyOn: Boolean) {
        if (!historyOn) return
        val prev = lib.db.playlistsQueries.lastPlay().executeAsOneOrNull()
        // A replay: the same recording again right after it finished.
        val replay = prev != null && prev.recording_id == recordingId && prev.ended == Ended.COMPLETED_NATURAL.name && startedAt - prev.played_at < (prev.ms_played + 10 * 60_000)
        val cal = java.util.Calendar.getInstance(zone()).apply { timeInMillis = startedAt }
        lib.db.playlistsQueries.recordListen(recordingId, fileId, device, startedAt, msPlayed, outputMode, ended.name, chosenBy.name, context,
            seeks.toLong(), if (replay) 1 else 0, cal.get(java.util.Calendar.HOUR_OF_DAY).toLong(), durationMs)
    }

    // ---- retention and forgetting (C14) --------------------------------------------------------------

    /**
     * Keeps raw events for [keepMs] (null = forever). Older events are rolled up (per-track plays,
     * completions, skips, last played and their long-term affinity; per-artist totals), then deleted.
     */
    fun applyRetention(keepMs: Long?): Int {
        if (keepMs == null) return 0
        val cut = clock() - keepMs
        val old = lib.db.playlistsQueries.historyBefore(cut).executeAsList()
        if (old.isEmpty()) return 0
        lib.db.transaction {
            val now = clock()
            for ((rec, ls) in old.groupBy { it.recording_id }) {
                val listens = ls.map { h -> Listen(h.recording_id, null, h.played_at, h.ms_played, h.duration_ms, h.ended?.let { runCatching { Ended.valueOf(it) }.getOrNull() }, null, h.seeks.toInt(), h.replay != 0L, null) }
                val aff = listens.sumOf { (Feedback.weight(it) ?: 0.0) * Math.pow(0.5, (now - it.playedAt).toDouble() / (365.0 * Taste.DAY)) }
                q.upsertRollupTrack(rec, ls.size.toLong(), listens.count { it.ended == Ended.COMPLETED_NATURAL }.toLong(), listens.count { it.ended == Ended.SKIPPED }.toLong(),
                    ls.maxOf { it.played_at }, aff)
                q.recordingArtist(rec).executeAsOneOrNull()?.let { a ->
                    q.upsertRollupArtist(a, ls.size.toLong(), listens.count { it.ended == Ended.COMPLETED_NATURAL }.toLong(), listens.count { it.ended == Ended.SKIPPED }.toLong())
                }
            }
            lib.db.playlistsQueries.deleteHistoryBefore(cut)
        }
        return old.size
    }

    /** Forget listening history: events, roll-ups, the taste profile and DJ sessions. Analysis is kept (it is not history). */
    fun forgetHistory() = lib.db.transaction {
        lib.db.playlistsQueries.deleteAllHistory(); q.deleteRollups(); q.deleteArtistRollups(); q.deleteTaste(); q.deleteSessionTracks(); q.deleteSessions()
    }

    fun clearSessions() = lib.db.transaction { q.deleteSessionTracks(); q.deleteSessions() }

    /**
     * Makes deletions final on disk: checkpoints the WAL (truncating it) and VACUUMs, so deleted rows do not
     * linger in free pages or the journal (C14: deletion is checked on the files, not the UI).
     */
    fun compact() {
        runCatching { lib.driver.execute(null, "PRAGMA wal_checkpoint(TRUNCATE)", 0) }
        lib.driver.execute(null, "VACUUM", 0)
        runCatching { lib.driver.execute(null, "PRAGMA wal_checkpoint(TRUNCATE)", 0) }
    }

    // ---- sessions ---------------------------------------------------------------------------------------

    fun saveSession(r: Recommender) = q.insertSession(r.sessionId, r.kind.name, r.seed?.toString(),
        MiniJson.write(mapOf("exploratory" to r.controls.exploratory, "energetic" to r.controls.energetic, "varied" to r.controls.varied)),
        Recommender.WEIGHTS_VERSION.toLong(), clock())

    fun savePicks(sessionId: String, picks: List<Pick>) = lib.db.transaction {
        for (p in picks) q.insertSessionTrack(sessionId, p.position.toLong(), p.segment.toLong(), p.track.recordingId, p.score,
            MiniJson.write(p.reasons.map { mapOf("code" to it.code, "text" to it.text) }))
    }

    fun feedback(sessionId: String, position: Int, ended: Ended) = q.setSessionFeedback(ended.name, sessionId, position.toLong())
    fun endSession(sessionId: String) = q.endSession(clock(), sessionId)
}

/**
 * Turns the player's events into listens with their signals (spec §9). The apps call [started] when a track
 * becomes audible and [finished] when it stops being so; [sought] for each user seek.
 */
class ListenTracker(private val store: DjStore, private val device: String, private val historyOn: () -> Boolean, private val clock: () -> Long = System::currentTimeMillis) {
    private class Current(val recordingId: Long, val fileId: Long?, val durationMs: Long?, val chosenBy: ChosenBy, val context: String?, val startedAt: Long, val outputMode: String?) {
        var seeks = 0; var soughtForward = 0L
    }
    @Volatile private var cur: Current? = null

    @Synchronized fun started(recordingId: Long, fileId: Long?, durationMs: Long?, chosenBy: ChosenBy, context: String?, outputMode: String?) {
        cur = Current(recordingId, fileId, durationMs, chosenBy, context, clock(), outputMode)
    }

    @Synchronized fun sought(fromMs: Long, toMs: Long) { cur?.let { it.seeks++; if (toMs > fromMs) it.soughtForward += toMs - fromMs } }

    /**
     * The listen ended. [reason]: COMPLETED_NATURAL (played to its end), SKIPPED (next, previous, jump),
     * STOPPED_BY_USER, INTERRUPTED (output removed, focus, a call, the app closed), ERROR. A track that played
     * to its end after the user sought forward over a quarter of it is SOUGHT_AWAY.
     */
    @Synchronized fun finished(reason: Ended, positionMs: Long) {
        val c = cur ?: return
        cur = null
        // Long.MAX_VALUE: it played to its end (the player's last position report can lag behind the end).
        val position = if (positionMs == Long.MAX_VALUE) (c.durationMs ?: (clock() - c.startedAt)) else positionMs
        val ms = (position - c.soughtForward).coerceAtLeast(0)
        val ended = if (reason == Ended.COMPLETED_NATURAL && c.durationMs != null && c.soughtForward > c.durationMs / 4) Ended.SOUGHT_AWAY else reason
        runCatching { store.record(c.recordingId, c.fileId, device, c.startedAt, ms, c.durationMs, c.outputMode, ended, c.chosenBy, c.context, c.seeks, historyOn()) }
    }
}
