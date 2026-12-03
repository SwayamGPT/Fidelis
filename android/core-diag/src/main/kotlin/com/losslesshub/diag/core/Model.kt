package com.losslesshub.diag.core

/**
 * PCM encodings we care about, mirrored from android.media.AudioFormat so this module
 * stays plain JVM Kotlin (unit-testable without Android).
 *
 * [containerBits] is the width of one sample in memory; [integer] is false for float.
 */
enum class PcmEncoding(val androidConstant: Int, val containerBits: Int, val integer: Boolean) {
    PCM_8(3, 8, true),
    PCM_16(2, 16, true),
    PCM_24_PACKED(21, 24, true),
    PCM_32(22, 32, true),
    FLOAT(4, 32, false);

    companion object {
        fun fromAndroid(constant: Int): PcmEncoding? = entries.firstOrNull { it.androidConstant == constant }

        /** Encoding a decoder would naturally emit for a source with this many significant bits. */
        fun forSourceBits(bits: Int): PcmEncoding = when {
            bits <= 16 -> PCM_16
            bits <= 24 -> PCM_24_PACKED
            else -> PCM_32
        }
    }
}

/** A PCM stream format. [sourceBits] = meaningful precision (e.g. 24 even inside a 32-bit container). */
data class FormatSpec(
    val sampleRate: Int,
    val encoding: PcmEncoding,
    val channels: Int,
    val sourceBits: Int = encoding.containerBits,
) {
    override fun toString(): String =
        "${sourceBits}bit/${sampleRate}Hz ${channels}ch (${encoding.name})"
}

/** One entry of AudioManager.getSupportedMixerAttributes(device). */
data class MixerCandidate(
    val sampleRate: Int,
    /** null when the framework reports an encoding we don't model. */
    val encoding: PcmEncoding?,
    val rawEncoding: Int,
    val channelMask: Int,
    val channelCount: Int,
    val bitPerfect: Boolean,
)

enum class VerificationLevel {
    NONE,
    /** setPreferredMixerAttributes accepted and read back; nothing observed yet. */
    REQUESTED_ONLY,
    /** audio_flinger shows an active bit-perfect output thread at the expected format. */
    FRAMEWORK_CONFIRMED,
    /** Framework confirmed AND the DAC itself reports the expected sample rate. */
    DEVICE_CONFIRMED,
    /** Requires digital loopback / measurement; never set by this app. */
    END_TO_END_VERIFIED,
}

enum class TestStatus { PASS, FAIL, INCONCLUSIVE, NOT_SUPPORTED }

/** What the user said about the DAC's own sample-rate indicator (if it has one). */
enum class IndicatorAnswer { MATCHES, DOES_NOT_MATCH, NO_INDICATOR, NOT_ASKED }

data class TestResult(
    val name: String,
    val status: TestStatus,
    val level: VerificationLevel,
    val reasons: List<String>,
)
