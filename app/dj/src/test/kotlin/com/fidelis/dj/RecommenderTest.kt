package com.fidelis.dj

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Gate 8: the deterministic DJ (spec §12, C11). */
class RecommenderTest {
    private fun f(bpm: Double?, key: Int?, minor: Boolean?, energy: Double?) = Features(bpm, key, minor, energy, energy, energy, 2000.0)

    @Test fun interruptions_are_not_negative_skips_demote_favourites_promote() {
        val x = Fixture()
        val a = x.add("A", "Ann"); val b = x.add("B", "Bob"); val c = x.add("C", "Cid"); val d = x.add("D", "Dee")
        repeat(5) { x.listen(a, x.now - (it + 1) * Taste.DAY, Ended.INTERRUPTED, ms = 5_000) }
        repeat(5) { x.listen(b, x.now - (it + 1) * Taste.DAY, Ended.SKIPPED, ms = 5_000) }
        x.favourite(c)
        val t = x.store.taste()
        assertEquals(0.5, t.track(a), 1e-9, "interruptions are not feedback")
        assertEquals(0.5, t.track(d), 1e-9)
        assertTrue(t.track(b) < 0.5, "skips demote")
        assertTrue(t.track(c) > 0.6, "favourites promote")
    }

    @Test fun a_binge_does_not_erase_long_term_taste_and_fatigue_applies() {
        val x = Fixture()
        val old = x.add("Old love", "Ann"); val binge = x.add("Binge", "Bob")
        for (d in 30..360 step 10) x.listen(old, x.now - d * Taste.DAY, Ended.COMPLETED_NATURAL)
        repeat(40) { x.listen(binge, x.now - Taste.DAY - it * 3_600_000L, Ended.COMPLETED_NATURAL) }
        val t = x.store.taste()
        assertTrue(t.track(old) > 0.75, "long-term taste survives: ${t.track(old)}")
        val r = x.recommender()
        assertTrue(r.penalty(r.shortlist().first { it.recordingId == binge }) >= 0.5, "40 plays this week: fatigue at its cap")
    }

    @Test fun cold_start_on_10000_tracks_spreads_across_the_library_without_any_analysis() {
        val x = Fixture()
        val rnd = java.util.Random(5)
        // Duplicate album titles, missing genres and years, a compilation, one dominant artist, incomplete tags.
        for (i in 0 until 10_000) {
            val artist = when { i % 3 == 0 -> "Prolific"; i % 97 == 0 -> "Various Artists"; else -> "Artist ${rnd.nextInt(800)}" }
            val album = if (i % 11 == 0) null else if (i % 5 == 0) "Greatest Hits" else "Album ${i / 12}"
            x.add("Track $i", artist, album, genre = listOf("rock", "jazz", "electronic", null, "folk", null)[i % 6], year = if (i % 4 == 0) null else 1960 + i % 60)
        }
        val t0 = System.nanoTime()
        val r = x.recommender(kind = SessionKind.DISCOVERY)
        val segs = (0 until 4).flatMap { r.nextSegment() }
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("cold start, 10 000 tracks, 4 segments: $ms ms")
        assertEquals(20, segs.size)
        assertEquals(20, segs.map { it.track.recordingId }.toSet().size, "no repeats")
        assertTrue(segs.map { it.track.artistId }.toSet().size >= 14, "spread across artists: ${segs.map { it.track.artist }}")
        assertTrue(segs.count { it.track.artist == "Prolific" } <= 5, "a dominant artist does not take over")
        for (i in 1 until segs.size) assertTrue(segs[i].track.artistId != segs[i - 1].track.artistId, "no artist twice in a row")
        assertTrue(segs.all { p -> p.reasons.none { it.code in setOf("tempo", "key", "energy") } }, "no claims from features that do not exist")
        assertTrue(ms < 20_000, "took $ms ms")
    }

    @Test fun tiny_and_single_artist_libraries_work() {
        val x = Fixture()
        val ids = (0 until 10).map { x.add("T$it", "Solo", "Only album") }
        val r = x.recommender()
        val s = r.nextSegment() + r.nextSegment()
        assertEquals(10, s.size, "the whole library, then nothing more")
        assertEquals(ids.toSet(), s.map { it.track.recordingId }.toSet())
        assertTrue(r.nextSegment().isEmpty())
        val a = Fixture().apply { (0 until 3).forEach { add("A$it", "Solo") } }.recommender(kind = SessionKind.ARTIST, seed = 1)
        assertEquals(3, a.nextSegment().size)
    }

