package com.fidelis.dj

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Gate 8: history signals, retention, forgetting (checked on the database files), the replay harness. */
class PrivacyTest {
    private fun count(x: Fixture, sql: String) = x.lib.driver.executeQuery(null, sql, { c -> c.next(); app.cash.sqldelight.db.QueryResult.Value(c.getLong(0)!!) }, 0).value

    @Test fun forgetting_history_leaves_no_trace_in_the_database_files_and_keeps_analysis() {
        val dir = createTempDirectory("dj-privacy").toFile()
        val db = File(dir, "library.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${db.path}")
        driver.execute(null, "PRAGMA journal_mode=WAL", 0)
        val x = Fixture(driver)
        val a = x.add("Song", "Ann", features = Features(120.0, 0, false, 50.0, 50.0, 50.0, 2000.0))
        val marker = "MARKER-7f3a91"
        repeat(30) { x.store.record(a, a, "phone", x.now - it * 3_600_000L, 200_000, 200_000, null, Ended.COMPLETED_NATURAL, ChosenBy.USER, "playlist:$marker", 0, historyOn = true) }
        val r = x.recommender(session = "SESSION-$marker")
        x.store.saveSession(r); x.store.savePicks(r.sessionId, r.nextSegment())
        x.lib.db.djQueries.upsertTaste("genre", "taste-$marker", "recent", 1.0, x.now)
        x.lib.db.djQueries.upsertRollupTrack(a, 1, 1, 0, x.now, 1.0)
        fun onDisk(): Boolean = dir.listFiles()!!.any { f -> f.readBytes().let { b -> String(b, Charsets.ISO_8859_1).contains(marker) } }
        assertTrue(onDisk(), "the marker is on disk before forgetting")
        x.store.forgetHistory()
        x.store.compact()
        for (t in listOf("playback_history", "history_rollup_tracks", "history_rollup_artists", "taste_profile", "dj_sessions", "dj_session_tracks")) assertEquals(0L, count(x, "SELECT count(*) FROM $t"), t)
        assertFalse(onDisk(), "no trace in ${dir.listFiles()!!.map { it.name }} (database, WAL, SHM)")
        assertEquals(1L, count(x, "SELECT count(*) FROM audio_features"), "analysis is not history: kept")
        driver.close()
    }

    @Test fun with_history_off_nothing_is_recorded_and_the_dj_runs_from_metadata() {
        val x = Fixture()
        val a = x.add("A", "Ann", genre = "jazz"); x.add("B", "Bob", genre = "rock")
        val t = ListenTracker(x.store, "phone", historyOn = { false }, clock = { x.now })
        t.started(a, a, 200_000, ChosenBy.USER, null, null); t.finished(Ended.COMPLETED_NATURAL, 200_000)
        assertEquals(0L, count(x, "SELECT count(*) FROM playback_history"))
        val r = x.recommender(kind = SessionKind.DISCOVERY)
        assertEquals(2, r.nextSegment().size, "cold-start mode")
    }

    @Test fun the_tracker_classifies_how_listens_end() {
        val x = Fixture()
        val a = x.add("A", "Ann")
        val t = ListenTracker(x.store, "phone", historyOn = { true }, clock = { x.now })
        t.started(a, a, 200_000, ChosenBy.USER, "album:1", "BIT_PERFECT"); t.finished(Ended.COMPLETED_NATURAL, 200_000)
        t.started(a, a, 200_000, ChosenBy.QUEUE, null, null); t.sought(10_000, 150_000); t.finished(Ended.COMPLETED_NATURAL, 200_000)
        t.started(a, a, 200_000, ChosenBy.SHUFFLE, null, null); t.finished(Ended.SKIPPED, 12_000)
        t.started(a, a, 200_000, ChosenBy.DJ, "dj:s", null); t.finished(Ended.INTERRUPTED, 50_000)
        val h = x.store.history()
        assertEquals(listOf(Ended.COMPLETED_NATURAL, Ended.SOUGHT_AWAY, Ended.SKIPPED, Ended.INTERRUPTED), h.map { it.ended })
        assertEquals(listOf(ChosenBy.USER, ChosenBy.QUEUE, ChosenBy.SHUFFLE, ChosenBy.DJ), h.map { it.chosenBy })
        assertEquals(1, h[1].seeks); assertEquals(60_000, h[1].msPlayed, "the sought-over part is not counted as played")
        assertTrue(h[1].replay, "the same track again right after it finished")
        assertEquals(listOf(1.0, 1.5 - 1.5 + 0.5, -1.0, null), h.map { Feedback.weight(it) }.let { listOf(it[0], it[1], it[2], it[3]) })
    }

    @Test fun retention_rolls_old_events_up_then_deletes_them_and_taste_survives() {
        val x = Fixture()
        val a = x.add("A", "Ann"); val b = x.add("B", "Bob")
        for (d in 400..700 step 30) x.listen(a, x.now - d * Taste.DAY, Ended.COMPLETED_NATURAL)
        x.listen(b, x.now - 5 * Taste.DAY, Ended.SKIPPED, ms = 5_000)
        val before = x.store.taste().track(a)
        val pruned = x.store.applyRetention(365L * Taste.DAY)
        assertEquals(11, pruned)
        assertEquals(1L, count(x, "SELECT count(*) FROM playback_history"))
        assertEquals(11L, count(x, "SELECT plays FROM history_rollup_tracks WHERE recording_id = $a"))
        assertEquals(1L, count(x, "SELECT count(*) FROM history_rollup_artists"))
        val after = x.store.taste().track(a)
        assertTrue(Math.abs(after - before) < 0.02, "rolled-up history still counts: $before → $after")
        assertEquals(0, x.store.applyRetention(null), "forever keeps everything")
    }

    @Test fun the_replay_harness_finds_a_known_pattern_better_than_chance() {
        val x = Fixture()
        val jazz = (0 until 20).map { x.add("Jazz $it", "J${it % 4}", genre = "jazz") }
        val rock = (0 until 20).map { x.add("Rock $it", "R${it % 4}", genre = "rock") }
        (0 until 60).forEach { x.add("Other $it", "O$it", genre = "folk") }
        val rnd = java.util.Random(2)
        // Evenings: jazz; mornings: rock; always chosen by the user.
        for (day in 0 until 60) {
            val t = x.now - (60 - day) * Taste.DAY
            x.listen(jazz[rnd.nextInt(20)], t, Ended.COMPLETED_NATURAL, chosen = ChosenBy.USER, hour = 21)
            x.listen(rock[rnd.nextInt(20)], t, Ended.COMPLETED_NATURAL, chosen = ChosenBy.USER, hour = 8)
        }
        val res = ReplayHarness.evaluate(x.store.tracks(), x.store.history(), maxCases = 60)
        println("replay: ${res.cases} cases, hit@10 ${"%.2f".format(res.hitRateAt10)}, MRR ${"%.3f".format(res.meanReciprocalRank)} (chance hit@10 = 0.10)")
        assertTrue(res.cases >= 40)
        assertTrue(res.hitRateAt10 > 0.3, "hit@10 ${res.hitRateAt10}")
    }
}
