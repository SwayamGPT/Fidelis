package com.fidelis.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DspTest {
    private val fs = 48000.0

    @Test fun cookbookResponsesHitTheirTargets() {
        val pk = Coefficients.of(EqFilter(FilterType.PEAKING, 1000.0, 6.0, 1.0), fs)
        assertEquals(6.0, pk.magnitudeDb(1000.0, fs), 0.01)
        assertEquals(0.0, pk.magnitudeDb(20.0, fs), 0.05)
        val ls = Coefficients.of(EqFilter(FilterType.LOW_SHELF, 100.0, -4.0, 0.7), fs)
        assertEquals(-4.0, ls.magnitudeDb(10.0, fs), 0.1)
        assertEquals(0.0, ls.magnitudeDb(10000.0, fs), 0.05)
        val hs = Coefficients.of(EqFilter(FilterType.HIGH_SHELF, 8000.0, 3.0, 0.7), fs)
        assertEquals(3.0, hs.magnitudeDb(20000.0, fs), 0.2)
        val lp = Coefficients.of(EqFilter(FilterType.LOW_PASS, 1000.0, q = 0.707), fs)
        assertEquals(-3.0, lp.magnitudeDb(1000.0, fs), 0.05)
        assertTrue(lp.magnitudeDb(10000.0, fs) < -35)
        assertEquals(Coefficients.IDENTITY, Coefficients.of(EqFilter(FilterType.PEAKING, 1000.0, 6.0, enabled = false), fs))
    }

    @Test fun processingMatchesTheAnalyticResponse() {
        val f = EqFilter(FilterType.PEAKING, 2000.0, -6.0, 2.0)
        val b = Biquad(Coefficients.of(f, fs), 1)
        val n = 48000
        var inE = 0.0; var outE = 0.0
        for (i in 0 until n) {
            val x = sin(2 * PI * 2000 * i / fs)
            val y = b.process(0, x)
            if (i > 4800) { inE += x * x; outE += y * y }
        }
        assertEquals(-6.0, 10 * log10(outE / inE), 0.05)
    }

    @Test fun parsesAutoEqParametricText() {
        val text = """
            Preamp: -6.4 dB
            Filter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.70
            Filter 2: ON PK Fc 2,437 Hz Gain -3.1 dB Q 1.41
            Filter 3: OFF PK Fc 6000 Hz Gain 2.0 dB Q 2.00
            Filter 4: ON HSC Fc 10000 Hz Gain -2.0 dB Q 0.70
            Filter 5: ON BP Fc 100 Hz
            Nonsense line
        """.trimIndent()
        val (p, problems) = EqPreset.parseAutoEq("Moondrop Chu II", text)
        assertEquals(-6.4, p.preampDb)
        assertEquals(4, p.filters.size)
        assertEquals(FilterType.LOW_SHELF, p.filters[0].type)
        assertEquals(2.437, p.filters[1].frequency, 1e-9) // decimal comma
        assertEquals(false, p.filters[2].enabled)
        assertEquals(2, problems.size, "unsupported and unknown lines are reported: $problems")
        assertTrue(p.maxBoostDb() in 5.0..6.0)
    }

    /** Least-squares fit of a sine at [freq]; returns the residual in dB relative to the signal. */
    private fun residualDb(x: DoubleArray, freq: Double, rate: Double): Double {
        var ss = 0.0; var cc = 0.0; var sc = 0.0; var xs = 0.0; var xc = 0.0
        for (i in x.indices) { val s = sin(2 * PI * freq * i / rate); val c = cos(2 * PI * freq * i / rate); ss += s * s; cc += c * c; sc += s * c; xs += x[i] * s; xc += x[i] * c }
        val det = ss * cc - sc * sc
        val a = (xs * cc - xc * sc) / det; val b = (xc * ss - xs * sc) / det
        var sig = 0.0; var res = 0.0
        for (i in x.indices) { val fit = a * sin(2 * PI * freq * i / rate) + b * cos(2 * PI * freq * i / rate); sig += fit * fit; res += (x[i] - fit) * (x[i] - fit) }
        return 10 * log10(res / sig)
    }

    @Test fun resamplerKeepsFrequencyAndIsClean() {
        for ((inR, outR) in listOf(44100 to 48000, 48000 to 44100, 44100 to 96000, 96000 to 48000)) {
            val r = Resampler(inR, outR, 1)
            val n = inR // 1 s
            val input = arrayOf(DoubleArray(n) { 0.5 * sin(2 * PI * 1000 * it / inR) })
            val out = arrayOf(DoubleArray(r.maxOutput(n)))
            // Feed in uneven chunks like the engine does.
            var produced = 0; var i = 0
            val chunk = arrayOf(DoubleArray(4096)); val tmp = arrayOf(DoubleArray(r.maxOutput(4096)))
            while (i < n) {
                val c = minOf(4096 - (i % 7), n - i)
                System.arraycopy(input[0], i, chunk[0], 0, c)
                val k = r.process(chunk, c, tmp)
                System.arraycopy(tmp[0], 0, out[0], produced, k); produced += k; i += c
            }
            assertTrue(abs(produced - outR) <= 2, "$inR->$outR produced $produced")
            val steady = out[0].copyOfRange(outR / 10, produced - outR / 10)
            val res = residualDb(steady, 1000.0, outR.toDouble())
            assertTrue(res < -80, "$inR->$outR residual $res dB")
            val rms = sqrt(steady.sumOf { it * it } / steady.size)
            assertEquals(0.5 / sqrt(2.0), rms, 0.005, "unity gain")
        }
    }

    @Test fun chainAppliesPreampDithersAndCountsClipping() {
        val s = DspSettings(enabled = true, preset = EqPreset("flat -6", -6.0206), headroomDb = 0.0)
        val chain = DspChain(s, 48000, 1, 16)
        // Default headroom: -1 dB on top while processing.
        val withHeadroom = DspChain(s.copy(headroomDb = -1.0), 48000, 1, 16)
        withHeadroom.process(arrayOf(IntArray(10) { 16384 }), 0, 10)
        assertEquals(0.25 * 10.0.pow(-1.0 / 20), withHeadroom.output()[0][5], 1e-6)
        val inp = arrayOf(IntArray(1000) { 16384 }) // 0.5 FS
        val n = chain.process(inp, 0, 1000)
        assertEquals(1000, n)
        val v = chain.output()[0][10]
        assertEquals(0.25, v, 1e-6)
        val ints = (0 until 1000).map { chain.toInt(chain.output()[0][it], 16) }
        assertTrue(ints.all { abs(it - 8192) <= 1 }, "TPDF dither stays within ±1 LSB")
        assertTrue(ints.toSet().size > 1, "dither is actually applied")
        assertEquals(0, chain.clipped)
        val hot = DspChain(DspSettings(true, EqPreset("hot", 6.0)), 48000, 1, 16)
        hot.process(arrayOf(IntArray(10) { 30000 }), 0, 10)
        repeat(10) { hot.toInt(hot.output()[0][it], 24) }
        assertEquals(10, hot.clipped)
        assertTrue("preamp +6.0 dB" in hot.description)
    }

    @Test fun settingsActiveOnlyWithSomethingToDo() {
        assertTrue(!DspSettings(enabled = true).active)
        assertTrue(!DspSettings(enabled = false, preset = EqPreset("x", -3.0)).active)
        assertTrue(DspSettings(enabled = true, outputRate = 48000).active)
    }

    @Test fun storeKeepsSettingsPerDeviceAndDefaultsToOff() {
        val dir = kotlin.io.path.createTempDirectory("dsp").toFile()
        try {
            val f = java.io.File(dir, "dsp.json")
            val st = DspStore(f)
            kotlin.test.assertFalse(st.settings("usb:dac").active)
            val p = EqPreset("Chu II", -4.0, listOf(EqFilter(FilterType.PEAKING, 1000.0, 3.0, 1.0)))
            st.savePreset(p)
            st.setSettings("usb:dac", DspSettings(enabled = true, preset = p))
            val again = DspStore(f)
            kotlin.test.assertTrue(again.settings("usb:dac").active)
            kotlin.test.assertFalse(again.settings("speaker").active)
            kotlin.test.assertEquals(listOf("Chu II"), again.profiles().presets.map { it.name })
        } finally { dir.deleteRecursively() }
    }
}
