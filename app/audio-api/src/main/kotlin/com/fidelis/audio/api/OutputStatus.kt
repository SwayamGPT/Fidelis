package com.fidelis.audio.api

/** How audio reaches the DAC. Shown to the user; never upgraded without evidence. */
enum class OutputMode(val label: String) {
    /** Bit-perfect mixer, same encoding as the source. */
    BIT_PERFECT("Bit-perfect"),
    /** Bit-perfect mixer, source zero-padded into a wider integer container (lossless). */
    BIT_PERFECT_PADDED("Bit-perfect (padded)"),
    /** Our own DSP (EQ / resampler) is active: deliberately not bit-perfect. */
    DSP("DSP"),
    /** Android's normal mixer: may resample, mix and apply volume. */
    SHARED("Android mixer"),
    /** Fidelis drives the USB DAC itself (usbfs), bypassing Android's mixer. Experimental. */
    DIRECT_USB("Direct USB"),
    /** An exclusive OS stream (AAudio exclusive, WASAPI exclusive): no system mixing; vendor/driver processing after it unverified. */
    EXCLUSIVE("Exclusive"),
    /** Nothing to play to. */
    UNAVAILABLE("Unavailable"),
}

/** The output decision before playback starts. */
data class OutputPlan(
    val mode: OutputMode,
    val source: FormatSpec,
    /** Format the AudioTrack must be created with (== mixer format when bit-perfect). */
    val trackFormat: FormatSpec,
    val selection: MixerSelection,
    val reason: String,
)

/** What is actually happening, with the evidence behind the claim. */
data class AudioOutputStatus(
    val mode: OutputMode,
    val level: VerificationLevel,
    val source: FormatSpec?,
    val output: FormatSpec?,
    val device: String?,
    /** Evidence and caveats, in order. */
    val reasons: List<String>,
    /** Non-empty = the bit-perfect claim was withdrawn. */
    val problems: List<String> = emptyList(),
    /** Mixer modes: what Android actually sends the DAC (from audio_flinger), e.g. "24/44.1 · not resampled". */
    val mixerNote: String? = null,
    /** Direct USB: every transport fact holds for this segment on a confirmed DAC profile. */
    val directVerified: Boolean = false,
) {
    /** The UI shows "BIT-PERFECT" only from FRAMEWORK_CONFIRMED up (REQUESTED_ONLY is never a pass). */
    val showBitPerfectBadge: Boolean
        get() = (mode == OutputMode.DIRECT_USB && directVerified && problems.isEmpty()) ||
            ((mode == OutputMode.BIT_PERFECT || mode == OutputMode.BIT_PERFECT_PADDED) &&
            problems.isEmpty() && level >= VerificationLevel.FRAMEWORK_CONFIRMED)

    val badge: String
        get() = when {
            mode == OutputMode.DIRECT_USB -> when {
                showBitPerfectBadge -> "BIT-PERFECT · DIRECT USB VERIFIED"
                problems.isNotEmpty() -> "Direct USB · " + problems.first().substringBefore(":")
                else -> "Direct USB · experimental" + (mixerNote?.let { " · $it" } ?: "")
            }
            showBitPerfectBadge -> "BIT-PERFECT · " + when (level) {
                VerificationLevel.DEVICE_CONFIRMED -> "DAC confirmed"
                VerificationLevel.END_TO_END_VERIFIED -> "measured"
                else -> "Android confirmed"
            }
            mode == OutputMode.BIT_PERFECT || mode == OutputMode.BIT_PERFECT_PADDED ->
                if (problems.isNotEmpty()) "NOT bit-perfect" else "Bit-perfect requested · unconfirmed"
            else -> mode.label + (mixerNote?.let { " · $it" } ?: "")
        }
}

object OutputPlanner {
    /**
     * Picks the output for [source]: an exact bit-perfect mixer config, else a lossless wider
     * container, else Android's shared mixer with the reason. [dspActive] forces DSP mode.
     */
    fun plan(source: FormatSpec, offered: List<MixerCandidate>, usbDacPresent: Boolean, dspActive: Boolean = false, dspOutputRate: Int? = null): OutputPlan {
        if (dspActive) {
            // DSP output is float32 at the DSP's rate, played through Android's mixer: processed by design, never "bit-perfect".
            return OutputPlan(OutputMode.DSP, source, FormatSpec(dspOutputRate ?: source.sampleRate, PcmEncoding.FLOAT, source.channels, 32),
                MixerSelection.None("DSP active"), "DSP is on (EQ/resampler): output is processed by design")
        }
        if (!usbDacPresent) {
            return OutputPlan(OutputMode.SHARED, source, source, MixerSelection.None("no USB DAC"),
                "No USB DAC connected: playing through Android's mixer")
        }
        return when (val sel = MixerSelector.select(source, offered)) {
            is MixerSelection.Exact -> OutputPlan(OutputMode.BIT_PERFECT, source, source, sel, "Exact bit-perfect configuration offered")
            is MixerSelection.LosslessWidening -> OutputPlan(
                OutputMode.BIT_PERFECT_PADDED, source,
                FormatSpec(source.sampleRate, sel.candidate.encoding!!, source.channels, source.sourceBits), sel,
                "${source.sourceBits}-bit source carried in ${sel.candidate.encoding} (zero-padded, lossless)",
            )
            is MixerSelection.None -> OutputPlan(OutputMode.SHARED, source, source, sel, "Bit-perfect not available: ${sel.reason}")
        }
    }
}

