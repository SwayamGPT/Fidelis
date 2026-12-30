package com.fidelis.desktop.audio

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerCandidate
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.dsp.DspSettings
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
class WasapiNegotiator(
    private val prober: FormatProber,
    /** The current device's DSP settings. Off (the default) = the bit-perfect ladder above. */
    private val dsp: () -> DspSettings = { DspSettings() },
) : OutputNegotiator {
    private data class Key(val device: String?, val rate: Int, val channels: Int, val bits: Int, val dsp: Int? = null)
    private val accepted = HashMap<Key, FormatSpec>()

    fun forgetDevice() = synchronized(accepted) { accepted.clear() }

    override fun plan(source: FormatSpec): OutputPlan {
        val settings = dsp()
        if (settings.active) return planDsp(source, settings)
        val ladder = candidates(source)
        val key = Key(prober.deviceId, source.sampleRate, source.channels, source.sourceBits)
        prober.currentFormat()?.takeIf { it in ladder }?.let { return planFor(source, it) }
        synchronized(accepted) { accepted[key] }?.let { return planFor(source, it) }
        if (prober.busy()) return planFor(source, ladder.first())
        val tried = mutableListOf<String>()
        for (f in ladder) {
            // Ask the driver first (no open); only a yes or a "cannot tell" costs an open.
            if (prober.probe(f) != false && prober.tryOpen(f)) {
                synchronized(accepted) { accepted[key] = f }
                return planFor(source, f)
            }
            tried += "${f.encoding.containerBits}-bit container/${f.sourceBits} valid"
        }
        if (prober.sharedFallback && prober.tryOpenShared(ladder.first()))
            return OutputPlan(OutputMode.SHARED, source, ladder.first(), MixerSelection.None("exclusive refused"),
                "WASAPI shared (allowed in settings): the device refused exclusive mode for this format, so Windows mixes and converts")
        if (com.fidelis.desktop.DeviceResolver.isStale(prober.lastMessage())) throw FormatRefusedException(
            "The output device is not available (unplugged, asleep, or reconnected to another USB port). Plug it in, or choose it again in the device menu.")
        val msg = prober.lastMessage()
        // Only a format answer is a refusal; anything else (buffer, driver, device state) is reported as what it is.
        if (!msg.contains("refuses exclusive") && !msg.contains("0x88890008", true) && msg.contains("0x8889", true)) throw FormatRefusedException(
            "Windows could not start the exclusive stream (${source.sourceBits}-bit/${source.sampleRate} Hz): $msg. Try again; if it repeats, replug the DAC.")
        throw FormatRefusedException(
            "The device refused ${source.sourceBits}-bit/${source.sampleRate} Hz/${source.channels}ch in exclusive mode " +
                "(tried ${tried.joinToString()}). Fidelis does not resample: ${prober.lastMessage()}",
        )
    }

    /**
     * DSP on: integer output (exclusive mode takes no float on most USB DACs) with TPDF dither,
     * 24-in-32 first. Rate: the chosen output rate, else the source's, else (only because DSP is
     * on and resampling is allowed) another rate the device accepts.
     */
    private fun planDsp(source: FormatSpec, s: DspSettings): OutputPlan {
        val rates = (listOfNotNull(s.outputRate) + if (s.outputRate != null) emptyList() else
            listOf(source.sampleRate) + DSP_FALLBACK_RATES.sortedBy { if (it % source.sampleRate == 0 || source.sampleRate % it == 0) 0 else 1 }).distinct()
        val key = Key(prober.deviceId, source.sampleRate, source.channels, source.sourceBits, s.outputRate ?: 0)
        val ladder = rates.flatMap { dspCandidates(it, source.channels) }
        prober.currentFormat()?.takeIf { it in ladder && (s.outputRate == null || it.sampleRate == s.outputRate) && it.sampleRate == ladder.first().sampleRate }
            ?.let { return dspPlan(source, it, s) }
        synchronized(accepted) { accepted[key] }?.let { return dspPlan(source, it, s) }
        if (prober.busy()) return dspPlan(source, ladder.first(), s)
        for (f in ladder) if (prober.tryOpen(f)) {
            synchronized(accepted) { accepted[key] = f }
            return dspPlan(source, f, s)
        }
        throw FormatRefusedException("The device refused every DSP output format (rates ${rates.joinToString()}): ${prober.lastMessage()}")
    }

    companion object {
        val DSP_FALLBACK_RATES = listOf(48_000, 96_000, 44_100, 88_200, 192_000, 176_400)

        fun dspCandidates(rate: Int, channels: Int) = listOf(
            FormatSpec(rate, PcmEncoding.PCM_32, channels, 24),
            FormatSpec(rate, PcmEncoding.PCM_24_PACKED, channels, 24),
            FormatSpec(rate, PcmEncoding.PCM_32, channels, 32),
            FormatSpec(rate, PcmEncoding.PCM_16, channels, 16),
        )

        fun dspPlan(source: FormatSpec, f: FormatSpec, s: DspSettings): OutputPlan {
            val what = buildList {
                s.preset?.let { add("EQ \"${it.name}\"") }
                if (f.sampleRate != source.sampleRate) add("resampled to ${f.sampleRate} Hz")
                add("${f.sourceBits}-bit" + if (s.dither && f.sourceBits < 32) " with TPDF dither" else "")
            }.joinToString(", ")
            return OutputPlan(OutputMode.DSP, source, f, MixerSelection.None("DSP active"), "WASAPI exclusive, DSP on: $what")
        }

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
