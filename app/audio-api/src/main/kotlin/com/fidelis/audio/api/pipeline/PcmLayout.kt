package com.fidelis.audio.api.pipeline

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.PcmEncoding

enum class SampleType { INT, FLOAT }
enum class Endian { LE, BE }

/**
 * An exact PCM representation. Two layouts with the same bit depth are different formats when
 * their container, alignment, endianness or interleaving differ (e.g. USB packed 24-bit vs
 * WASAPI 24-in-32): capability matching is per layout, never per bit depth.
 */
data class PcmLayout(
    val type: SampleType,
    val containerBits: Int,
    /** Bits that carry audio; the rest of the container is zero padding. */
    val validBits: Int,
    val channels: Int,
    val endian: Endian = Endian.LE,
    /** Valid bits sit at the top of the container (MSB-aligned); false = LSB-aligned. */
    val msbAligned: Boolean = true,
    val interleaved: Boolean = true,
    val channelOrder: List<String> = defaultOrder(channels),
) {
    init {
        require(containerBits in setOf(8, 16, 24, 32, 64)) { "container $containerBits bits" }
        require(validBits in 1..containerBits) { "valid $validBits of $containerBits bits" }
        require(type == SampleType.INT || containerBits == 32 || containerBits == 64) { "float needs 32/64-bit containers" }
        require(channels >= 1 && channelOrder.size == channels)
    }

    val bytesPerSample get() = containerBits / 8
    val bytesPerFrame get() = bytesPerSample * channels

    val label: String get() = when (type) {
        SampleType.FLOAT -> "float$containerBits ${endian.name}"
        SampleType.INT -> (if (validBits == containerBits) "s$containerBits" else "s$validBits in $containerBits (${if (msbAligned) "MSB" else "LSB"})") + " ${endian.name}"
    } + " · ${channels}ch" + if (interleaved) "" else " planar"

    /**
     * Reverses the packing: reads [frames] interleaved frames from [src] at [off] and writes the
     * sample values (at [validBits], signed) to [dst] in canonical order (frame-major). Float
     * samples are scaled to [validBits]; values that are not exactly representable are rounded
     * (and will not compare equal).
     */
    fun unpack(src: ByteArray, off: Int, frames: Int, dst: IntArray) {
        val bps = bytesPerSample
        val shift = if (msbAligned) containerBits - validBits else 0
        var p = off
        for (i in 0 until frames * channels) {
            var raw = 0L
            if (endian == Endian.LE) for (b in 0 until bps) raw = raw or ((src[p + b].toLong() and 0xFF) shl (8 * b))
            else for (b in 0 until bps) raw = (raw shl 8) or (src[p + b].toLong() and 0xFF)
            dst[i] = when (type) {
                SampleType.INT -> {
                    if (raw and (1L shl (containerBits - 1)) != 0L) raw -= 1L shl containerBits
                    (raw shr shift).toInt()
                }
                SampleType.FLOAT -> {
                    val f = if (containerBits == 32) java.lang.Float.intBitsToFloat(raw.toInt()).toDouble() else java.lang.Double.longBitsToDouble(raw)
                    Math.round(f * (1L shl (validBits - 1))).toInt()
                }
            }
            p += bps
        }
    }

    /** The inverse of [unpack]: writes [frames] frames of sample values ([validBits]) into [dst] at [off]. */
    fun pack(src: IntArray, frames: Int, dst: ByteArray, off: Int) {
        val bps = bytesPerSample
        val shift = if (msbAligned) containerBits - validBits else 0
        var p = off
        for (i in 0 until frames * channels) {
            val raw: Long = when (type) {
                SampleType.INT -> src[i].toLong() shl shift
                SampleType.FLOAT -> if (containerBits == 32) java.lang.Float.floatToRawIntBits(src[i].toFloat() / (1L shl (validBits - 1))).toLong()
                    else java.lang.Double.doubleToRawLongBits(src[i].toDouble() / (1L shl (validBits - 1)))
            }
            if (endian == Endian.LE) for (b in 0 until bps) dst[p + b] = (raw shr (8 * b)).toByte()
            else for (b in 0 until bps) dst[p + b] = (raw shr (8 * (bps - 1 - b))).toByte()
            p += bps
        }
    }

    companion object {
        fun defaultOrder(channels: Int): List<String> = when (channels) {
            1 -> listOf("C")
            2 -> listOf("FL", "FR")
            6 -> listOf("FL", "FR", "FC", "LFE", "BL", "BR")
            8 -> listOf("FL", "FR", "FC", "LFE", "BL", "BR", "SL", "SR")
            else -> (1..channels).map { "CH$it" }
        }

        /** The layout Fidelis' packers produce for a [FormatSpec]: little-endian, interleaved, MSB-aligned. */
        fun of(spec: FormatSpec): PcmLayout = when (spec.encoding) {
            PcmEncoding.FLOAT -> PcmLayout(SampleType.FLOAT, 32, minOf(spec.sourceBits, 24).coerceAtLeast(1), spec.channels)
            else -> PcmLayout(SampleType.INT, spec.encoding.containerBits, spec.sourceBits.coerceIn(1, spec.encoding.containerBits), spec.channels)
        }

        /** The decoder's natural layout for integer source samples of [bits]. */
        fun source(bits: Int, channels: Int): PcmLayout = PcmLayout(SampleType.INT, if (bits <= 16) 16 else if (bits <= 24) 24 else 32, bits, channels)
    }
}

