package com.fidelis.acquisition

import com.fidelis.codec.flac.AudioFormats

/**
 * Which formats acquisition accepts and in what order. Applied **per track**: an album may end up
 * mixed (one track FLAC, another WAV). The source format is always kept; nothing is transcoded.
 */
data class FormatPreferencePolicy(
    /** Codec names, best first (default FLAC > WAV > AIFF). */
    val order: List<String> = listOf("FLAC", "WAV", "AIFF"),
    /** Lossy files as a last resort; off by default. */
    val allowLossy: Boolean = false,
    /** Minimum claimed valid bits / rate, or null for any. */
    val minBits: Int? = null,
    val minRate: Int? = null,
) {
    /** The rank of a codec in [order] (lower is better); unknown lossless codecs come after. */
    fun preferenceIndex(codec: String?): Int = codec?.let { c -> order.indexOfFirst { it.equals(c, ignoreCase = true) } }?.takeIf { it >= 0 } ?: order.size

    companion object { val DEFAULT = FormatPreferencePolicy() }
}

/**
 * Quality tiers from **claimed technical properties** (valid bits and rate), never a judgement of
 * the source: an upsampled 24/96 file still claims T1. Every combination has exactly one tier;
 * any unknown property means T4 (lossless) or T6 (lossless status unknown).
 */
enum class QualityTier(val label: String) {
    T1("lossless, ≥17-bit at ≥88.2 kHz"),
    T2("lossless, ≥17-bit below 88.2 kHz"),
    T3("lossless 16-bit"),
    T3L("lossless ≤15-bit"),
    T4("lossless, bits or rate unknown"),
    T5("lossy"),
    T6("lossless status unknown");

    companion object {
        /** [lossless] null = unknown status. [bits] are **valid** bits, never the container width. */
        fun of(lossless: Boolean?, bits: Int?, rate: Int?): QualityTier = when {
            lossless == null -> T6
            !lossless -> T5
            bits == null || rate == null -> T4
            bits >= 17 && rate >= 88_200 -> T1
            bits >= 17 -> T2
            bits == 16 -> T3
            else -> T3L
        }
    }
}

/** What a search result claims about its format (from its extension and attributes). */
data class FormatClaim(val codec: String?, val lossless: Boolean?, val bits: Int?, val rate: Int?) {
    val tier get() = QualityTier.of(lossless, bits, rate)

    companion object {
        private val LOSSY = setOf("mp3", "aac", "m4a", "ogg", "opus", "wma", "mpc")
        fun of(extension: String?, bits: Int?, rate: Int?): FormatClaim {
            val ext = extension?.lowercase()?.trimStart('.')
            val fmt = ext?.let { AudioFormats.byExtension(it) }?.takeIf { it.pcm }
            return when {
                fmt != null -> FormatClaim(fmt.codec, fmt.lossless, bits, rate)
                ext in LOSSY -> FormatClaim(ext!!.uppercase(), false, bits, rate)
                else -> FormatClaim(null, null, bits, rate)
            }
        }
    }
}

/**
 * Accepts or refuses a claim under [policy]: lossless formats in the order are accepted; lossy only
 * when allowed; unknown status only when lossy is allowed (never treated as lossless); minimum
 * bits and rate apply to the claimed valid bits and rate.
 */
fun FormatPreferencePolicy.refusal(c: FormatClaim): String? = when {
    c.lossless == null && !allowLossy -> "format unknown (${c.codec ?: "no extension"})"
    c.lossless == false && !allowLossy -> "lossy (${c.codec})"
    c.lossless == true && c.codec != null && order.none { it.equals(c.codec, ignoreCase = true) } -> "${c.codec} is not in your format order"
    minBits != null && (c.bits ?: 0) < minBits -> "below ${minBits}-bit"
    minRate != null && (c.rate ?: 0) < minRate -> "below ${minRate / 1000.0} kHz"
    else -> null
}

/**
 * A ranking heuristic, never a validity check: how plausible a file's size is for its claims.
 * WAV/AIFF: smaller than the PCM payload → likely truncated (strongly down-ranked); a large
 * remainder (artwork, metadata) only slightly. FLAC keeps its bitrate bands.
 */
fun plausibility(codec: String?, size: Long, lengthSec: Int?, bits: Int?, rate: Int?, channels: Int = 2): Double {
    if (lengthSec == null || lengthSec <= 0) return 0.5
    if (codec == "WAV" || codec == "AIFF") {
        if (bits == null || rate == null) return 0.5
        val payload = rate.toLong() * channels * ((bits + 7) / 8) * lengthSec
        return when {
            size < payload * 0.99 -> 0.3                                  // likely truncated
            size - payload > payload * 0.02 + (4L shl 20) -> 0.8          // a large cover or metadata: slightly lower
            else -> 1.0
        }
    }
    val bitsPerSec = size * 8.0 / lengthSec
    return when {
        bitsPerSec < 250_000 -> 0.0
        bitsPerSec < 400_000 -> 0.4
        bitsPerSec > 12_000_000 -> 0.3
        else -> 1.0
    }
}
