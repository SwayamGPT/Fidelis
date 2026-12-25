package com.fidelis.djmodel

import com.fidelis.dj.DjTrack
import com.fidelis.dj.Features
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Gate 9: C13 constraint handling, in its exact order. */
class ConstraintTest {
    private fun t(id: Long, bpm: Double?, energy: Double?, key: Int? = 0, minor: Boolean? = false, bright: Double? = 2000.0) =
        DjTrack(id, id, "T$id", id, "A$id", null, false, null, null, null, null, null, Features(bpm, key, minor, energy, energy, energy, bright))

    private val lib = (0 until 40).map { t(it.toLong(), 80.0 + it * 3, (it * 2.5) % 100, key = it % 12, minor = it % 2 == 0) }

    @Test fun key_and_mode_are_hard_and_an_empty_key_stops_with_a_message() {
        val r = ConstraintSolver.apply(lib.filter { it.features!!.key != 2 }, RequestConstraints(key = 2, minor = true))
        assertTrue(r.stop && r.messages.single().startsWith("No tracks in D minor"))
    }

    @Test fun numeric_constraints_widen_in_rounds_bpm_then_energy_and_say_so() {
        val r = ConstraintSolver.apply(lib, RequestConstraints(bpmMin = 150.0, bpmMax = 152.0, energyMin = 40.0, energyMax = 45.0))
        assertTrue(r.rounds in 1..4, "rounds ${r.rounds}")
        assertTrue(r.messages.any { it.startsWith("Widened to") }, r.messages.toString())
        // Rounds alternate: BPM widened first, then energy.
        assertTrue(r.used.bpmMin!! < 150.0 && (r.rounds < 2 || r.used.energyMin!! < 40.0))
        for (x in r.pool) assertTrue(x.features!!.bpm!! in r.used.bpmMin!!..r.used.bpmMax!!)
    }

    @Test fun relaxation_never_touches_key_or_mode() {
        val r = ConstraintSolver.apply(lib, RequestConstraints(bpmMin = 299.0, key = 9, minor = true))
        assertTrue(r.pool.all { it.features!!.key == 9 && it.features!!.minor == true })
    }

    @Test fun after_four_rounds_few_play_and_none_offers_the_hard_pool() {
        // The library tops out at 197 BPM: four ±5 % rounds around 235 reach down to ~188, so only a few match.
        val few = ConstraintSolver.apply(lib, RequestConstraints(bpmMin = 230.0, bpmMax = 240.0))
        assertTrue(!few.stop && few.pool.size in 1..7 && few.messages.any { it.startsWith("Only ") }, few.messages.toString())
        val none = ConstraintSolver.apply(lib, RequestConstraints(bpmMin = 290.0, bpmMax = 300.0))
        assertTrue(none.stop && none.messages.contains("Nothing matches even with wider ranges"))
        assertEquals(lib.size, none.hardPool.size, "an ordinary session limited to H")
        assertEquals(4, none.rounds)
    }

    @Test fun deterministic_and_unknown_features_never_match() {
        val c = RequestConstraints(bpmMin = 100.0, bpmMax = 110.0)
        assertEquals(ConstraintSolver.apply(lib, c), ConstraintSolver.apply(lib, c))
        val unknown = (0 until 10).map { t(100L + it, null, null) }
        assertTrue(ConstraintSolver.apply(unknown, c).pool.isEmpty())
    }

    @Test fun vocal_requests_get_the_message() {
        assertTrue(ConstraintSolver.vocalsRequested("something instrumental for work"))
        assertTrue(ConstraintSolver.vocalsRequested("songs with female vocals"))
        assertTrue(!ConstraintSolver.vocalsRequested("upbeat dance music"))
    }

    @Test fun key_and_mode_are_kept_only_when_the_user_names_them() {
        val all = RequestConstraints(bpmMin = 120.0, key = 0, minor = false)
        fun k(t: String) = ConstraintSolver.keepNamedKeyAndMode(all, t)
        assertEquals(RequestConstraints(bpmMin = 120.0), k("something upbeat around 128 bpm"), "a model-invented key is dropped")
        assertEquals(all, k("songs in C major"))
        assertEquals(RequestConstraints(bpmMin = 120.0, key = 0), k("anything in the key of C"), "a key named without a mode keeps no mode")
        assertEquals(RequestConstraints(bpmMin = 120.0, minor = false), k("a major key, please"), "mode alone")
        val minorReq = RequestConstraints(key = 9, minor = true)
        assertEquals(RequestConstraints(minor = true), ConstraintSolver.keepNamedKeyAndMode(minorReq, "a slow sad song in a minor key"), "lowercase 'a minor key' names the mode, not A")
        assertEquals(minorReq, ConstraintSolver.keepNamedKeyAndMode(minorReq, "something in A minor"))
        assertEquals(RequestConstraints(key = 6, minor = true), ConstraintSolver.keepNamedKeyAndMode(RequestConstraints(key = 6, minor = true), "F# min"))
    }

    @Test fun numeric_fields_are_kept_only_when_the_request_concerns_them_and_agrees() {
        val filled = RequestConstraints(bpmMin = 115.0, bpmMax = 140.0, energyMin = 50.0, energyMax = 100.0, brightness = 0.2)
        fun k(t: String) = ConstraintSolver.keepRelevant(filled, t)
        assertEquals(RequestConstraints(), k("calm music for reading"), "no tempo or mood asked; energy contradicts 'calm'")
        assertEquals(RequestConstraints(bpmMin = 115.0, bpmMax = 140.0, energyMin = 50.0, energyMax = 100.0), k("upbeat workout"))
        assertEquals(RequestConstraints(bpmMin = 115.0, bpmMax = 140.0), k("something around 128 bpm"))
        assertEquals(RequestConstraints(brightness = 0.2), k("something sad"))
        assertEquals(RequestConstraints(), k("bright and happy"), "0.2 contradicts 'bright'")
        val calm = RequestConstraints(energyMax = 30.0)
        assertEquals(calm, ConstraintSolver.keepRelevant(calm, "calm music for reading"), "agreeing fields stay")
        assertEquals(RequestConstraints(), ConstraintSolver.keepRelevant(RequestConstraints(bpmMin = 120.0), "slow songs"), "'slow' with ≥ 110 BPM is dropped")
    }
}
