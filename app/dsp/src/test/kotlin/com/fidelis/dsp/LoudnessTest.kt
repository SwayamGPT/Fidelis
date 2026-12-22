package com.fidelis.dsp

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** EBU Tech 3341 / 3342 style signals (stereo, 1 kHz unless stated). */
class LoudnessTest {
    private fun measure(rate: Int, segments: List<Pair<Double, Double>>, freq: Double = 1000.0, phase: Double = 0.0): LoudnessResult {
        val m = Loudness(rate, 2)
        var t = 0L
        for ((seconds, dbfs) in segments) {
            val n = (seconds * rate).toInt()
            val amp = 10.0.pow(dbfs / 20)
            val x = Array(2) { DoubleArray(n) }
            for (i in 0 until n) { val v = amp * sin(2 * PI * freq * (t + i) / rate + phase); x[0][i] = v; x[1][i] = v }
            m.add(x, n); t += n
        }
        return m.result()
    }

    @Test fun tech3341Case1And2SteadyTones() {
        for (rate in listOf(44100, 48000, 96000)) {
            assertEquals(-23.0, measure(rate, listOf(20.0 to -23.0)).integratedLufs, 0.1, "case 1 at $rate")
            assertEquals(-33.0, measure(rate, listOf(20.0 to -33.0)).integratedLufs, 0.1, "case 2 at $rate")
        }
    }

    @Test fun tech3341Case3To5Gating() {
        // Case 3: -36, -23, -36 dBFS (10, 60, 10 s) → -23.0 LUFS (relative gate drops the quiet parts).
        assertEquals(-23.0, measure(48000, listOf(10.0 to -36.0, 60.0 to -23.0, 10.0 to -36.0)).integratedLufs, 0.1)
        // Case 4: -72, -36, -23, -36, -72 → -23.0 (absolute gate removes -72).
        assertEquals(-23.0, measure(48000, listOf(10.0 to -72.0, 10.0 to -36.0, 60.0 to -23.0, 10.0 to -36.0, 10.0 to -72.0)).integratedLufs, 0.1)
        // Case 5: -26, -20, -26 (20, 20.1, 20 s) → -23.0.
        assertEquals(-23.0, measure(48000, listOf(20.0 to -26.0, 20.1 to -20.0, 20.0 to -26.0)).integratedLufs, 0.1)
    }

    @Test fun tech3342LoudnessRange() {
        assertEquals(10.0, measure(48000, listOf(20.0 to -20.0, 20.0 to -30.0)).lraLu, 1.0, "case 1")
        assertEquals(5.0, measure(48000, listOf(20.0 to -20.0, 20.0 to -15.0)).lraLu, 1.0, "case 2")
        assertEquals(20.0, measure(48000, listOf(20.0 to -40.0, 20.0 to -20.0)).lraLu, 1.0, "case 3")
    }

    @Test fun truePeakFindsInterSampleOvers() {
        // fs/4 sine with a 45° phase: samples at ±0.707·A, the waveform peaks at A (+3 dB above the samples).
        val r = measure(48000, listOf(5.0 to -6.0), freq = 12000.0, phase = PI / 4)
        assertEquals(-9.0, r.samplePeakDb, 0.1)
        assertEquals(-6.0, r.truePeakDb, 0.2)
        assertTrue(r.truePeakDb > r.samplePeakDb + 2.5)
    }

    @Test fun gainReachesTheTargetWithoutClipping() {
        val quiet = measure(48000, listOf(10.0 to -30.0))
        assertEquals(-18.0 - quiet.integratedLufs, quiet.gainDb(), 0.01, "room to spare: full gain")
        val loud = measure(48000, listOf(10.0 to -1.0))
        assertTrue(loud.truePeakDb + loud.gainDb() <= -1.0 + 1e-9, "never pushed above -1 dBTP")
        val a = measure(48000, listOf(20.0 to -20.0)); val b = measure(48000, listOf(20.0 to -30.0))
        val album = LoudnessResult.album(listOf(a, b))
        assertTrue(album.integratedLufs in b.integratedLufs..a.integratedLufs)
        assertEquals(a.truePeakDb, album.truePeakDb, 1e-9)
    }
}
