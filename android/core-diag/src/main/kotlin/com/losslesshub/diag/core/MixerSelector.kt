package com.losslesshub.diag.core

/** Stereo front-left|front-right as in android.media.AudioFormat.CHANNEL_OUT_STEREO. */
const val CHANNEL_OUT_STEREO = 0xC
const val CHANNEL_OUT_MONO = 0x4

sealed interface MixerSelection {
    /** Same rate, channels and encoding: samples go through unchanged. */
    data class Exact(val candidate: MixerCandidate) : MixerSelection

    /**
     * Same rate and channels, integer container wider than the source (e.g. 16-bit in 24-bit,
     * or 24-bit in 32-bit). Zero-padding preserves every source bit, but the stream is not the
     * source's own representation, so it is reported separately.
     */
    data class LosslessWidening(val candidate: MixerCandidate) : MixerSelection

    data class None(val reason: String) : MixerSelection
}

object MixerSelector {

    fun expectedChannelMask(channels: Int): Int? = when (channels) {
        1 -> CHANNEL_OUT_MONO
        2 -> CHANNEL_OUT_STEREO
        else -> null
    }

    /**
     * Pick a bit-perfect mixer configuration for [source]. Compares sample rate, channel count,
     * channel mask and encoding. Never selects a float or narrower configuration.
     */
    fun select(source: FormatSpec, offered: List<MixerCandidate>): MixerSelection {
        val bitPerfect = offered.filter { it.bitPerfect }
        if (bitPerfect.isEmpty()) {
            return MixerSelection.None("Device offers no MIXER_BEHAVIOR_BIT_PERFECT configuration at all")
        }
        val mask = expectedChannelMask(source.channels)
        val sameShape = bitPerfect.filter {
            it.sampleRate == source.sampleRate &&
                it.channelCount == source.channels &&
                (mask == null || it.channelMask == mask)
        }
        if (sameShape.isEmpty()) {
            val rates = bitPerfect.map { it.sampleRate }.distinct().sorted()
            return MixerSelection.None(
                "No bit-perfect config at ${source.sampleRate} Hz / ${source.channels}ch; offered rates: $rates"
            )
        }
        sameShape.firstOrNull { it.encoding == source.encoding }?.let { return MixerSelection.Exact(it) }

        val widening = sameShape
            .filter { it.encoding != null && it.encoding.integer && it.encoding.containerBits >= source.sourceBits }
            .minByOrNull { it.encoding!!.containerBits }
        if (widening != null) return MixerSelection.LosslessWidening(widening)

        val encs = sameShape.map { it.encoding?.name ?: "raw:${it.rawEncoding}" }
        return MixerSelection.None(
            "Rate/channels offered but only with encodings $encs, none can carry ${source.sourceBits}-bit integer PCM"
        )
    }

    /** True if [encoding] can carry [sourceBits] of integer precision without loss. */
    fun preservesPrecision(encoding: PcmEncoding?, sourceBits: Int): Boolean =
        encoding != null && encoding.integer && encoding.containerBits >= sourceBits
}
