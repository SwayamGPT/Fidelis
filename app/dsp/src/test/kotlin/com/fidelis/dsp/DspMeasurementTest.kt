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

/**
 * The DSP measurement suite (run in CI on generated signals). Method: the prototype's frequency
 * response at 200 points (passband) and 300 points (stopband); tones at 1/3-octave centres
 * through the real resampler with a sine fit (window: whole steady-state segment, transient
 * excluded); THD+N as the RMS of the residual after removing the fitted tone.
 */
class DspMeasurementTest {
    private val ratios = listOf(44100 to 48000, 48000 to 44100, 88200 to 44100, 44100 to 96000)

    @Test fun passbandRippleAndStopbandPerQuality() {
        for (q in ResampleQuality.entries) for ((a, b) in ratios) {
            val r = Resampler(a, b, 1, q)
            val edge = r.passbandEdgeHz
            var ripple = 0.0
            for (i in 0..200) ripple = maxOf(ripple, abs(r.responseDb(edge * i / 200)))
            assertTrue(ripple <= q.rippleDb, "$q $a→$b: passband ripple $ripple dB > ${q.rippleDb}")
            val nyq = r.lowerRate / 2.0
            val top = minOf(a.toDouble() * r.l / 2, nyq * 4)
            var worst = -400.0
            for (i in 0..300) worst = maxOf(worst, r.responseDb(nyq + (top - nyq) * i / 300))
            assertTrue(worst <= -q.stopbandDb + 0.5, "$q $a→$b: stopband $worst dB > -${q.stopbandDb}")
        }
    }

    @Test fun linearPhaseAndPreRingingIsReported() {
        val r = Resampler(44100, 48000, 1, ResampleQuality.HIGH)
        val h = r.prototype
        for (i in h.indices) assertEquals(h[i], h[h.size - 1 - i], 1e-12, "symmetric impulse response at $i")
        val preRingMs = (h.size - 1) / 2.0 / (44100.0 * r.l) * 1000
        assertTrue(preRingMs in 0.1..20.0, "pre-ringing $preRingMs ms")
    }

    private fun tone(rate: Int, f: Double, amp: Double, n: Int) = DoubleArray(n) { amp * sin(2 * PI * f * it / rate) }

    /** Fitted amplitude at [f] and residual RMS. */
    private fun fit(x: DoubleArray, rate: Int, f: Double): Pair<Double, Double> {
        // Least squares on sin/cos (exact for any window length, unlike a plain projection).
        var ss = 0.0; var cc = 0.0; var sc = 0.0; var xs = 0.0; var xc = 0.0
        for (i in x.indices) {
            val si = sin(2 * PI * f * i / rate); val ci = cos(2 * PI * f * i / rate)
            ss += si * si; cc += ci * ci; sc += si * ci; xs += x[i] * si; xc += x[i] * ci
        }
        val det = ss * cc - sc * sc
        val s = (xs * cc - xc * sc) / det
        val c = (xc * ss - xs * sc) / det
        var res = 0.0
        for (i in x.indices) { val e = x[i] - s * sin(2 * PI * f * i / rate) - c * cos(2 * PI * f * i / rate); res += e * e }
        return sqrt(s * s + c * c) to sqrt(res / x.size)
    }

    private fun through(r: Resampler, x: DoubleArray): DoubleArray {
        val out = arrayOf(DoubleArray(r.maxOutput(x.size)))
        val n = r.process(arrayOf(x), x.size, out)
        return out[0].copyOf(n)
    }

    @Test fun thdPlusNAtThreeLevels() {
        for (level in listOf(-1.0, -20.0, -60.0)) {
            val amp = 10.0.pow(level / 20)
            val r = Resampler(44100, 48000, 1, ResampleQuality.HIGH)
            val y = through(r, tone(44100, 1000.0, amp, 44100))
            val steady = y.copyOfRange(4800, y.size - 4800)
            val (a, res) = fit(steady, 48000, 1000.0)
            assertEquals(amp, a, amp * 1e-4, "level $level dBFS")
            val thdn = 20 * log10(res / a)
            assertTrue(thdn < -110, "THD+N at $level dBFS: $thdn dB")
        }
    }

    @Test fun thirdOctaveSweepIsFlat() {
        val r = Resampler(44100, 96000, 1, ResampleQuality.HIGH)
        var f = 20.0
        while (f <= 20000) {
            val x = tone(44100, f, 0.5, 44100)
            val y = through(Resampler(44100, 96000, 1, ResampleQuality.HIGH), x)
            val (a, _) = fit(y.copyOfRange(9600, y.size - 9600), 96000, f)
            assertEquals(0.0, 20 * log10(a / 0.5), ResampleQuality.HIGH.rippleDb + 0.002, "gain at %.0f Hz".format(f))
            f *= 2.0.pow(1.0 / 3)
        }
        assertTrue(r.tapsPerPhase > 0)
    }

