package com.fidelis.desktop.audio

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerCandidate
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.playback.OutputNegotiator

class FormatRefusedException(message: String) : Exception(message)

/**
 * Chooses the exclusive-mode format for a source. Order: the source's own container, then wider
 * integer containers with the source's bits zero-padded (lossless). WASAPI exclusive mode never
 * resamples, so the sample rate and channel count are never changed: a device that accepts none of
 * the candidates is an explicit refusal, not a silent fallback.
 *
 * Probing opens the device, so it only happens when nothing is queued; while audio is playing
 * (gapless lookahead) the open format is reused if it carries the source, else the first
 * candidate is returned as a guess and the real open happens when that track starts.
 */
class WasapiNegotiator(private val prober: FormatProber) : OutputNegotiator {
    private data class Key(val device: String?, val rate: Int, val channels: Int, val bits: Int)
    private val accepted = HashMap<Key, FormatSpec>()

    fun forgetDevice() = synchronized(accepted) { accepted.clear() }

    override fun plan(source: FormatSpec): OutputPlan {
        val ladder = candidates(source)
        val key = Key(prober.deviceId, source.sampleRate, source.channels, source.sourceBits)
        prober.currentFormat()?.takeIf { it in ladder }?.let { return planFor(source, it) }
        synchronized(accepted) { accepted[key] }?.let { return planFor(source, it) }
        if (prober.busy()) return planFor(source, ladder.first())
        val tried = mutableListOf<String>()
        for (f in ladder) {
            if (prober.tryOpen(f)) {
                synchronized(accepted) { accepted[key] = f }
                return planFor(source, f)
            }
            tried += "${f.encoding.containerBits}-bit container/${f.sourceBits} valid"
        }
        throw FormatRefusedException(
            "The device refused ${source.sourceBits}-bit/${source.sampleRate} Hz/${source.channels}ch in exclusive mode " +
                "(tried ${tried.joinToString()}). Fidelis does not resample: ${prober.lastMessage()}",
        )
    }

    companion object {
        /** Exclusive-mode candidates for [source], best first. */
        fun candidates(source: FormatSpec): List<FormatSpec> {
            val bits = source.sourceBits
            val out = mutableListOf<FormatSpec>()
            val own = PcmEncoding.forSourceBits(bits)
            out += FormatSpec(source.sampleRate, own, source.channels, bits)
            for (enc in listOf(PcmEncoding.PCM_24_PACKED, PcmEncoding.PCM_32)) {
                if (enc.containerBits <= own.containerBits) continue
                out += FormatSpec(source.sampleRate, enc, source.channels, bits)
                // Some drivers only accept valid bits == container; zero-padded samples are identical either way.
                out += FormatSpec(source.sampleRate, enc, source.channels, enc.containerBits)
            }
            // A 20-bit source in its own 24-bit container: also offer valid = container.
            if (own.containerBits != bits) out.add(1, FormatSpec(source.sampleRate, own, source.channels, own.containerBits))
            return out.distinct()
        }

        fun planFor(source: FormatSpec, f: FormatSpec): OutputPlan {
            val candidate = MixerCandidate(f.sampleRate, f.encoding, f.encoding.androidConstant, 0, f.channels, bitPerfect = true)
            val exact = f.encoding.containerBits == PcmEncoding.forSourceBits(source.sourceBits).containerBits
            return if (exact) OutputPlan(OutputMode.BIT_PERFECT, source, f, MixerSelection.Exact(candidate),
                "WASAPI exclusive: device opened in the source's own format")
            else OutputPlan(OutputMode.BIT_PERFECT_PADDED, source, f, MixerSelection.LosslessWidening(candidate),
                "WASAPI exclusive: ${source.sourceBits}-bit source zero-padded into a ${f.encoding.containerBits}-bit container (lossless)")
        }
    }
}
