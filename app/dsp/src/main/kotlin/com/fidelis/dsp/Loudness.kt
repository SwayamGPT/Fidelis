package com.fidelis.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

/** One file's loudness (EBU R128 / ITU-R BS.1770-4). */
data class LoudnessResult(
    /** Integrated loudness (LUFS); -inf for silence. */
    val integratedLufs: Double,
    /** Loudness range (LU), EBU Tech 3342. */
    val lraLu: Double,
    /** True peak (dBTP), 4× oversampled. */
    val truePeakDb: Double,
    /** Sample peak (dBFS). */
    val samplePeakDb: Double,
    /** Gated 400 ms block energies (for album loudness). */
    internal val blocks: DoubleArray = DoubleArray(0),
) {
    /** Gain (dB) to reach [targetLufs], limited so the true peak stays at or below [ceilingDbtp]. */
    fun gainDb(targetLufs: Double = TARGET_LUFS, ceilingDbtp: Double = -1.0): Double {
        if (integratedLufs.isInfinite()) return 0.0
        return minOf(targetLufs - integratedLufs, ceilingDbtp - truePeakDb)
    }

    companion object {
        /** ReplayGain 2.0 reference level. */
        const val TARGET_LUFS = -18.0

        /** Album loudness: all tracks' blocks gated together (BS.1770 on the concatenation). */
        fun album(tracks: List<LoudnessResult>): LoudnessResult {
            val all = tracks.flatMap { it.blocks.asList() }.toDoubleArray()
            return LoudnessResult(Loudness.gatedLoudness(all), Double.NaN,
                tracks.maxOfOrNull { it.truePeakDb } ?: Double.NEGATIVE_INFINITY, tracks.maxOfOrNull { it.samplePeakDb } ?: Double.NEGATIVE_INFINITY, all)
        }
    }
}

/**
 * Streaming BS.1770-4 meter: K-weighting (pre-filter shelf + RLB high-pass, designed for any
 * sample rate), 400 ms blocks with 75% overlap, absolute (-70 LUFS) and relative (-10 LU) gates;
 * LRA from 3 s windows (EBU Tech 3342); true peak by 4× oversampling (the resampler, High).
 * Channel weights: 1.0 for L, R, C; 1.41 for surrounds (channels 4 and 5 of 5.x).
 */
class Loudness(private val rate: Int, private val channels: Int) {
    private val shelf = Array(channels) { Bq(shelfCoeffs(rate)) }
    private val hp = Array(channels) { Bq(highpassCoeffs(rate)) }
    private val weights = DoubleArray(channels) { c -> if (channels >= 5 && (c == 4 || c == 5)) 1.41 else if (channels >= 4 && c == 3) 0.0 else 1.0 }
    // 100 ms sub-blocks: a 400 ms block is 4 of them, a 3 s window 30.
    private val sub = rate / 10
    private var subPos = 0
    private val subAcc = DoubleArray(channels)
    private val subs = ArrayList<DoubleArray>()
    private val oversampler = Resampler(rate, rate * 4, channels, ResampleQuality.HIGH)
    private val osIn = Array(channels) { DoubleArray(1024) }
    private val osOut = Array(channels) { DoubleArray(oversampler.maxOutput(1024)) }
    private var osFill = 0
    private var truePeak = 0.0
    private var samplePeak = 0.0

    /** Adds [n] frames ([channel][frame], full scale = 1.0). */
    fun add(x: Array<DoubleArray>, n: Int) {
        for (i in 0 until n) {
            for (c in 0 until channels) {
                val v = x[c][i]
                val a = abs(v); if (a > samplePeak) samplePeak = a
                val y = hp[c].process(shelf[c].process(v))
                subAcc[c] += y * y
                osIn[c][osFill] = v
            }
            if (++osFill == 1024) flushOversampler()
            if (++subPos == sub) { subs += subAcc.copyOf(); subAcc.fill(0.0); subPos = 0 }
        }
    }

    private fun flushOversampler() {
        val k = oversampler.process(osIn, osFill, osOut)
        for (c in 0 until channels) for (i in 0 until k) { val a = abs(osOut[c][i]); if (a > truePeak) truePeak = a }
        osFill = 0
    }