    @Test fun ditherIsUnbiasedTriangularAndSignalIndependent() {
        val chain = DspChain(DspSettings(enabled = true, preset = EqPreset("x", 0.0), headroomDb = 0.0), 48000, 1, 24)
        val n = 200_000
        var sum = 0.0; var sq = 0.0; var corr = 0.0
        for (i in 0 until n) {
            val sig = 0.3 * sin(2 * PI * 997 * i / 48000)
            val q = chain.toInt(sig, 16).toDouble()
            val err = q - sig * 32768
            sum += err; sq += err * err; corr += err * sig
        }
        val mean = sum / n; val variance = sq / n - mean * mean
        assertTrue(abs(mean) < 0.01, "mean error $mean LSB")
        // TPDF dither (variance 1/6) plus rounding (1/12) = 1/4 LSB².
        assertEquals(0.25, variance, 0.01, "error variance")
        assertTrue(abs(corr / n) < 0.001, "error correlates with the signal: ${corr / n}")
    }

    @Test fun oneHourHasNoDriftAndNoNaNs() {
        val r = Resampler(44100, 48000, 2, ResampleQuality.STANDARD)
        assertEquals(3600L * 48000, r.countOutput(3600L * 44100), "an hour of 44.1 kHz gives exactly an hour of 48 kHz")
        val x = arrayOf(DoubleArray(4410) { sin(it * 0.01) }, DoubleArray(4410) { cos(it * 0.013) })
        val out = arrayOf(DoubleArray(r.maxOutput(4410)), DoubleArray(r.maxOutput(4410)))
        repeat(600) { // 60 s processed
            val n = r.process(x, 4410, out)
            for (c in 0..1) for (i in 0 until n) assertTrue(out[c][i].isFinite())
        }
    }

    @Test fun ratePolicyPrefersTheSameFamilyAndTheLeastConversion() {
        val ddhifi = setOf(44100, 48000, 96000, 192000, 384000)
        assertEquals(44100, RatePolicy.choose(88200) { it in ddhifi })                 // same family, closest
        assertEquals(44100, RatePolicy.choose(176400) { it in ddhifi })
        assertEquals(96000, RatePolicy.choose(96000) { it in ddhifi })                 // exact
        val both = setOf(44100, 176400)
        assertEquals(176400, RatePolicy.choose(88200) { it in both })                  // equally close: keep the source band
        assertEquals(48000, RatePolicy.choose(96000) { it in setOf(44100, 48000) })   // same family beats "higher"
        assertEquals(48000, RatePolicy.choose(44100) { it in setOf(48000, 96000) })    // other family: least conversion
    }

    @Test fun stagesDoWhatTheySay() {
        val swap = DspChain(DspSettings(enabled = true, channelMap = ChannelMap.SWAP, headroomDb = 0.0), 48000, 2, 16)
        swap.process(arrayOf(IntArray(4) { 1000 }, IntArray(4) { -2000 }), 0, 4)
        assertEquals(-2000 / 32768.0, swap.output()[0][0], 1e-9); assertEquals(1000 / 32768.0, swap.output()[1][0], 1e-9)
        val mono = DspChain(DspSettings(enabled = true, channelMap = ChannelMap.MONO, headroomDb = 0.0), 48000, 2, 16)
        mono.process(arrayOf(IntArray(4) { 1000 }, IntArray(4) { 3000 }), 0, 4)
        assertEquals(2000 / 32768.0, mono.output()[1][0], 1e-9)
        // Bass management: a 40 Hz tone only on the left comes out on both channels; 5 kHz stays left.
        val bass = DspChain(DspSettings(enabled = true, bassMonoHz = 120.0, headroomDb = 0.0), 48000, 2, 16)
        val n = 48000
        fun rms(x: DoubleArray, from: Int) = sqrt(x.copyOfRange(from, x.size).sumOf { it * it } / (x.size - from))
        bass.process(arrayOf(IntArray(n) { (16000 * sin(2 * PI * 40 * it / 48000)).toInt() }, IntArray(n)), 0, n)
        val o = bass.output()
        assertEquals(rms(o[0], 24000), rms(o[1], 24000), rms(o[0], 24000) * 0.05)
        val hi = DspChain(DspSettings(enabled = true, bassMonoHz = 120.0, headroomDb = 0.0), 48000, 2, 16)
        hi.process(arrayOf(IntArray(n) { (16000 * sin(2 * PI * 5000 * it / 48000)).toInt() }, IntArray(n)), 0, n)
        assertTrue(rms(hi.output()[1], 24000) < rms(hi.output()[0], 24000) * 0.01)
        // Varispeed: ×1.25 at 48 kHz in and out shortens the output and reports the time scale.
        val fast = DspChain(DspSettings(enabled = true, speed = 1.25, headroomDb = 0.0), 48000, 1, 16)
        val produced = fast.process(arrayOf(IntArray(48000)), 0, 48000)
        assertEquals(38400.0, produced.toDouble(), 2.0); assertEquals(1.25, fast.timeScale)
    }

