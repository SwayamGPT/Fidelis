package com.fidelis.analysis

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * C10: the analysis conversion matches an independent reference (tools/analysis-ref, NumPy): downmix within
 * 1e-12, both resamplers within 1e-6 (float32), and the same phase and clipping decisions.
 */
class ReferenceVectorTest {
    private fun vectors() = File(javaClass.getResource("/vectors")!!.toURI()).listFiles()!!.filter { it.name.endsWith(".json") }.sortedBy { it.name }

    @Test fun every_vector_matches_the_reference() {
        val vs = vectors()
        assertEquals(7, vs.size)
        for (f in vs) {
            val v = MiniJson.parse(f.readText()) as Map<*, *>
            val name = v["name"] as String
            val ch = (v["channels"] as Number).toInt(); val bits = (v["bits"] as Number).toInt(); val rate = (v["rate"] as Number).toInt()
            val input = (v["input"] as List<*>).map { (it as Number).toLong().toInt() }.toIntArray()
            val w = AnalysisPcm.convert(input, input.size / ch, ch, bits)
            val mono = (v["mono"] as List<*>).map { (it as Number).toDouble() }
            for (i in mono.indices) assertTrue(Math.abs(mono[i] - w.mono[i]) <= 1e-12, "$name: mono[$i] ${w.mono[i]} vs ${mono[i]}")
            assertEquals(v["phase_anomaly"] as Boolean, w.phaseAnomaly, "$name: phase decision")
            assertEquals((v["clipped_samples"] as Number).toLong(), w.clippedSamples, "$name: clipping")
            assertEquals((v["near_full_scale_samples"] as Number).toLong(), w.nearFullScaleSamples, "$name: near full scale")
            fun check(key: String, signal: DoubleArray, target: Int) {
                val want = (v[key] as List<*>).map { (it as Number).toDouble() }
                val got = Resampler.of(rate, target).process(signal)
                assertEquals(want.size, got.size, "$name $key length")
                var worst = 0.0
                for (i in want.indices) worst = maxOf(worst, Math.abs(want[i] - got[i]))
                assertTrue(worst <= 1e-6, "$name $key: worst difference $worst")
            }
            check("onset_resampled_11025", w.onsetSignal, 11025)
            check("chroma_resampled_11025", w.chromaSignal, 11025)
            check("mono_resampled_22050", w.mono, 22050)
        }
    }

    @Test fun the_lfe_never_reaches_the_downmix_and_inverted_phase_is_flagged() {
        val r = 48000; val n = 4800
        val ints = IntArray(n * 6) { i -> val c = i % 6; val f = i / 6; if (c == 3) (8_000_000 * Math.sin(2 * Math.PI * 50 * f / r)).toInt() else 0 }
        val w = AnalysisPcm.convert(ints, n, 6, 24)
        assertTrue(w.mono.all { it == 0.0 })
        val st = IntArray(n * 2) { i -> val f = i / 2; val s = (10000 * Math.sin(2 * Math.PI * 300 * f / r)).toInt(); if (i % 2 == 0) s else -s }
        val p = AnalysisPcm.convert(st, n, 2, 16)
        assertTrue(p.phaseAnomaly); assertTrue(p.mono.all { Math.abs(it) < 1e-12 }, "a plain downmix cancels")
        assertTrue(p.onsetSignal.any { it > 0.1 }, "the |L|,|R| mid keeps the energy")
    }

    /** Writes the coefficient checksums (run once with -Dfidelis.analysis.writeChecksums=<file>). */
    @Test fun coefficient_tables_are_pinned() {
        val out = System.getProperty("fidelis.analysis.writeChecksums")
        val lines = Resampler.INPUT_RATES.flatMap { r -> Resampler.TARGETS.map { t -> "$r:$t " + Resampler.checksum(Resampler(r, t).coefficients) } }
        if (out != null) { File(out).writeText("# SHA-256 of each analysis resampler's coefficients (raw float64, little-endian). Resampler v1.\n" + lines.joinToString("\n") + "\n"); return }
        val pinned = javaClass.getResourceAsStream("/com/fidelis/analysis/resampler-v1.sha256")!!.bufferedReader().readLines().filter { !it.startsWith("#") && it.isNotBlank() }
        assertEquals(lines, pinned, "the formula still produces the pinned tables")
    }
}