    @Test fun unknown_features_give_no_reasons_and_are_left_out_of_scoring() {
        val x = Fixture()
        val known = (0 until 6).map { x.add("K$it", "Ann $it", features = f(120.0 + it, 0, false, 50.0)) }
        val unknown = (0 until 6).map { x.add("U$it", "Bob $it", features = f(null, null, null, null)) }
        val r = x.recommender()
        val picks = r.nextSegment() + r.nextSegment()
        for (p in picks) {
            val ft = p.track.features
            if (ft?.bpm == null) assertTrue(p.reasons.none { it.code == "tempo" }, "no tempo reason without a tempo")
            if (ft?.key == null) assertTrue(p.reasons.none { it.code == "key" }, "no key reason without a key")
            if (ft?.energy == null) assertTrue(p.reasons.none { it.code == "energy" })
        }
        // An unknown transition is not a 0: a track with unknown features is not ranked last for it.
        val tr = r.sTransition(x.store.tracks().first { it.recordingId == known[0] }, x.store.tracks().first { it.recordingId == unknown[0] })
        assertEquals(null, tr.score)
        assertTrue(unknown.any { u -> picks.any { it.track.recordingId == u } })
    }

    @Test fun transitions_follow_c11() {
        val r = Fixture().recommender()
        fun t(bpm: Double?, key: Int?, minor: Boolean?, eIn: Double?, eOut: Double?) = DjTrack(1, 1, "", 1, "", null, false, null, null, null, null, null, Features(bpm, key, minor, 50.0, eIn, eOut, null))
        assertEquals(1.0, r.sTransition(t(120.0, null, null, null, null), t(120.0, null, null, null, null)).bpm!!, 1e-9)
        assertEquals(1.0, r.sTransition(t(120.0, null, null, null, null), t(60.0, null, null, null, null)).bpm!!, 1e-9, "half tempo")
        assertEquals(1.0, r.sTransition(t(90.0, null, null, null, null), t(180.0, null, null, null, null)).bpm!!, 1e-9, "double tempo")
        assertEquals(0.0, r.sTransition(t(100.0, null, null, null, null), t(108.0, null, null, null, null)).bpm!!, 1e-9, "8 % off")
        val c = Features.camelotOf(0, false) // C major = 8B
        assertEquals(8 to 'B', c)
        assertEquals(1.0, r.camelotScore(8 to 'B', 8 to 'B')); assertEquals(0.9, r.camelotScore(8 to 'B', 9 to 'B'))
        assertEquals(0.9, r.camelotScore(8 to 'B', 8 to 'A')); assertEquals(0.6, r.camelotScore(8 to 'B', 10 to 'B'))
        assertEquals(0.6, r.camelotScore(8 to 'B', 9 to 'A')); assertEquals(0.2, r.camelotScore(8 to 'B', 2 to 'B'))
        assertEquals(1.0, r.sTransition(t(null, null, null, null, 60.0), t(null, null, null, 60.0, null)).energy!!, 1e-9)
        assertEquals(0.0, r.sTransition(t(null, null, null, null, 10.0), t(null, null, null, 60.0, null)).energy!!, 1e-9)
        assertEquals(null, r.sTransition(t(120.0, 0, false, null, null), t(null, null, null, null, null)).score)
    }

    @Test fun mostly_fatigued_libraries_still_play_and_prefer_rested_tracks() {
        val x = Fixture()
        val tired = (0 until 18).map { x.add("Tired $it", "A$it") }
        val rested = (0 until 2).map { x.add("Rested $it", "B$it") }
        for (id in tired) repeat(6) { x.listen(id, x.now - Taste.DAY - it * 3_600_000L, Ended.COMPLETED_NATURAL) }
        for (id in rested) x.listen(id, x.now - 200 * Taste.DAY, Ended.COMPLETED_NATURAL)
        val first = x.recommender().nextSegment()
        assertEquals(5, first.size)
        assertTrue(first.take(2).all { it.track.recordingId in rested }, "rested tracks first: ${first.map { it.track.title }}")
    }

