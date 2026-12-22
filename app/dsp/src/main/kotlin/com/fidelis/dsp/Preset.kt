package com.fidelis.dsp

import kotlinx.serialization.Serializable

/** A parametric EQ: preamp plus filters. Applied in 64-bit floating point. */
@Serializable
data class EqPreset(val name: String, val preampDb: Double = 0.0, val filters: List<EqFilter> = emptyList()) {
    /** The largest boost any filter applies: a preamp at least this negative avoids clipping. */
    fun maxBoostDb(sampleRate: Double = 48000.0): Double {
        val cs = filters.filter { it.enabled && it.frequency < sampleRate / 2 }.map { Coefficients.of(it, sampleRate) }
        if (cs.isEmpty()) return 0.0
        var max = Double.NEGATIVE_INFINITY
        var f = 20.0
        while (f < minOf(20000.0, sampleRate / 2)) { max = maxOf(max, cs.sumOf { it.magnitudeDb(f, sampleRate) }); f *= 1.02 }
        return max.coerceAtLeast(0.0)
    }

    companion object {
        /**
         * Parses AutoEQ's "ParametricEQ.txt" (also Equalizer APO's syntax):
         *   Preamp: -6.2 dB
         *   Filter 1: ON PK Fc 105 Hz Gain -2.9 dB Q 0.70
         * Types: PK/PEQ, LSC/LS, HSC/HS, LP/LPQ, HP/HPQ. Unknown lines are reported, not ignored silently.
         */
        fun parseAutoEq(name: String, text: String): Pair<EqPreset, List<String>> {
            var preamp = 0.0
            val filters = mutableListOf<EqFilter>()
            val problems = mutableListOf<String>()
            val num = "(-?\\d+(?:[.,]\\d+)?)"
            val preampRe = Regex("^\\s*Preamp:\\s*$num\\s*dB", RegexOption.IGNORE_CASE)
            val filterRe = Regex("^\\s*Filter\\s*\\d*:\\s*(ON|OFF)\\s+(\\w+)\\s+Fc\\s+$num\\s*Hz(?:\\s+Gain\\s+$num\\s*dB)?(?:\\s+Q\\s+$num)?", RegexOption.IGNORE_CASE)
            fun d(s: String) = s.replace(',', '.').toDouble()
            text.lineSequence().forEachIndexed { i, raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
                preampRe.find(line)?.let { preamp = d(it.groupValues[1]); return@forEachIndexed }
                val m = filterRe.find(line)
                if (m == null) { problems += "line ${i + 1}: not understood: $line"; return@forEachIndexed }
                val (onOff, type, fc, gain, q) = m.destructured
                val t = when (type.uppercase()) {
                    "PK", "PEQ" -> FilterType.PEAKING
                    "LSC", "LS" -> FilterType.LOW_SHELF
                    "HSC", "HS" -> FilterType.HIGH_SHELF
                    "LP", "LPQ" -> FilterType.LOW_PASS
                    "HP", "HPQ" -> FilterType.HIGH_PASS
                    else -> { problems += "line ${i + 1}: filter type $type is not supported"; return@forEachIndexed }
                }
                filters += EqFilter(t, d(fc), if (gain.isEmpty()) 0.0 else d(gain), if (q.isEmpty()) 0.707 else d(q), onOff.equals("ON", true))
            }
            return EqPreset(name, preamp, filters) to problems
        }
    }
}

/** User's DSP choice for one output device. Off = the bit-perfect path. */
@Serializable
data class DspSettings(
    val enabled: Boolean = false,
    val preset: EqPreset? = null,
    /** Resample to this rate (e.g. when the DAC refuses the source rate). Null = keep the source rate. */
    val outputRate: Int? = null,
    /** TPDF dither when reducing to integer output. */
    val dither: Boolean = true,
    /** Resampler quality when [outputRate] (or the output) changes the rate. */
    val quality: ResampleQuality = ResampleQuality.HIGH,
    /** Headroom applied while processing is active (dB, ≤ 0), against inter-sample overs. */
    val headroomDb: Double = -1.0,
    /** Channel mapping stage. */
    val channelMap: ChannelMap = ChannelMap.NONE,
    /** Bass management: bass below this frequency is summed to mono (null = off). */
    val bassMonoHz: Double? = null,
    /** Varispeed (tape-style: tempo and pitch together); 1.0 = off. */
    val speed: Double = 1.0,
    /** Loudness normalisation gain (dB), filled per track from the R128 scan; null = off. */
    val loudnessDb: Double? = null,
    /** Normalisation the user asked for. Applied only while processing is on; bit-perfect paths bypass it. */
    val normalize: NormalizeMode = NormalizeMode.OFF,
    /** TPDF (flat) or noise-shaped dither (first-order error feedback: noise moved toward high frequencies). */
    val ditherKind: DitherKind = DitherKind.TPDF,
    /** Optional true-peak limiter at -1 dBTP (after EQ and loudness). */
    val limiter: Boolean = false,
) {
    val active: Boolean get() = enabled && (preset?.filters?.any { it.enabled } == true || (preset?.preampDb ?: 0.0) != 0.0 || outputRate != null ||
        channelMap != ChannelMap.NONE || bassMonoHz != null || speed != 1.0 || (loudnessDb ?: 0.0) != 0.0)
}

enum class DitherKind(val label: String) { TPDF("TPDF (flat)"), SHAPED("noise-shaped") }

enum class NormalizeMode(val label: String) { OFF("off"), TRACK("track"), ALBUM("album") }

enum class ChannelMap(val label: String) { NONE("as recorded"), SWAP("left ↔ right"), MONO("mono (L+R)/2") }
