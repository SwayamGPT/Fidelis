package com.fidelis.dsp

import kotlin.math.abs
import kotlin.math.pow

/**
 * Optional true-peak limiter at [ceilingDb] dBTP (off by default; only on processed paths).
 *
 * Peaks are estimated between samples (4× oversampling by cubic interpolation, detected with a
 * 0.5 dB safety margin because the estimate can sit slightly under the band-limited peak). The
 * gain is linked across channels. It ramps down over [attackMs] *before* a peak (look-ahead
 * within each block, so no latency is added and no samples are held back at a track's end) and
 * recovers over [releaseMs].
 */
class TruePeakLimiter(rate: Int, private val channels: Int, ceilingDb: Double = -1.0, attackMs: Double = 1.5, releaseMs: Double = 80.0) {
    private val ceiling = 10.0.pow((ceilingDb - 0.5) / 20)
    private val attackStep = 1.0 / (rate * attackMs / 1000).coerceAtLeast(1.0)
    private val releaseStep = 1.0 / (rate * releaseMs / 1000).coerceAtLeast(1.0)
    private var gain = 1.0
    private val prev = Array(channels) { DoubleArray(2) } // the last two samples of the previous block
    private var req = DoubleArray(0)
    /** Samples whose gain was below 1 (for the report). */
    var limitedSamples = 0L; private set

    /** Limits [n] frames of [x] in place. */
    fun process(x: Array<DoubleArray>, n: Int) {
        if (n == 0) return
        if (req.size < n) req = DoubleArray(n)
        // 1. Required gain per sample from the inter-sample peak estimate.
        for (i in 0 until n) {
            var peak = 0.0
            for (c in 0 until channels) {
                val s = x[c]
                val y0 = if (i >= 2) s[i - 2] else prev[c][i]           // i=0 → prev[0], i=1 → prev[1]
                val y1 = if (i >= 1) s[i - 1] else prev[c][1]
                val y2 = s[i]
                val y3 = if (i + 1 < n) s[i + 1] else s[i]
                peak = maxOf(peak, abs(y2))
                for (t in TS) peak = maxOf(peak, abs(cubic(y0, y1, y2, y3, t)))
            }
            req[i] = if (peak > ceiling) ceiling / peak else 1.0
        }
        // 2. Look-ahead: ramp down before each dip (backward pass).
        for (i in n - 2 downTo 0) req[i] = minOf(req[i], req[i + 1] + attackStep)
        // 3. Release forward, never above the requirement; apply.
        for (i in 0 until n) {
            gain = minOf(req[i], gain + releaseStep)
            if (gain < 1.0) { limitedSamples++; for (c in 0 until channels) x[c][i] *= gain }
        }
        for (c in 0 until channels) { prev[c][0] = if (n >= 2) x[c][n - 2] else prev[c][1]; prev[c][1] = x[c][n - 1] }
    }

    fun reset() { gain = 1.0; prev.forEach { it.fill(0.0) } }

    companion object {
        private val TS = doubleArrayOf(-0.75, -0.5, -0.25)
        /** Catmull-Rom between y1 (t=-1) and y2 (t=0); t in (-1, 0). */
        private fun cubic(y0: Double, y1: Double, y2: Double, y3: Double, t: Double): Double {
            val u = t + 1 // 0..1 from y1 to y2
            val a = -0.5 * y0 + 1.5 * y1 - 1.5 * y2 + 0.5 * y3
            val b = y0 - 2.5 * y1 + 2 * y2 - 0.5 * y3
            val c = -0.5 * y0 + 0.5 * y2
            return ((a * u + b) * u + c) * u + y1
        }
    }
}
