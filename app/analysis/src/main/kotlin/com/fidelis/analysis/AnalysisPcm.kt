package com.fidelis.analysis

/**
 * Analysis PCM (C10): a deterministic conversion of integer PCM, never hashed.
 *
 * - Samples become float64 as `v / 2^(bits−1)`.
 * - Downmix: mono is the mean of all channels in stored order; stereo is (L+R)/2. With a known layout
 *   (6 = 5.1, 8 = 7.1, WAVE order: FL FR FC LFE …) the LFE channel (index 3) is dropped and the rest
 *   averaged. Fixed coefficients, no normalisation.
 * - Phase check (stereo and up): when the L/R correlation over the window is below −0.5, the window is
 *   flagged `phaseAnomaly`; onset and energy features then use the mid of the |L| and |R| envelopes, and
 *   chroma uses L alone.
 * - Clipping is measured on the integers: runs of ≥ 3 consecutive samples at exactly the format's maximum
 *   or minimum. `nearFullScale` counts samples with |x| ≥ −0.1 dBFS (information only).
 */
object AnalysisPcm {
    const val PHASE_THRESHOLD = -0.5
    private val NEAR_FULL_SCALE = Math.pow(10.0, -0.1 / 20.0)

    class Window(
        /** The downmix (mean of channels, LFE dropped for known layouts). */
        val mono: DoubleArray,
        /** What onset and energy features use: [mono], or the mid of |L| and |R| when [phaseAnomaly]. */
        val onsetSignal: DoubleArray,
        /** What chroma uses: [mono], or L alone when [phaseAnomaly]. */
        val chromaSignal: DoubleArray,
        val phaseAnomaly: Boolean,
        /** L/R correlation (NaN for mono or silence). */
        val correlation: Double,
        /** Samples in clipping runs (≥ 3 at exactly full scale), over all channels. */
        val clippedSamples: Long,
        /** Samples with |x| ≥ −0.1 dBFS, over all channels. */
        val nearFullScaleSamples: Long,
        val totalSamples: Long,
    )

    fun scale(bits: Int): Double = StrictMath.scalb(1.0, bits - 1)

    /** True for the channel counts with a known layout whose index 3 is LFE. */
    fun hasLfe(channels: Int) = channels == 6 || channels == 8

    /**
     * Pass 1 over a window: the L/R correlation (phase decision), clipping runs (carried across chunks) and
     * near-full-scale samples. Feed chunks in order, then [finish].
     */
    class Accumulator(private val channels: Int, private val bits: Int) {
        private val inv = 1.0 / scale(bits)
        private val max = (1L shl (bits - 1)) - 1
        private val min = -(1L shl (bits - 1))
        private val runs = IntArray(channels); private val runSign = IntArray(channels)
        private var sa = 0.0; private var sb = 0.0; private var sab = 0.0; private var saa = 0.0; private var sbb = 0.0; private var n = 0L
        var clipped = 0L; private set
        var near = 0L; private set
        var samples = 0L; private set

        fun feed(interleaved: IntArray, frames: Int) {
            for (f in 0 until frames) {
                for (c in 0 until channels) {
                    val v = interleaved[f * channels + c]
                    val x = v * inv
                    if (Math.abs(x) >= NEAR_FULL_SCALE) near++
                    val sign = when (v.toLong()) { max -> 1; min -> -1; else -> 0 }
                    if (sign != 0 && sign == runSign[c]) runs[c]++ else { if (runs[c] >= 3) clipped += runs[c]; runs[c] = if (sign != 0) 1 else 0; runSign[c] = sign }
                }
                if (channels >= 2) {
                    val a = interleaved[f * channels] * inv; val b = interleaved[f * channels + 1] * inv
                    sa += a; sb += b; sab += a * b; saa += a * a; sbb += b * b
                }
                n++
            }
            samples += frames.toLong() * channels
        }

        /** Ends the window: closes open clipping runs; returns the L/R correlation (NaN for mono or silence). */
        fun finish(): Double {
            for (c in 0 until channels) { if (runs[c] >= 3) clipped += runs[c]; runs[c] = 0; runSign[c] = 0 }
            if (channels < 2 || n == 0L) return Double.NaN
            val cov = sab - sa * sb / n; val va = saa - sa * sa / n; val vb = sbb - sb * sb / n
            if (va <= 1e-24 || vb <= 1e-24) return Double.NaN
            return cov / StrictMath.sqrt(va * vb)
        }
    }

    /** True when [correlation] marks a phase-inverted window (stereo and up). */
    fun anomalous(channels: Int, correlation: Double) = channels >= 2 && !correlation.isNaN() && correlation < PHASE_THRESHOLD

    /** Pass 2: one chunk's downmix, onset/energy signal and chroma signal, given the window's phase decision. */
    fun convertChunk(interleaved: IntArray, frames: Int, channels: Int, bits: Int, anomaly: Boolean): Triple<DoubleArray, DoubleArray, DoubleArray> {
        val inv = 1.0 / scale(bits)
        val lfe = hasLfe(channels)
        val usedCount = if (lfe) channels - 1 else channels
        val mono = DoubleArray(frames)
        val left = DoubleArray(frames); val right = DoubleArray(frames)
        for (f in 0 until frames) {
            var sum = 0.0
            for (c in 0 until channels) {
                val x = interleaved[f * channels + c] * inv
                if (!(lfe && c == 3)) sum += x
                if (c == 0) left[f] = x
                if (c == 1) right[f] = x
            }
            mono[f] = if (channels == 2) (left[f] + right[f]) / 2.0 else sum / usedCount
        }
        val onset = if (anomaly) DoubleArray(frames) { (Math.abs(left[it]) + Math.abs(right[it])) / 2.0 } else mono
        val chroma = if (anomaly) left else mono
        return Triple(mono, onset, chroma)
    }

    /** A whole window at once (the two passes over one array): used by the reference vectors and small inputs. */
    fun convert(interleaved: IntArray, frames: Int, channels: Int, bits: Int): Window {
        val acc = Accumulator(channels, bits)
        acc.feed(interleaved, frames)
        val corr = acc.finish()
        val anomaly = anomalous(channels, corr)
        val (mono, onset, chroma) = convertChunk(interleaved, frames, channels, bits, anomaly)
        return Window(mono, onset, chroma, anomaly, corr, acc.clipped, acc.near, acc.samples)
    }

    /** Pearson correlation of [a] and [b]; NaN when either is silent. */
    fun correlation(a: DoubleArray, b: DoubleArray): Double {
        val n = a.size
        if (n == 0) return Double.NaN
        var ma = 0.0; var mb = 0.0
        for (i in 0 until n) { ma += a[i]; mb += b[i] }
        ma /= n; mb /= n
        var sab = 0.0; var saa = 0.0; var sbb = 0.0
        for (i in 0 until n) { val x = a[i] - ma; val y = b[i] - mb; sab += x * y; saa += x * x; sbb += y * y }
        if (saa <= 1e-24 || sbb <= 1e-24) return Double.NaN
        return sab / StrictMath.sqrt(saa * sbb)
    }
}
