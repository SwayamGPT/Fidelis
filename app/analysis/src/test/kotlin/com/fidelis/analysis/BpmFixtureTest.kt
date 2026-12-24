package com.fidelis.analysis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Gate 7: BPM on synthetic fixtures (spec §11 and the gate-7 list). Accuracy is reported per confidence band. */
class BpmFixtureTest {
    private val analyzer = TrackAnalyzer()
    private fun bpmOf(s: Synth) = analyzer.analyze(s.input())

    @Test fun click_tracks_60_to_190_are_within_1_bpm_with_the_right_octave() {
        for (bpm in listOf(60, 72, 85, 90, 100, 110, 120, 128, 135, 140, 150, 160, 174, 180, 190)) {
            val s = Synth(seconds = 40.0)
            var t = 0.0; while (t < 40) { s.click(t); t += 60.0 / bpm }
            val f = bpmOf(s)
            assertTrue(f.bpm != null && Math.abs(f.bpm!! - bpm) <= 1.0, "clicks at $bpm: got ${f.bpm} (alt ${f.bpmAlt}, confidence ${f.bpmConfidence})")
        }
    }

    /** Off-beat hi-hats between kicks and snares: the beat is the quarter note, not the eighth. */
    @Test fun a_rock_beat_with_eighth_hats_is_the_quarter_tempo() {
        for (bpm in listOf(96.0, 120.0, 140.0)) {
            val f = bpmOf(Synth.drums(bpm, 40.0))
            assertTrue(f.bpm != null && Math.abs(f.bpm!! - bpm) <= 1.5, "rock at $bpm: ${f.bpm} (alt ${f.bpmAlt})")
        }
    }

    @Test fun silence_and_noise_are_unknown_not_guessed() {
        assertNull(bpmOf(Synth(seconds = 40.0)).bpm, "silence")
        val n = Synth(seconds = 40.0).apply { noise(0.0, 40.0, 0.2) }
        assertNull(bpmOf(n).bpm, "steady noise has no tempo")
    }

    private data class Case(val name: String, val synth: Synth, val expected: List<Double>, val unknownOk: Boolean = false)

    private fun cases(): List<Case> {
        val out = ArrayList<Case>()
        out += Case("half-time 140 (kick 1, snare 3, eighth hats)", Synth.drums(140.0, 40.0, kicks = listOf(0.0), snares = listOf(2.0)), listOf(140.0, 70.0))
        out += Case("drum and bass 174", Synth.drums(174.0, 40.0, kicks = listOf(0.0, 1.5), snares = listOf(1.0, 3.0)), listOf(174.0, 87.0))
        out += Case("waltz 3/4 at 90", Synth.drums(90.0, 40.0, beatsPerBar = 3, kicks = listOf(0.0), snares = listOf(1.0, 2.0), hats = listOf(0.0, 1.0, 2.0)), listOf(90.0))
        out += Case("6/8 (eighths at 180, beat 60)", Synth.drums(180.0, 40.0, beatsPerBar = 6, kicks = listOf(0.0), snares = listOf(3.0), hats = (0 until 6).map { it.toDouble() }), listOf(60.0, 180.0, 90.0))
        out += Case("5/4 at 110", Synth.drums(110.0, 40.0, beatsPerBar = 5, kicks = listOf(0.0, 3.0), snares = listOf(1.0, 4.0), hats = (0 until 10).map { it * 0.5 }), listOf(110.0), unknownOk = true)
        out += Case("live drift ±1 % jitter at 118", Synth.drums(118.0, 40.0, jitter = 0.006), listOf(118.0))
        out += Case("sparse percussion (kick every bar) at 100", Synth.drums(100.0, 40.0, kicks = listOf(0.0), snares = emptyList(), hats = emptyList()), listOf(100.0, 25.0, 50.0), unknownOk = true)
        out += Case("ambient pad", Synth(seconds = 40.0).apply { var t = 0.0; while (t < 40) { chord(t, 8.5, listOf(57, 60, 64), 0.1); t += 8.0 } }, emptyList(), unknownOk = true)
        return out
    }

