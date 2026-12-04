package com.fidelis.playback

import com.fidelis.audio.api.AudioOutputStatus
import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.codec.flac.Md5Status
import com.fidelis.dsp.DspReport

/** One stage of the audiophile Now Playing view. [ok]: true = checked good, false = a problem, null = nothing to check. */
data class SignalStage(val name: String, val detail: String, val ok: Boolean? = null)

/**
 * Source → decoder → DSP or bit-perfect packing → output → evidence. Each line says only what
 * was observed; a stage that was not checked says so instead of looking like a pass.
 */
object SignalPath {
    fun build(
        plan: OutputPlan?,
        md5: Md5Status?,
        dspDescription: String?,
        dspReport: DspReport?,
        status: AudioOutputStatus?,
        outputName: String,
        underruns: Long? = null,
        /** Platform processing between the app and the DAC (Windows: exclusive/raw/effects); null = not observable. */
        processing: SignalStage? = null,
    ): List<SignalStage> {
        if (plan == null) return emptyList()
        val out = mutableListOf<SignalStage>()
        val src = plan.source
        out += SignalStage("Source", "FLAC ${fmt(src)}")
        out += when (md5) {
            Md5Status.VERIFIED -> SignalStage("Decoder", "Fidelis FLAC decoder · every frame CRC passed · MD5 matched the file", true)
            Md5Status.MISMATCH -> SignalStage("Decoder", "MD5 MISMATCH: decoded audio differs from what the file says it contains", false)
            Md5Status.NOT_PRESENT -> SignalStage("Decoder", "Frame CRCs checked · the file carries no MD5 to compare", null)
            Md5Status.INCOMPLETE, null -> SignalStage("Decoder", "Frame CRCs checked · MD5 compared after a complete, unseeked decode", null)
        }
        if (plan.mode == OutputMode.DSP) {
            val r = dspReport
            out += SignalStage("DSP", (dspDescription ?: "DSP"), null)
            if (r != null) {
                val peak = if (r.peakDbfs.isInfinite()) "silence" else "peak %.1f dBFS".format(java.util.Locale.ROOT, r.peakDbfs)
                out += if (r.clippedSamples > 0) SignalStage("Headroom", "$peak · ${r.clippedSamples} samples clipped: lower the preamp", false)
                else SignalStage("Headroom", "$peak · no clipping", true)
            }
        } else {
            val t = plan.trackFormat
            out += SignalStage("Packing", if (t.encoding == src.encoding && t.encoding.containerBits == src.encoding.containerBits) "Samples passed unchanged"
                else "${src.sourceBits}-bit samples zero-padded into ${t.encoding.containerBits}-bit (lossless)", null)
        }
        out += SignalStage("Output", "$outputName · ${fmt(plan.trackFormat)} · ${plan.mode.label}")
        processing?.let { out += it }
        if (status != null) {
            val ok = when {
                status.problems.isNotEmpty() -> false
                status.showBitPerfectBadge -> true
                else -> null
            }
            out += SignalStage("Verification", "${status.level.name.lowercase().replace('_', ' ')}: " +
                (status.problems.ifEmpty { status.reasons.drop(1) }.joinToString(" · ").ifEmpty { "no evidence yet" }), ok)
        }
        if (underruns != null) out += SignalStage("Continuity", if (underruns == 0L) "No underruns" else "$underruns underrun(s): audible gaps, samples not altered", underruns == 0L)
        return out
    }

    fun fmt(f: FormatSpec): String = buildString {
        append(if (f.encoding.integer) "${f.sourceBits}-bit" else "32-bit float")
        if (f.encoding.integer && f.encoding.containerBits != f.sourceBits) append(" in ${f.encoding.containerBits}")
        append(" / ")
        append(if (f.sampleRate % 1000 == 0) "${f.sampleRate / 1000}" else "%.1f".format(java.util.Locale.ROOT, f.sampleRate / 1000.0))
        append(" kHz · ${f.channels} ch")
    }
}
