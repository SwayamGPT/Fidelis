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
    /** Varispeed: the input is treated as running at [effectiveInRate]; source seconds per output second. */
    val timeScale: Double = settings.speed.coerceIn(0.5, 2.0)
    private val effectiveInRate = Math.round(inRate * timeScale).toInt()
    private val preset = settings.preset
    /** Safety margin for inter-sample overs, applied only while the chain does something. */
    private val headroom = 10.0.pow(settings.headroomDb / 20)
    private val gain = 10.0.pow((preset?.preampDb ?: 0.0) / 20) * headroom
    private val filters = preset?.filters.orEmpty().filter { it.enabled && it.frequency < inRate / 2.0 }.map { Biquad(Coefficients.of(it, inRate.toDouble()), channels) }
    private val skipped = preset?.filters.orEmpty().count { it.enabled && it.frequency >= inRate / 2.0 }
    private val resampler = if (outRate != effectiveInRate) Resampler(effectiveInRate, outRate, channels, settings.quality) else null
    private val loudness = 10.0.pow((settings.loudnessDb ?: 0.0) / 20)
    // Bass management: Linkwitz-Riley 4th order (two Butterworth biquads) split at bassMonoHz.
    private val bassLp = settings.bassMonoHz?.takeIf { channels == 2 }?.let { f ->
        List(2) { Biquad(Coefficients.of(EqFilter(FilterType.LOW_PASS, f, q = 0.7071), inRate.toDouble()), 2) } }
    private val bassHp = settings.bassMonoHz?.takeIf { channels == 2 }?.let { f ->
        List(2) { Biquad(Coefficients.of(EqFilter(FilterType.HIGH_PASS, f, q = 0.7071), inRate.toDouble()), 2) } }
    private val scaleIn = 1.0 / (1L shl (sourceBits - 1))
    private var work = Array(channels) { DoubleArray(0) }
    private var resampled = Array(channels) { DoubleArray(0) }
    private val limiter = if (settings.limiter) TruePeakLimiter(outRate, channels) else null
    private val shapeErr = DoubleArray(channels)
    private var rng = 0x2545F4914F6CDD1DL
    var clipped = 0L; private set
    private var peak = 0.0

    val description: String = buildString {
        append("DSP: 64-bit float")
        if (settings.channelMap != ChannelMap.NONE) append(", channels ${settings.channelMap.label}")
        settings.loudnessDb?.let { append(", loudness ${"%+.1f".format(java.util.Locale.ROOT, it)} dB") }
        if (preset != null) append(", ${preset.name}: ${filters.size} filter(s), preamp ${"%+.1f".format(java.util.Locale.ROOT, preset.preampDb)} dB")
        if (bassLp != null) append(", bass mono below ${settings.bassMonoHz!!.toInt()} Hz")
        if (timeScale != 1.0) append(", speed ×${"%.2f".format(java.util.Locale.ROOT, timeScale)} (tempo and pitch)")
        if (skipped > 0) append(" ($skipped above Nyquist skipped)")
        if (resampler != null) append(", resampled ${inRate} → ${outRate} Hz (${resampler.quality.label}, ${resampler.tapsPerPhase} taps/phase)")
        if (headroom != 1.0) append(", ${"%.1f".format(java.util.Locale.ROOT, settings.headroomDb)} dB headroom")
        if (settings.limiter) append(", true-peak limiter at -1 dBTP")
        if (settings.dither && settings.ditherKind == DitherKind.SHAPED) append(", noise-shaped dither")
    }

    /**
     * Processes [count] frames of planar integer [samples] ([channel][i], offset [from]).
     * Returns frames available in [output] ([channel][i]), as doubles in [-1, 1).
     */
    fun process(samples: Array<IntArray>, from: Int, count: Int): Int {
        if (work[0].size < count) work = Array(channels) { DoubleArray(count) }
        // Stages in order: channel mapping, loudness, EQ, bass management, resampling (then dither at output).
        val map = if (channels == 2) settings.channelMap else ChannelMap.NONE
        for (c in 0 until channels) {
            val w = work[c]
            for (i in 0 until count) {
                val raw = when (map) {
                    ChannelMap.NONE -> samples[c][from + i].toDouble()
                    ChannelMap.SWAP -> samples[1 - c][from + i].toDouble()
                    ChannelMap.MONO -> (samples[0][from + i].toDouble() + samples[1][from + i]) / 2
                }
                var x = raw * scaleIn * gain * loudness
                for (f in filters) x = f.process(c, x)
                w[i] = x
            }
        }
        if (bassLp != null && bassHp != null) {
            val l = work[0]; val r = work[1]
            for (i in 0 until count) {
                var lowL = l[i]; var lowR = r[i]; var hiL = l[i]; var hiR = r[i]
                for (b in bassLp) { lowL = b.process(0, lowL); lowR = b.process(1, lowR) }
                for (b in bassHp) { hiL = b.process(0, hiL); hiR = b.process(1, hiR) }
                val mono = (lowL + lowR) / 2
                l[i] = hiL + mono; r[i] = hiR + mono
            }
        }
        val r = resampler ?: return count.also { limiter?.process(work, it) }
        val need = r.maxOutput(count)
        if (resampled[0].size < need) resampled = Array(channels) { DoubleArray(need) }
        return r.process(work, count, resampled).also { limiter?.process(resampled, it) }
    }

    /** The frames produced by the last [process] call. */
    fun output(): Array<DoubleArray> = if (resampler != null) resampled else work

    /** Converts frame [i] channel [c] of [output] to an integer of [bits] (dithered, clipped and counted). */
    fun toInt(x: Double, bits: Int, channel: Int = 0): Int {
        val full = (1L shl (bits - 1)).toDouble()
        var v = x * full
        val shaped = settings.dither && bits < 32 && settings.ditherKind == DitherKind.SHAPED
        // Noise shaping: subtract the previous quantisation error (first order, H(z) = 1 - z^-1).
        if (shaped) v -= shapeErr[channel]
        val wanted = v
        if (settings.dither && bits < 32) v += tpdf()
        val a = kotlin.math.abs(x); if (a > peak) peak = a
        val max = full - 1
        if (v > max) { clipped++; v = max } else if (v < -full) { clipped++; v = -full }
        val q = v.roundToLong()
        if (shaped) shapeErr[channel] = (q - wanted).coerceIn(-4.0, 4.0)
        return q.toInt()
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

    fun reset() { filters.forEach { it.reset() }; resampler?.reset(); bassLp?.forEach { it.reset() }; bassHp?.forEach { it.reset() }; limiter?.reset(); shapeErr.fill(0.0) }
}