    @Test fun harder_fixtures_report_accuracy_per_confidence_band() {
        val bands = linkedMapOf("≥ 0.6" to intArrayOf(0, 0), "0.4–0.6" to intArrayOf(0, 0), "0.2–0.4" to intArrayOf(0, 0), "unknown" to intArrayOf(0, 0))
        val wrong = ArrayList<String>()
        for (c in cases()) {
            val f = bpmOf(c.synth)
            val ok = when {
                f.bpm == null -> c.unknownOk || c.expected.isEmpty()
                c.expected.isEmpty() -> f.bpmConfidence < 0.4 // ambient: may report a tempo, but not confidently
                else -> c.expected.any { Math.abs(f.bpm!! - it) <= 2.0 }
            }
            val band = when { f.bpm == null -> "unknown"; f.bpmConfidence >= 0.6 -> "≥ 0.6"; f.bpmConfidence >= 0.4 -> "0.4–0.6"; else -> "0.2–0.4" }
            bands[band]!![0]++; if (ok) bands[band]!![1]++
            println("bpm fixture: ${c.name}: ${f.bpm?.let { "%.2f".format(it) } ?: "unknown"} (confidence ${"%.2f".format(f.bpmConfidence)}, alt ${f.bpmAlt?.let { "%.1f".format(it) }}) ${if (ok) "ok" else "WRONG"}")
            if (!ok) wrong += c.name
        }
        println("bpm accuracy by confidence band: " + bands.entries.joinToString("; ") { "${it.key}: ${it.value[1]}/${it.value[0]}" })
        // Confident answers must be right; the gate report lists the rest.
        val confidentWrong = cases().zip(cases().map { bpmOf(it.synth) }).filter { (c, f) -> f.bpm != null && f.bpmConfidence >= 0.6 && c.expected.isNotEmpty() && c.expected.none { Math.abs(f.bpm!! - it) <= 2.0 } }
        assertTrue(confidentWrong.isEmpty(), "confident but wrong: ${confidentWrong.map { it.first.name }}")
        assertTrue(wrong.size <= 1, "wrong: $wrong")
    }

    @Test fun a_tempo_change_lowers_confidence_and_an_intro_without_drums_does_not_hide_the_tempo() {
        val change = Synth(seconds = 120.0)
        Synth.drums(100.0, 60.0, s = change)
        Synth.drums(130.0, 120.0, start = 60.0, s = change)
        val steady = bpmOf(Synth.drums(100.0, 120.0))
        val f = bpmOf(change)
        assertTrue(f.bpm == null || f.bpmConfidence < steady.bpmConfidence, "a tempo change is less certain: ${f.bpmConfidence} vs ${steady.bpmConfidence}")
        val intro = Synth(seconds = 120.0).apply { var t = 0.0; while (t < 35) { chord(t, 4.5, listOf(60, 64, 67), 0.1); t += 4.0 } }
        Synth.drums(124.0, 120.0, start = 35.0, s = intro)
        val g = bpmOf(intro)
        assertTrue(g.bpm != null && Math.abs(g.bpm!! - 124) <= 1.5, "percussion-free intro: ${g.bpm}")
        assertEquals(null, g.windows[0].bpm?.takeIf { g.windows[0].bpmConfidence >= 0.6 && Math.abs(it - 124) > 2 }, "the intro window is not confidently wrong")
    }

    @Test fun a_long_silence_is_skipped() {
        val s = Synth(seconds = 120.0)
        Synth.drums(128.0, 120.0, start = 45.0, s = s)
        val f = bpmOf(s)
        assertTrue(f.windows[0].silent, "the first window is silent")
        assertTrue(f.bpm != null && Math.abs(f.bpm!! - 128) <= 1.0, "${f.bpm}")
        assertTrue(f.leadSilenceMs == null || f.leadSilenceMs!! >= 0)
    }
}
