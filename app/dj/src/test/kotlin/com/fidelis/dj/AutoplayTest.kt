package com.fidelis.dj

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AutoplayTest {
    private val rock = Features(bpm = 128.0, key = 4, minor = false, energy = 80.0, energyFirst = 78.0, energyLast = 82.0, brightnessHz = 3000.0)
    private val jazz = Features(bpm = 90.0, key = 9, minor = true, energy = 30.0, energyFirst = 28.0, energyLast = 32.0, brightnessHz = 1200.0)

    /** Two clusters of four artists × three songs: rock (artists R0–R3) and jazz (J0–J3). */
    private fun library(f: Fixture): Pair<List<Long>, List<Long>> {
        val r = ArrayList<Long>(); val j = ArrayList<Long>()
        for (a in 0..3) for (n in 0..2) {
            r += f.add("Rock $a-$n", "R$a", "RA$a", "rock", 2000, features = rock)
            j += f.add("Jazz $a-$n", "J$a", "JA$a", "jazz", 1960, features = jazz)
        }
        return r to j
    }

    private fun run(f: Fixture, seeds: List<Long>, queued: Collection<Long> = seeds, id: String = "run") = f.store.autoplay(seeds, queued, id, 20)
    private fun genre(f: Fixture, p: Pick) = p.track.genre

    @Test fun follows_what_was_playing_and_spaces_out_artists() {
        val f = Fixture(); val (r, _) = library(f)
        val picks = run(f, listOf(r[0])).next(4)
        assertEquals(4, picks.size)
        assertTrue(picks.all { genre(f, it) == "rock" }, "a rock song leads to rock: ${picks.map { it.track.title }}")
        for (i in 1 until picks.size) assertNotEquals(picks[i - 1].track.artistId, picks[i].track.artistId, "no artist twice in a row")
        assertNotEquals(f.store.tracks().first { it.recordingId == r[0] }.artistId, picks[0].track.artistId, "not the seed's artist straight after it")
    }

    @Test fun songs_the_user_plays_after_the_seed_come_first_and_skipped_ones_are_demoted() {
        val f = Fixture(); val (r, j) = library(f)
        var t = f.now - 40 * Taste.DAY
        // After R0's first song the user keeps playing a jazz song to its end, and skips another rock song at once.
        repeat(4) {
            f.listen(r[0], t, Ended.COMPLETED_NATURAL); f.listen(j[4], t + 201_000, Ended.COMPLETED_NATURAL); t += Taste.DAY
            f.listen(r[0], t, Ended.COMPLETED_NATURAL); f.listen(r[3], t + 201_000, Ended.SKIPPED, ms = 5_000); t += Taste.DAY
        }
        val a = run(f, listOf(r[0]))
        val first = a.next(1).single()
        assertEquals(j[4], first.track.recordingId, "the learned follower leads despite the style change")
        assertTrue(first.reasons.any { it.code == "together" }, first.reasons.toString())
        val later = a.next(8).map { it.track.recordingId }
        assertTrue(r[3] !in later.take(4), "the song skipped after the seed is held back: $later")
    }

    @Test fun no_repeats_and_nothing_played_in_the_last_two_hours_while_others_remain() {
        val f = Fixture(); val (r, j) = library(f)
        f.listen(r[4], f.now - 30 * 60_000, Ended.COMPLETED_NATURAL)
        val a = run(f, listOf(r[0]), queued = listOf(r[0], r[1]))
        val ids = a.next(21).map { it.track.recordingId }
        assertEquals(ids.size, ids.toSet().size, "no song twice in a run")
        assertTrue(r[0] !in ids && r[1] !in ids, "nothing already in the queue")
        assertTrue(r[4] !in ids, "a song played half an hour ago waits while others remain")
        assertEquals(21, ids.size, "the whole library but the queue and the recent song")
        val rest = a.next(5).map { it.track.recordingId }
        assertEquals(listOf(r[4]), rest, "once nothing else is left it may come back")
        assertTrue(j.all { it in ids })
    }

    @Test fun every_fifth_pick_is_something_new() {
        val f = Fixture(); val (r, _) = library(f)
        // The user has played most rock songs many times; R3's songs are never played.
        var t = f.now - 20 * Taste.DAY
        for (id in r.take(9)) repeat(3) { f.listen(id, t, Ended.COMPLETED_NATURAL); t += 3 * 3_600_000 }
        val picks = run(f, listOf(r[0])).next(10)
        assertTrue(picks[4].reasons.any { it.code == "discover" }, picks[4].reasons.toString())
        assertTrue(picks[9].reasons.any { it.code == "discover" })
        assertTrue(f.store.taste().lastPlayed[picks[4].track.recordingId] == null, "the discovery slot is a song never played")
    }

    @Test fun the_station_drifts_toward_finished_songs_and_away_from_early_skips() {
        val f = Fixture(); val (r, j) = library(f)
        val base = run(f, listOf(r[0]), id = "x").also { it.next(1) }
        val skipped = run(f, listOf(r[0]), id = "x")
        val p = skipped.next(1).single()
        skipped.skippedEarly(p.track.recordingId)
        assertTrue(skipped.next(3).none { it.track.artistId == p.track.artistId }, "the skipped song's artist is held back")
        // Finishing jazz songs turns a rock-seeded station toward jazz.
        val drift = run(f, listOf(r[0]), queued = listOf(r[0]) + j.take(3), id = "y")
        repeat(6) { drift.completed(j[it % 3]) }
        assertTrue(drift.next(4).count { it.track.genre == "jazz" } >= 2, "drifted toward jazz")
        assertTrue(base.picks.isNotEmpty())
    }

    @Test fun two_early_skips_in_a_row_turn_toward_the_users_taste() {
        val f = Fixture(); val (r, j) = library(f)
        var t = f.now - 10 * Taste.DAY
        for (id in j) { f.listen(id, t, Ended.COMPLETED_NATURAL, chosen = ChosenBy.USER); t += 3 * 3_600_000 }
        f.now += 3 * Taste.DAY
        val a = run(f, listOf(r[0]))
        a.next(2).forEach { a.skippedEarly(it.track.recordingId) }
        assertTrue(a.next(3).count { it.track.genre == "jazz" } >= 2, "after two early skips it turns to what the user likes")
    }

    @Test fun cold_start_tiny_library_and_determinism() {
        val f = Fixture()
        val a = f.add("A", "X", genre = "pop"); val b = f.add("B", "Y", genre = "pop"); f.add("C", "Z", genre = "folk")
        val picks = run(f, listOf(a)).next(5)
        assertEquals(2, picks.size, "only what is left")
        assertEquals(b, picks[0].track.recordingId, "without history, the same style first")
        assertEquals(run(f, listOf(a), id = "same").next(5).map { it.track.recordingId }, run(f, listOf(a), id = "same").next(5).map { it.track.recordingId })
        assertTrue(run(f, emptyList()).next(1).isNotEmpty(), "no seed (e.g. a stream): still plays from the library")
    }

    @Test fun co_listening_only_counts_songs_played_close_together() {
        val h = listOf(
            Listen(1, 1, 0, 200_000, 200_000, Ended.COMPLETED_NATURAL, ChosenBy.USER, 0, false, null),
            Listen(2, 2, 200_500, 200_000, 200_000, Ended.COMPLETED_NATURAL, ChosenBy.QUEUE, 0, false, null),
            Listen(3, 3, 200_500 + 3 * 3_600_000, 200_000, 200_000, Ended.COMPLETED_NATURAL, ChosenBy.QUEUE, 0, false, null),
            Listen(4, 4, 200_500 + 3 * 3_600_000 + 200_100, 5_000, 200_000, Ended.SKIPPED, ChosenBy.QUEUE, 0, false, null),
        )
        val c = CoListen.build(h, 10 * Taste.DAY)
        assertTrue(c.strength(1, 2) > 0)
        assertTrue(c.strength(2, 1) in 0.0..c.strength(1, 2), "weaker backwards")
        assertEquals(0.0, c.strength(2, 3), "three hours apart: not together")
        assertTrue(c.strength(3, 4) < 0, "an early skip after it counts against the pair")
    }

    /**
     * Replay: a listener with two moods (rock evenings, jazz mornings) who follows each song with one of the same mood.
     * On held-out sessions, the songs they actually played next are in autoplay's first five far more often than
     * in a random five. A regression guard on synthetic data, not a claim about real listeners.
     */
    @Test fun replay_beats_random_on_held_out_next_songs() {
        val f = Fixture(); val (r, j) = library(f)
        val rnd = java.util.Random(7)
        var t = f.now - 90 * Taste.DAY
        fun session(pool: List<Long>) { val order = pool.shuffled(rnd).take(6); for (id in order) { f.listen(id, t, Ended.COMPLETED_NATURAL); t += 201_000 }; t += Taste.DAY / 2 }
        repeat(60) { session(if (it % 2 == 0) r else j) }
        var hitsAuto = 0; var hitsRandom = 0; var n = 0
        val everything = r + j
        repeat(40) { k ->
            val pool = if (k % 2 == 0) r else j
            val seed = pool[rnd.nextInt(pool.size)]
            val actual = (pool - seed)[rnd.nextInt(pool.size - 1)]
            f.now = t + Taste.DAY
            if (actual in run(f, listOf(seed), id = "replay$k").next(5).map { it.track.recordingId }) hitsAuto++
            if (actual in (everything - seed).shuffled(rnd).take(5)) hitsRandom++
            n++
        }
        println("replay: autoplay $hitsAuto/$n, random $hitsRandom/$n")
        assertTrue(hitsAuto >= 2 * hitsRandom && hitsAuto * 100 / n >= 30, "autoplay $hitsAuto/$n vs random $hitsRandom/$n")
    }
}
