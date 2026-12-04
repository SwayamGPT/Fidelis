package com.fidelis.dsp

import kotlin.math.pow
import kotlin.math.roundToLong

/** What the chain is doing, for the signal-path display. */
data class DspReport(val description: String, val clippedSamples: Long, val peakDbfs: Double)

/**
 * The DSP path: integer source → 64-bit float → preamp → PEQ cascade → resampler (optional) →
 * float32, or integer with TPDF dither. Deliberately not bit-perfect, and always labelled DSP.
 */
class DspChain(
    private val settings: DspSettings,
    val inRate: Int,
    private val channels: Int,
    private val sourceBits: Int,
) {
    val outRate: Int = settings.outputRate ?: inRate
    private val preset = settings.preset
    private val gain = 10.0.pow((preset?.preampDb ?: 0.0) / 20)
    private val filters = preset?.filters.orEmpty().filter { it.enabled && it.frequency < inRate / 2.0 }.map { Biquad(Coefficients.of(it, inRate.toDouble()), channels) }
    private val skipped = preset?.filters.orEmpty().count { it.enabled && it.frequency >= inRate / 2.0 }
    private val resampler = if (outRate != inRate) Resampler(inRate, outRate, channels) else null
    private val scaleIn = 1.0 / (1L shl (sourceBits - 1))
    private var work = Array(channels) { DoubleArray(0) }
    private var resampled = Array(channels) { DoubleArray(0) }
    private var rng = 0x2545F4914F6CDD1DL
    var clipped = 0L; private set
    private var peak = 0.0

    val description: String = buildString {
        append("DSP: 64-bit float")
        if (preset != null) append(", ${preset.name}: ${filters.size} filter(s), preamp ${"%+.1f".format(java.util.Locale.ROOT, preset.preampDb)} dB")
        if (skipped > 0) append(" ($skipped above Nyquist skipped)")
        if (resampler != null) append(", resampled ${inRate} → ${outRate} Hz")
    }

    /**
     * Processes [count] frames of planar integer [samples] ([channel][i], offset [from]).
     * Returns frames available in [output] ([channel][i]), as doubles in [-1, 1).
     */
    fun process(samples: Array<IntArray>, from: Int, count: Int): Int {
        if (work[0].size < count) work = Array(channels) { DoubleArray(count) }
        for (c in 0 until channels) {
            val src = samples[c]; val w = work[c]
            for (i in 0 until count) {
                var x = src[from + i] * scaleIn * gain
                for (f in filters) x = f.process(c, x)
                w[i] = x
            }
        }
        val r = resampler ?: return count
        val need = r.maxOutput(count)
        if (resampled[0].size < need) resampled = Array(channels) { DoubleArray(need) }
        return r.process(work, count, resampled)
    }

    /** The frames produced by the last [process] call. */
    fun output(): Array<DoubleArray> = if (resampler != null) resampled else work

    /** Converts frame [i] channel [c] of [output] to an integer of [bits] (dithered, clipped and counted). */
    fun toInt(x: Double, bits: Int): Int {
        val full = (1L shl (bits - 1)).toDouble()
        var v = x * full
        if (settings.dither && bits < 32) v += tpdf()
        val a = kotlin.math.abs(x); if (a > peak) peak = a
        val max = full - 1
        if (v > max) { clipped++; v = max } else if (v < -full) { clipped++; v = -full }
        return v.roundToLong().toInt()
    }

    fun toFloat(x: Double): Float {
        val a = kotlin.math.abs(x); if (a > peak) peak = a
        if (a > 1.0) clipped++
        return x.coerceIn(-1.0, 1.0).toFloat()
    }

    /** Triangular (±1 LSB) dither from two uniform values. */
    private fun tpdf(): Double = uniform() - uniform()
    private fun uniform(): Double {
        rng = rng xor (rng shl 13); rng = rng xor (rng ushr 7); rng = rng xor (rng shl 17)
        return (rng ushr 11) * (1.0 / (1L shl 53))
    }

    fun report() = DspReport(description, clipped, if (peak == 0.0) Double.NEGATIVE_INFINITY else 20 * kotlin.math.log10(peak))

    fun reset() { filters.forEach { it.reset() }; resampler?.reset() }
}