    fun result(): LoudnessResult {
        if (osFill > 0) flushOversampler()
        // Flush the oversampler's delay with silence so the last samples' peaks are seen.
        repeat(4) { for (c in 0 until channels) osIn[c].fill(0.0); osFill = 1024; flushOversampler() }
        val blocks = ArrayList<Double>()
        var i = 0
        while (i + 4 <= subs.size) { blocks += energy(i, 4); i++ }
        val integrated = gatedLoudness(blocks.toDoubleArray())
        // LRA: 3 s windows every 100 ms, absolute gate -70, relative -20, 10th..95th percentile.
        val st = ArrayList<Double>()
        i = 0
        while (i + 30 <= subs.size) { st += energy(i, 30); i++ }
        val stAbs = st.filter { lufs(it) > -70 }
        val lra = if (stAbs.isEmpty()) 0.0 else {
            val rel = lufs(stAbs.average()) - 20
            val kept = stAbs.map { lufs(it) }.filter { it > rel }.sorted()
            if (kept.size < 2) 0.0 else percentile(kept, 0.95) - percentile(kept, 0.10)
        }
        return LoudnessResult(integrated, lra, 20 * log10(max(truePeak, samplePeak).coerceAtLeast(1e-20)), 20 * log10(samplePeak.coerceAtLeast(1e-20)), blocks.toDoubleArray())
    }

    /** Weighted mean square of [count] sub-blocks starting at [from]. */
    private fun energy(from: Int, count: Int): Double {
        var z = 0.0
        for (c in 0 until channels) {
            var s = 0.0
            for (k in from until from + count) s += subs[k][c]
            z += weights[c] * s / (count * sub)
        }
        return z
    }

    private class Bq(private val k: DoubleArray) {
        private var z1 = 0.0; private var z2 = 0.0
        fun process(x: Double): Double {
            val y = k[0] * x + z1
            z1 = k[1] * x - k[3] * y + z2
            z2 = k[2] * x - k[4] * y
            return y
        }
    }

    companion object {
        fun lufs(meanSquare: Double) = -0.691 + 10 * log10(meanSquare.coerceAtLeast(1e-30))

        internal fun gatedLoudness(blocks: DoubleArray): Double {
            val abs = blocks.filter { lufs(it) > -70 }
            if (abs.isEmpty()) return Double.NEGATIVE_INFINITY
            val rel = lufs(abs.average()) - 10
            val kept = abs.filter { lufs(it) > rel }
            return if (kept.isEmpty()) Double.NEGATIVE_INFINITY else lufs(kept.average())
        }

        private fun percentile(sorted: List<Double>, p: Double): Double {
            val pos = p * (sorted.size - 1)
            val lo = pos.toInt(); val hi = minOf(lo + 1, sorted.size - 1)
            return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo)
        }

        /** BS.1770 stage 1 (high shelf) for any rate: b0 b1 b2 a1 a2 (a0 = 1). From the analog prototype as in libebur128. */
        internal fun shelfCoeffs(rate: Int): DoubleArray {
            val f0 = 1681.974450955533; val g = 3.999843853973347; val q = 0.7071752369554196
            val k = tan(PI * f0 / rate)
            val vh = 10.0.pow(g / 20); val vb = vh.pow(0.4996667741545416)
            val a0 = 1 + k / q + k * k
            return doubleArrayOf((vh + vb * k / q + k * k) / a0, 2 * (k * k - vh) / a0, (vh - vb * k / q + k * k) / a0,
                2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
        }

        /** BS.1770 stage 2 (RLB high-pass) for any rate. */
        internal fun highpassCoeffs(rate: Int): DoubleArray {
            val f0 = 38.13547087602444; val q = 0.5003270373238773
            val k = tan(PI * f0 / rate)
            val a0 = 1 + k / q + k * k
            return doubleArrayOf(1.0, -2.0, 1.0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
        }
    }
}

/** Scans a whole stream of integer PCM frames (as decoded) into a [LoudnessResult]. */
class LoudnessScanner(rate: Int, private val channels: Int, private val bits: Int) {
    private val meter = Loudness(rate, channels)
    private var buf = Array(channels) { DoubleArray(4096) }

    fun add(samples: Array<IntArray>, count: Int) {
        if (buf[0].size < count) buf = Array(channels) { DoubleArray(count) }
        val scale = 1.0 / (1L shl (bits - 1))
        for (c in 0 until channels) { val s = samples[c]; val b = buf[c]; for (i in 0 until count) b[i] = s[i] * scale }
        meter.add(buf, count)
    }

    fun result(): LoudnessResult = meter.result()
}