/** Shows how much a claim is backed. Used for every capability and check. */
enum class EvidenceState(val label: String) {
    /** Tested and confirmed. */
    VERIFIED("Verified"),
    /** The device or OS reports support; not tested. */
    SUPPORTED("Supported"),
    /** Inferred from incomplete evidence. */
    ASSUMED("Assumed"),
    /** Explicitly unavailable. */
    UNSUPPORTED("Unsupported"),
    /** Not tested, or cannot be established. */
    UNKNOWN("Unknown"),
    /** Tested and found false. */
    FAILED("Failed"),
}

/** Something a pipeline stage does to the audio. Every one is listed in the playback report. */
sealed interface Transformation {
    /** True when the sample values survive unchanged. */
    val lossless: Boolean
    val description: String

    data class Repack(val from: PcmLayout, val to: PcmLayout) : Transformation {
        override val lossless get() = to.type == SampleType.INT && to.validBits >= from.validBits ||
            (to.type == SampleType.FLOAT && from.type == SampleType.INT && from.validBits <= 24)
        override val description get() = "repacked ${from.label} → ${to.label}" + if (lossless) " (lossless)" else ""
    }
    data class Gain(val db: Double, val why: String) : Transformation {
        override val lossless get() = db == 0.0
        override val description get() = "%s %+.2f dB".format(java.util.Locale.ROOT, why, db)
    }
    data class Equalizer(val detail: String) : Transformation { override val lossless get() = false; override val description get() = "EQ: $detail" }
    data class Resample(val fromRate: Int, val toRate: Int, val quality: String) : Transformation {
        override val lossless get() = false
        override val description get() = "resampled $fromRate → $toRate Hz ($quality)"
    }
    data class Dither(val toBits: Int, val kind: String) : Transformation { override val lossless get() = false; override val description get() = "$kind dither to $toBits bits" }
    data class DsdToPcm(val detail: String) : Transformation { override val lossless get() = false; override val description get() = detail }
    /** DSD carried unaltered in PCM words (DoP): lossless for the DSD bitstream. */
    data class DopEncapsulation(val detail: String) : Transformation { override val lossless get() = true; override val description get() = detail }
    data class ChannelMap(val detail: String, override val lossless: Boolean) : Transformation { override val description get() = "channels: $detail" }
    /** The operating system's mixer (may resample, mix, apply volume). */
    data class SystemMixer(val detail: String) : Transformation { override val lossless get() = false; override val description get() = "system mixer: $detail" }
    data class Other(override val description: String, override val lossless: Boolean) : Transformation
}

/** What a check covered, from the file to the DAC. Each is reported separately. */
enum class VerificationScope(val label: String) {
    FILE_INTEGRITY("1 · file integrity"),
    DECODED_PCM("2 · decoded PCM"),
    BACKEND_INPUT("3 · PCM entering the output backend"),
    HOST_SUBMISSION("4a · bytes submitted by the host"),
    TRANSFER_COMPLETION("4b · transfer completion"),
    DAC_RECEPTION("4c · DAC reception"),
}

data class Check(val scope: VerificationScope, val state: EvidenceState, val detail: String)
