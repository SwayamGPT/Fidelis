package com.fidelis.library.inspect

import com.fidelis.codec.flac.FlacWriter
import com.fidelis.dsp.ResampleQuality
import com.fidelis.dsp.Resampler
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InspectorTest {
    /** Music-like stereo: harmonic notes with envelopes, cymbal-like noise bursts, a quiet noise bed. */
    private fun music(rate: Int, seconds: Double, seed: Int): Array<DoubleArray> {
        val rnd = Random(seed)
        val n = (rate * seconds).toInt()
        val l = DoubleArray(n); val r = DoubleArray(n)
        var t = 0
        while (t < n) {
            val len = (rate * (0.2 + rnd.nextDouble() * 0.4)).toInt()
            val f0 = 110.0 * 2.0.pow(rnd.nextInt(36) / 12.0)
            val pan = rnd.nextDouble()
            val hmax = ((rate / 2 * 0.98) / f0).toInt()
            for (i in 0 until minOf(len * 2, n - t)) {
                val env = exp(-3.0 * i / len) * minOf(1.0, i / 200.0)
                var s = 0.0
                var h = 1
                while (h <= hmax) { s += sin(2 * PI * f0 * h * i / rate + h) / h.toDouble().pow(1.1); h++ }
                l[t + i] += 0.12 * env * s * pan; r[t + i] += 0.12 * env * s * (1 - pan)
            }
            // Cymbal: white noise burst.
            if (rnd.nextDouble() < 0.6) for (i in 0 until minOf(len, n - t)) {
                val e = 0.08 * exp(-8.0 * i / len)
                l[t + i] += e * (rnd.nextDouble() * 2 - 1); r[t + i] += e * (rnd.nextDouble() * 2 - 1)
            }
            t += len
        }
        for (i in 0 until n) { l[i] += 0.002 * (rnd.nextDouble() * 2 - 1); r[i] += 0.002 * (rnd.nextDouble() * 2 - 1) }
        return arrayOf(l, r)
    }

    private fun flac(ch: Array<DoubleArray>, rate: Int, bits: Int, shift: Int = 0, dither: Boolean = false, seed: Int = 1): ByteArray {
        val rnd = Random(seed)
        val full = (1L shl (bits - 1 - shift)).toDouble()
        val n = ch[0].size
        val pcm = IntArray(n * 2) { k ->
            val v = ch[k % 2][k / 2] * full + if (dither) rnd.nextDouble() - rnd.nextDouble() else 0.0
            (v.roundToInt().coerceIn(-full.toInt(), full.toInt() - 1)) shl shift
        }
        return ByteArrayOutputStream().also { FlacWriter.write(it, pcm, rate, 2, bits) }.toByteArray()
    }

    private fun resample(ch: Array<DoubleArray>, from: Int, to: Int): Array<DoubleArray> {
        val r = Resampler(from, to, 2, ResampleQuality.HIGH)
        val out = arrayOf(DoubleArray(r.maxOutput(ch[0].size)), DoubleArray(r.maxOutput(ch[0].size)))
        val k = r.process(ch, ch[0].size, out)
        return arrayOf(out[0].copyOf(k), out[1].copyOf(k))
    }

    /**
     * A test-only lossy codec: MDCT (576-sample hop, sine window), a 16 kHz low-pass, coarse
     * per-band quantisation and zeroed bands (as low-bitrate encoders do), then decoded.
     */
    private fun lossy(ch: Array<DoubleArray>, rate: Int, lowpass: Double = 16000.0, seed: Int = 3): Array<DoubleArray> {
        val hop = 576; val len = 2 * hop
        val w = DoubleArray(len) { sin(PI * (it + 0.5) / len) }
        val cosT = Array(hop) { k -> DoubleArray(len) { n -> cos(PI / hop * (n + 0.5 + hop / 2.0) * (k + 0.5)) } }
        val rnd = Random(seed)
        return Array(ch.size) { c ->
            val x = ch[c]; val y = DoubleArray(x.size)
            val coef = DoubleArray(hop)
            var m = -hop
            while (m + len <= x.size + hop) {
                for (k in 0 until hop) {
                    var s = 0.0; val ct = cosT[k]
                    for (n in 0 until len) { val i = m + n; if (i in x.indices) s += w[n] * x[i] * ct[n] }
                    coef[k] = s
                }
                val bandW = 16
                val bands = hop / bandW
                val energies = DoubleArray(bands) { b -> (b * bandW until (b + 1) * bandW).sumOf { coef[it] * coef[it] } }
                val mean = energies.average()
                for (b in 0 until bands) {
                    val fLo = b * bandW * rate / 2.0 / hop
                    val zero = fLo >= lowpass || energies[b] < mean * 0.002 || (fLo > 8000 && rnd.nextDouble() < 0.15)
                    val step = sqrt(energies[b] / bandW) * 0.35 + 1e-12
                    for (k in b * bandW until (b + 1) * bandW) coef[k] = if (zero) 0.0 else Math.round(coef[k] / step) * step
                }
                for (n in 0 until len) {
                    val i = m + n; if (i !in y.indices) continue
                    var s = 0.0
                    for (k in 0 until hop) s += coef[k] * cosT[k][n]
                    y[i] += w[n] * s * 2.0 / hop
                }
                m += hop
            }
            y
        }
    }

    private fun inspect(b: ByteArray) = Inspector.inspect(com.fidelis.codec.flac.ByteArraySource(b))

    @Test fun mdctRoundTripIsTransparentWithoutQuantisation() {
        // Sanity for the test codec itself: without quantisation it reconstructs the input.
        val x = music(44100, 0.5, 9)
        val hop = 576; val len = 2 * hop
        val w = DoubleArray(len) { sin(PI * (it + 0.5) / len) }
        val y = DoubleArray(x[0].size); val coef = DoubleArray(hop)
        var m = -hop
        while (m + len <= x[0].size + hop) {
            for (k in 0 until hop) { var s = 0.0; for (n in 0 until len) { val i = m + n; if (i in x[0].indices) s += w[n] * x[0][i] * cos(PI / hop * (n + 0.5 + hop / 2.0) * (k + 0.5)) }; coef[k] = s }
            for (n in 0 until len) { val i = m + n; if (i !in y.indices) continue; var s = 0.0; for (k in 0 until hop) s += coef[k] * cos(PI / hop * (n + 0.5 + hop / 2.0) * (k + 0.5)); y[i] += w[n] * s * 2.0 / hop }
            m += hop
        }
        for (i in hop until x[0].size - hop) assertEquals(x[0][i], y[i], 1e-9)
    }

    @Test fun genuineWidebandMasterIsClean() {
        val r = inspect(flac(music(44100, 6.0, 1), 44100, 24))
        assertEquals(Confidence.CONFIRMED, r.integrity.confidence); assertTrue(!r.integrity.problem)
        assertTrue(!r.bitDepth.problem, r.bitDepth.verdict)
        assertTrue(r.bandwidth.verdict.startsWith("Wideband"), r.toText() + r.metrics)
        assertTrue(!r.lossy.problem, r.toText() + r.metrics)
        assertEquals("Verified 24-bit / 44.1 kHz", r.chip)
    }

    @Test fun paddedBitsAreConfirmed() {
        val r = inspect(flac(music(44100, 2.0, 2), 44100, 24, shift = 8))
        assertTrue(r.bitDepth.problem); assertEquals(Confidence.CONFIRMED, r.bitDepth.confidence)
        assertTrue(r.bitDepth.verdict.startsWith("16-bit audio in a 24-bit file"), r.bitDepth.verdict)
    }

    @Test fun damageIsConfirmedAndRejectedByDefault() {
        val b = flac(music(44100, 2.0, 3), 44100, 16)
        b[b.size / 2] = (b[b.size / 2].toInt() xor 0x55).toByte()
        val r = inspect(b)
        assertTrue(r.integrity.problem, r.toText()); assertEquals(Confidence.CONFIRMED, r.integrity.confidence)
        assertNotEquals(null, InspectPolicy.DEFAULT.rejects(r))
        assertEquals("Damaged", r.chip)
    }

    @Test fun upscaledFileIsStrongAndAGenuineHighRateFileIsNot() {
        val up = inspect(flac(resample(music(44100, 5.0, 4), 44100, 96000), 96000, 24))
        assertEquals(Confidence.STRONG, up.upscaled.confidence, up.toText() + up.metrics); assertTrue(up.upscaled.problem)
        val real = inspect(flac(music(96000, 5.0, 4), 96000, 24))
        assertTrue(!real.upscaled.problem, real.toText() + real.metrics)
        assertTrue(real.bandwidth.verdict.startsWith("Wideband"))
    }

    @Test fun lossyRoundTripIsStrongAndRejectedOnlyWhenAsked() {
        val r = inspect(flac(lossy(music(44100, 6.0, 5), 44100), 44100, 16, dither = true))
        assertEquals(Confidence.STRONG, r.lossy.confidence, r.toText() + r.metrics)
        assertNull(InspectPolicy.DEFAULT.rejects(r), "by default only damage is rejected")
        assertNotEquals(null, InspectPolicy.REJECT_STRONG_LOSSY.rejects(r))
        assertEquals("Likely lossy source", r.chip)
    }

    /**
     * Calibration: genuine masters that look "suspicious" to naive tools (band-limited by a
     * clean low-pass, dithered 16-bit, noisy 24-bit, high-rate) must never reach Strong.
     */
    @Test fun falsePositiveCalibrationOnGenuineMasters() {
        var strong = 0; var weak = 0; var total = 0
        val lines = mutableListOf<String>()
        for (seed in 10 until 16) {
            val m = music(44100, 4.0, seed)
            val corpus = listOf(
                "wideband 24" to flac(m, 44100, 24),
                "dithered 16" to flac(m, 44100, 16, dither = true, seed = seed),
                "band-limited 16k master" to flac(resample(resample(m, 44100, 32000), 32000, 44100), 44100, 24),
                "band-limited 20k master" to flac(resample(resample(m, 44100, 44100 * 9 / 10), 44100 * 9 / 10, 44100), 44100, 24),
                "noisy 24" to flac(Array(2) { c -> DoubleArray(m[c].size) { m[c][it] + 0.01 * (Random(seed * 7 + it).nextDouble() - 0.5) } }, 44100, 24),
            )
            for ((name, b) in corpus) {
                val r = inspect(b); total++
                if (r.lossy.confidence == Confidence.STRONG || r.upscaled.confidence == Confidence.STRONG) { strong++; lines += "$name/$seed: ${r.metrics}" }
                if (r.lossy.confidence == Confidence.WEAK) weak++
            }
        }
        println("Inspector calibration: $total genuine files, $strong Strong, $weak Weak (lossy)")
        assertEquals(0, strong, "false positives: $lines")
    }

    @Test fun lossyDetectionRateOnTheCodecCorpus() {
        var found = 0
        for (seed in 20 until 24) {
            val r = inspect(flac(lossy(music(44100, 4.0, seed), 44100, lowpass = listOf(16000.0, 17000.0, 18000.0, 19000.0)[seed - 20], seed = seed), 44100, 16, dither = true))
            if (r.lossy.confidence == Confidence.STRONG) found++
        }
        println("Inspector lossy detection: $found/4")
        assertTrue(found >= 3, "lossy detection $found/4")
    }
}