/** Observations gathered while a track plays. All optional: missing evidence lowers the level, it never passes. */
data class OutputObservation(
    val plan: OutputPlan,
    val device: String?,
    val preferredSetAccepted: Boolean?,
    val readbackBitPerfect: Boolean?,
    val readbackRate: Int?,
    val trackEncoding: PcmEncoding?,
    val trackSampleRate: Int?,
    val routedToUsb: Boolean?,
    val flinger: FlingerParse?,
    val deviceRate: Int?,
    val deviceRateSource: String?,
)

object OutputAssessor {
    private fun khz(r: Int) = (r / 1000.0).let { if (it == it.toLong().toDouble()) it.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, it) }

    /**
     * Without a bit-perfect mixer, Android's own dump still says what the DAC is sent: the active
     * USB output thread's rate and format. Reported plainly (resampled or not); never a pass.
     */
    private fun mixerPath(o: OutputObservation, src: FormatSpec, reasons: MutableList<String>): String? {
        val f = o.flinger
        if (f == null || f.permissionDenied) { reasons += "Grant DUMP via adb to see what Android sends the DAC"; return null }
        val usb = f.threads.filter { it.isUsb }
        val t = usb.firstOrNull { it.standby == false } ?: usb.firstOrNull { it.standby != true } ?: run {
            reasons += "audio_flinger: no active USB output thread seen"; return null
        }
        val rate = t.sampleRate ?: return null
        val bits = t.halBits
        reasons += "audio_flinger: the DAC is sent ${rate} Hz, ${t.halFormat ?: "unknown format"} (thread ${t.name ?: "?"}, ${t.typeName ?: "type ${t.typeId}"})"
        return when {
            rate != src.sampleRate -> "resampled to ${khz(rate)} kHz"
            t.halIsFloat -> "${khz(rate)} kHz float · not resampled"
            bits != null && bits < src.sourceBits -> "reduced to $bits-bit · not resampled"
            else -> "${bits ?: src.sourceBits}/${khz(rate)} · not resampled"
        }
    }

    fun assess(o: OutputObservation): AudioOutputStatus {
        val p = o.plan
        val src = p.source
        val reasons = mutableListOf(p.reason)
        if (p.mode != OutputMode.BIT_PERFECT && p.mode != OutputMode.BIT_PERFECT_PADDED) {
            if (p.mode == OutputMode.SHARED && o.trackSampleRate != null && o.trackSampleRate != src.sampleRate) {
                reasons += "Track runs at ${o.trackSampleRate} Hz: Android resamples ${src.sampleRate} Hz"
            }
            return AudioOutputStatus(p.mode, VerificationLevel.NONE, src, p.trackFormat, o.device, reasons, mixerNote = mixerPath(o, src, reasons))
        }
        val problems = mutableListOf<String>()
        if (o.preferredSetAccepted == false) problems += "Android refused the bit-perfect mixer request"
        if (o.readbackBitPerfect == false) problems += "Mixer readback is not bit-perfect"
        if (o.readbackRate != null && o.readbackRate != src.sampleRate) problems += "Mixer runs at ${o.readbackRate} Hz, source is ${src.sampleRate} Hz"
        if (o.trackSampleRate != null && o.trackSampleRate != src.sampleRate) problems += "Track rate ${o.trackSampleRate} Hz differs from source"
        if (o.trackEncoding != null && o.trackEncoding != p.trackFormat.encoding) problems += "Track encoding ${o.trackEncoding} differs from mixer ${p.trackFormat.encoding}"
        if (o.routedToUsb == false) problems += "Audio is not routed to the USB DAC"
        if (problems.isNotEmpty()) return AudioOutputStatus(p.mode, VerificationLevel.NONE, src, p.trackFormat, o.device, reasons, problems)

        var level = if (o.preferredSetAccepted == true && o.readbackBitPerfect == true) VerificationLevel.REQUESTED_ONLY else VerificationLevel.NONE
        val f = o.flinger
        when {
            f == null || f.permissionDenied -> reasons += "Android's audio service not observed (grant DUMP via adb to confirm)"
            f.threads.isEmpty() -> reasons += "audio_flinger dump not parsable"
            else -> {
                val match = f.threads.firstOrNull {
                    it.isBitPerfect && it.sampleRate == src.sampleRate && it.standby != true && !it.halIsFloat &&
                        (it.halBits == null || it.halBits!! >= src.sourceBits)
                }
                if (match != null && level == VerificationLevel.REQUESTED_ONLY) {
                    level = VerificationLevel.FRAMEWORK_CONFIRMED
                    reasons += "audio_flinger: BIT_PERFECT thread ${match.name} @ ${match.sampleRate} Hz, ${match.halFormat}"
                } else if (match == null) {
                    problems += "audio_flinger shows no active bit-perfect thread at ${src.sampleRate} Hz"
                }
            }
        }
        if (o.deviceRate != null) {
            if (AsoundParser.rateMatches(o.deviceRate, src.sampleRate)) {
                if (level == VerificationLevel.FRAMEWORK_CONFIRMED) level = VerificationLevel.DEVICE_CONFIRMED
                reasons += "DAC reports ${o.deviceRate} Hz (${o.deviceRateSource})"
            } else {
                problems += "DAC reports ${o.deviceRate} Hz (${o.deviceRateSource}), expected ${src.sampleRate} Hz"
            }
        }
        if (problems.isNotEmpty()) level = VerificationLevel.NONE
        return AudioOutputStatus(p.mode, level, src, p.trackFormat, o.device, reasons, problems)
    }
}