    /** Spectrum of the quantisation error (power in a band), for the dither comparison. */
    private fun errorBandPower(kind: DitherKind, loHz: Double, hiHz: Double): Pair<Double, Double> {
        val chain = DspChain(DspSettings(enabled = true, preset = EqPreset("x", 0.0), headroomDb = 0.0, ditherKind = kind), 48000, 1, 24)
        val n = 1 shl 16
        val re = DoubleArray(n); val im = DoubleArray(n)
        var mean = 0.0
        for (i in 0 until n) {
            val sig = 0.25 * sin(2 * PI * 997 * i / 48000)
            val e = chain.toInt(sig, 16) - sig * 32768
            re[i] = e; mean += e
        }
        // Plain DFT bins over the band (power, averaged).
        var p = 0.0; var k = 0
        var bin = (loHz * n / 48000).toInt()
        val step = 37
        while (bin < hiHz * n / 48000) {
            var a = 0.0; var b = 0.0
            for (i in 0 until n) { a += re[i] * cos(2 * PI * bin * i / n); b -= re[i] * sin(2 * PI * bin * i / n) }
            p += (a * a + b * b) / n; k++; bin += step
        }
        return p / k to mean / n
    }

    @Test fun shapedDitherMovesNoiseUpAndStaysUnbiased() {
        val (lowFlat, meanFlat) = errorBandPower(DitherKind.TPDF, 100.0, 4000.0)
        val (lowShaped, meanShaped) = errorBandPower(DitherKind.SHAPED, 100.0, 4000.0)
        val (highFlat, _) = errorBandPower(DitherKind.TPDF, 15000.0, 23000.0)
        val (highShaped, _) = errorBandPower(DitherKind.SHAPED, 15000.0, 23000.0)
        assertTrue(lowShaped < lowFlat / 4, "shaped noise below 4 kHz: $lowShaped vs flat $lowFlat")
        assertTrue(highShaped > highFlat, "shaped noise above 15 kHz: $highShaped vs flat $highFlat")
        assertTrue(abs(meanFlat) < 0.02 && abs(meanShaped) < 0.02, "means $meanFlat $meanShaped")
    }

    @Test fun limiterKeepsTruePeakUnderTheCeilingAndIsTransparentBelowIt() {
        fun run(limit: Boolean, amp: Double): Pair<LoudnessResult, DoubleArray> {
            val eq = EqPreset("boost", 0.0, listOf(EqFilter(FilterType.PEAKING, 3000.0, 6.0, 1.0)))
            val chain = DspChain(DspSettings(enabled = true, preset = eq, headroomDb = 0.0, limiter = limit), 48000, 2, 24)
            val meter = Loudness(48000, 2)
            val out = ArrayList<Double>()
            val block = 1000
            var t = 0
            repeat(48) {
                val s = Array(2) { c -> IntArray(block) { i -> (amp * 8388607 * sin(2 * PI * (2990.0 + 13 * c) * (t + i) / 48000 + PI / 5)).toInt() } }
                val n = chain.process(s, 0, block)
                val o = chain.output()
                meter.add(arrayOf(o[0].copyOf(n), o[1].copyOf(n)), n)
                for (i in 0 until n) out += o[0][i]
                t += block
            }
            return meter.result() to out.toDoubleArray()
        }
        val (hot, _) = run(true, 0.9)
        assertTrue(hot.truePeakDb <= -1.0, "limited true peak ${hot.truePeakDb} dBTP")
        val (unlimited, _) = run(false, 0.9)
        assertTrue(unlimited.truePeakDb > 0, "without the limiter the boost overs: ${unlimited.truePeakDb}")
        // Quiet signal: the limiter changes nothing.
        val (_, a) = run(true, 0.05); val (_, b) = run(false, 0.05)
        for (i in a.indices) assertEquals(b[i], a[i], 0.0)
    }
}
