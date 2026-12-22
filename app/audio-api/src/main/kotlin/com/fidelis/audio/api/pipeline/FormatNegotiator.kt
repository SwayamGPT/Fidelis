package com.fidelis.audio.api.pipeline

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan

/** What sits between processing and transport: the exact layouts and what turning one into the other does. */
data class Negotiated(
    val sourceLayout: PcmLayout,
    val targetLayout: PcmLayout,
    val sourceRate: Int,
    val targetRate: Int,
    /** Formatter-level changes (repacking, resampling, dither). Processing stages add their own. */
    val transformations: List<Transformation>,
) {
    /** The formatter alone can deliver: no processing stage is needed. */
    val formatterOnly get() = transformations.all { it.lossless } && sourceRate == targetRate
}

object FormatNegotiator {
    /**
     * Turns a plan into exact layouts. [decoderBits] is what the decoder produces (e.g. 24 for
     * DoP words); the plan's track format is what the transport receives.
     */
    fun negotiate(decoderBits: Int, channels: Int, sourceRate: Int, plan: OutputPlan): Negotiated {
        val src = PcmLayout.source(decoderBits, channels)
        val dst = PcmLayout.of(plan.trackFormat)
        val t = mutableListOf<Transformation>()
        if (sourceRate != plan.trackFormat.sampleRate) t += Transformation.Resample(sourceRate, plan.trackFormat.sampleRate, "DSP resampler")
        if (src.containerBits != dst.containerBits || src.type != dst.type || src.validBits != dst.validBits) {
            val to = if (dst.type == SampleType.INT && dst.validBits < decoderBits) dst.copy(validBits = dst.validBits) else dst
            t += Transformation.Repack(src, to)
        }
        if (plan.mode == OutputMode.DSP && t.none { it is Transformation.Resample }) t += Transformation.Other("DSP chain (64-bit float)", lossless = false)
        return Negotiated(src, dst, sourceRate, plan.trackFormat.sampleRate, t)
    }

    /** Lossless only if the target can hold every source bit. */
    fun canCarry(source: FormatSpec, target: PcmLayout): Boolean =
        if (target.type == SampleType.FLOAT) source.sourceBits <= 24 else target.validBits >= source.sourceBits
}
