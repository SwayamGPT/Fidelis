package com.fidelis.analysis

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * C10: Linux and Windows agree within documented tolerances: BPM ±0.05, energy ±0.5; the same key only when
 * its confidence clears the decision threshold by a margin (near-ties may differ and are then unknown on both).
 * The golden values were computed on Linux; CI runs this on Windows too. Regenerate (only with a new
 * analysis version) with -Dfidelis.analysis.writeGolden=<file>.
 */
class DeterminismTest {
    private fun fixtures(): Map<String, Synth> = linkedMapOf(
        "rock120" to Synth.drums(120.0, 100.0),
        "dnb174_bass" to Synth.drums(174.0, 100.0, kicks = listOf(0.0, 1.5)).apply { var t = 0.0; while (t < 100) { chord(t, 0.5, listOf(33, 45), 0.3); t += 0.5 } },
        "waltz90_cmajor" to Synth.drums(90.0, 100.0, beatsPerBar = 3, kicks = listOf(0.0), snares = listOf(1.0, 2.0), hats = listOf(0.0, 1.0, 2.0)).apply {
            var t = 0.0; var i = 0; while (t < 100) { chord(t, 2.1, listOf(listOf(48, 52, 55), listOf(53, 57, 60), listOf(55, 59, 62))[i % 3], 0.1); t += 2.0; i++ } },
        "pad_aminor" to Synth(seconds = 100.0).apply { var t = 0.0; while (t < 100) { chord(t, 8.5, listOf(57, 60, 64), 0.08); t += 8.0 } },
    )

    @Test fun features_match_the_golden_values_within_tolerance() {
        val a = TrackAnalyzer()
        val got = fixtures().mapValues { (_, s) -> a.analyze(s.input()) }
        val out = System.getProperty("fidelis.analysis.writeGolden")
        if (out != null) {
            File(out).writeText(MiniJson.write(got.mapValues { (_, f) -> mapOf("bpm" to f.bpm, "energy" to f.energy, "key" to f.key, "minor" to f.minor,
                "key_confidence" to f.keyConfidence, "brightness_hz" to f.brightnessHz) }) + "\n")
            return
        }
        val golden = MiniJson.parse(javaClass.getResourceAsStream("/golden-v1.json")!!.bufferedReader().readText()) as Map<*, *>
        assertEquals(golden.keys, got.keys)
        for ((name, f) in got) {
            val g = golden[name] as Map<*, *>
            val gb = (g["bpm"] as Number?)?.toDouble()
            assertEquals(gb == null, f.bpm == null, "$name bpm known")
            if (gb != null) assertTrue(Math.abs(gb - f.bpm!!) <= 0.05, "$name bpm ${f.bpm} vs $gb")
            val ge = (g["energy"] as Number?)?.toDouble()
            if (ge != null) assertTrue(Math.abs(ge - f.energy!!) <= 0.5, "$name energy ${f.energy} vs $ge")
            // The key must agree only when it was decided with a margin.
            val gc = (g["key_confidence"] as Number).toDouble()
            if (g["key"] != null && gc >= 0.2) { assertEquals((g["key"] as Number).toInt(), f.key, name); assertEquals(g["minor"], f.minor, name) }
            val gbr = (g["brightness_hz"] as Number?)?.toDouble()
            if (gbr != null) assertTrue(Math.abs(gbr - f.brightnessHz!!) <= 1.0, "$name brightness")
        }
    }
}