    @Test fun artist_repeats_are_penalised_except_in_artist_and_album_sessions() {
        val x = Fixture()
        val mine = (0 until 8).map { x.add("Mine $it", "Ann", "LP") }
        (0 until 8).map { x.add("Other $it", "Other $it") }
        for (id in mine) repeat(3) { x.listen(id, x.now - (it + 2) * Taste.DAY, Ended.COMPLETED_NATURAL, chosen = ChosenBy.USER) }
        val mix = x.recommender().nextSegment()
        for (i in 1 until mix.size) assertTrue(mix[i].track.artistId != mix[i - 1].track.artistId, "mix: ${mix.map { it.track.artist }}")
        val ann = x.store.tracks().first { it.artist == "Ann" }.artistId
        val artist = x.recommender(kind = SessionKind.ARTIST, seed = ann).nextSegment()
        assertTrue(artist.all { it.track.artist == "Ann" } && artist.size == 5)
        val album = x.recommender(kind = SessionKind.ALBUM, seed = x.store.tracks().first { it.album == "LP" }.releaseId).nextSegment()
        assertTrue(album.all { it.track.album == "LP" } && album.size == 5, "album sessions may repeat the album")
    }

    @Test fun consecutive_segments_differ_and_a_missing_track_is_refilled() {
        val x = Fixture()
        for (g in listOf("rock", "jazz", "folk")) (0 until 12).forEach { x.add("$g $it", "$g artist $it", genre = g) }
        val r = x.recommender()
        val s1 = r.nextSegment(); val s2 = r.nextSegment()
        fun theme(s: List<Pick>) = s.groupingBy { it.track.genre }.eachCount().maxByOrNull { it.value }!!.key
        assertTrue(theme(s1) != theme(s2), "${theme(s1)} then ${theme(s2)}")
        val gone = s2[2].track.recordingId
        val refill = r.replace(gone)
        assertTrue(refill != null && refill.track.recordingId != gone && r.picks.none { it.track.recordingId == gone })
        assertEquals(10, r.picks.size)
    }

    @Test fun ties_are_repeatable_within_a_session_and_differ_between_sessions() {
        val x = Fixture()
        (0 until 50).forEach { x.add("T$it", "A$it") }
        val a1 = x.recommender(session = "one").nextSegment().map { it.track.recordingId }
        val a2 = x.recommender(session = "one").nextSegment().map { it.track.recordingId }
        val b = x.recommender(session = "two").nextSegment().map { it.track.recordingId }
        assertEquals(a1, a2); assertTrue(a1 != b)
    }

    @Test fun controls_only_move_weights_energetic_prefers_energy_and_exploratory_prefers_new() {
        val x = Fixture()
        (0 until 10).forEach { x.add("Calm $it", "C$it", features = f(80.0, null, null, 15.0)) }
        (0 until 10).forEach { x.add("Loud $it", "L$it", features = f(170.0, null, null, 90.0)) }
        val energetic = x.recommender(controls = Controls(energetic = 1.0)).nextSegment()
        val relaxed = x.recommender(controls = Controls(energetic = -1.0)).nextSegment()
        assertTrue(energetic.count { it.track.title.startsWith("Loud") } >= 4, energetic.map { it.track.title }.toString())
        assertTrue(relaxed.count { it.track.title.startsWith("Calm") } >= 4, relaxed.map { it.track.title }.toString())
        val y = Fixture()
        val known = (0 until 10).map { y.add("Known $it", "K$it") }
        (0 until 10).forEach { y.add("New $it", "N$it") }
        for (id in known) repeat(4) { y.listen(id, y.now - (10 + it) * Taste.DAY, Ended.COMPLETED_NATURAL) }
        val exp = y.recommender(controls = Controls(exploratory = 1.0)).nextSegment()
        val fam = y.recommender(controls = Controls(exploratory = -1.0)).nextSegment()
        assertTrue(exp.count { it.track.title.startsWith("New") } > fam.count { it.track.title.startsWith("New") }, "${exp.map { it.track.title }} vs ${fam.map { it.track.title }}")
    }

    @Test fun reasons_are_true() {
        val x = Fixture()
        val fav = x.add("Fav", "Ann", features = f(120.0, 0, false, 50.0))
        x.favourite(fav)
        val r = x.recommender()
        val p = r.nextSegment().first { it.track.recordingId == fav }
        assertTrue(p.reasons.any { it.code == "favourite" })
        assertFalse(p.reasons.any { it.code == "new" }, "a favourite is never called new to you")
    }
}
