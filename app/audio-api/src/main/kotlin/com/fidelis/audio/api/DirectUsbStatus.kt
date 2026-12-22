package com.fidelis.audio.api

/** Native stream counters (frames). [completedFrames] is a transport metric; [playedFrames] an estimate. */
data class UsbStreamStats(
    val state: Int,
    val queuedFrames: Long,
    val submittedFrames: Long,
    val completedFrames: Long,
    val playedFrames: Long,
    val ringFrames: Long,
    val ringCapacityFrames: Long,
    val underruns: Long,
    val urbErrors: Long,
    val packetErrors: Long,
    val urbsCompleted: Long,
    val lastErrno: Int,
    /** 2 SCHED_FIFO, 1 nice -19, 0 normal. */
    val priority: Int,
    /** An underrun or transport error happened since the last flush (seek / track start). */
    val interrupted: Boolean,
    val serviceUs: Int,
    val packetsPerUrb: Int,
    val recoveries: Long = 0,
    /** 0 none (synchronous/adaptive), 1 explicit feedback, 2 implicit feedback. */
    val feedbackKind: Int = 0,
    val feedbackLost: Boolean = false,
    /** The DAC's clock as measured from feedback (or the nominal rate). */
    val feedbackRateHz: Double = 0.0,
    val feedbackAccepted: Long = 0,
    val feedbackRejected: Long = 0,
    val feedbackRearms: Long = 0,
    /** Lowest and highest DAC clock measured from feedback (0 = none). */
    val feedbackMinHz: Double = 0.0,
    val feedbackMaxHz: Double = 0.0,
    /** Isolated packets the host controller skipped or failed (counted; playback continued). */
    val lostPackets: Long = 0,
    /** DoP frames whose marker was corrected to keep the alternation (marker byte only). */
    val dopMarkerFixes: Long = 0,
    /** CRC32C checkpoints (every 64 KiB): bytes placed into URBs vs bytes handed to the stream. */
    val crcMatched: Long = 0,
    val crcMismatched: Long = 0,
    val crcConsumedBytes: Long = 0,
) {
    /** The DAC's clock vs nominal, in ppm (feedback only). */
    fun driftPpm(nominalRate: Int): Double? = if (feedbackKind == 0 || feedbackRateHz <= 0) null else (feedbackRateHz - nominalRate) / nominalRate * 1e6
    /** How much the measured clock moved during the session, in ppm. */
    fun wanderPpm(nominalRate: Int): Double? = if (feedbackKind == 0 || feedbackMinHz <= 0) null else (feedbackMaxHz - feedbackMinHz) / nominalRate * 1e6
    val stateName get() = when (state) { 1 -> "prepared"; 2 -> "streaming"; 3 -> "paused"; 4 -> "stopping"; 5 -> "stopped"; 6 -> "disconnected"; 7 -> "failed"; 8 -> "recovering"; else -> "unknown" }
    val alive get() = state in 1..3 || state == 8
    val feedbackName get() = when (feedbackKind) { 1 -> "explicit feedback"; 2 -> "implicit feedback"; else -> "no feedback (the DAC follows the USB clock)" }
    val priorityName get() = when (priority) { 2 -> "SCHED_FIFO"; 1 -> "urgent audio (nice -19)"; else -> "normal (raising priority was refused)" }

    companion object {
        const val SIZE = 30
        fun of(v: LongArray) = UsbStreamStats(v[0].toInt(), v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[9], v[10], v[11].toInt(), v[12].toInt(), v[13] != 0L, v[14].toInt(), v[15].toInt(),
            v[16], v[17].toInt(), v[18] != 0L, v[19] / 1000.0, v[20], v[21], v[22], v[23] / 1000.0, v[24] / 1000.0, v[25], v[26], v[27], v[28], v[29])
    }
}

/** What the direct-USB session established when it configured the DAC. */
data class DirectUsbSetup(
    val device: String,
    val capability: UsbAudioCapability,
    val choice: UsbChoice,
    val requestedRate: Int,
    /** The DAC's GET_CUR answer after SET_CUR, or null if it did not answer. */
    val rateReadback: Int?,
    /** The verified hardware volume level, null if not verified. */
    val volumeDb: Double?,
    val profileConfirmed: Boolean,
    /** Software volume in use (no controllable hardware volume): its level; 0 dB is bit-exact. */
    val softwareVolumeDb: Double? = null,
)

/**
 * The four independent facts behind a direct-USB claim. The badge needs all of them on a DAC
 * profile confirmed on real hardware. None of this says anything about the DAC's internal
 * processing, its volume implementation or its analogue stage.
 */
object DirectUsbAssessor {
    fun assess(plan: OutputPlan, setup: DirectUsbSetup, stats: UsbStreamStats): AudioOutputStatus {
        val src = plan.source
        val cap = setup.capability
        val reasons = mutableListOf(plan.reason)
        val problems = mutableListOf<String>()

        if (setup.requestedRate != src.sampleRate) problems += "resampled ${src.sampleRate} → ${setup.requestedRate} Hz (the DAC does not offer the source rate)"
        val channelsOk = cap.channels == src.channels || (setup.choice.duplicateMono && src.channels == 1 && cap.channels == 2)
        val formatOk = cap.supports(src.sampleRate) && setup.requestedRate == src.sampleRate &&
            cap.bitResolution >= src.sourceBits && channelsOk
        reasons += if (formatOk) "Format confirmed: ${src.sourceBits}-bit / ${src.sampleRate} Hz sent as ${cap.label}" +
            (if (setup.choice.zeroPadded) " (MSB-aligned, zero-padded)" else " (exact)") + "; no resampling, no depth reduction"
            else "Format NOT confirmed for ${src.sourceBits}/${src.sampleRate}".also { problems += "format mismatch: ${cap.label} at ${setup.requestedRate} Hz" }

        val rateOk = setup.rateReadback == src.sampleRate
        reasons += if (rateOk) "DAC rate confirmed: the DAC reads back ${setup.rateReadback} Hz"
            else "DAC rate not confirmed (read back ${setup.rateReadback ?: "nothing"})"
        if (setup.rateReadback != null && !rateOk) problems += "DAC rate: reads back ${setup.rateReadback} Hz, expected ${src.sampleRate}"

        val transportOk = stats.alive && stats.urbErrors == 0L && stats.packetErrors == 0L && stats.urbsCompleted > 0
        reasons += "Transport: ${stats.urbsCompleted} URBs completed, ${stats.urbErrors} URB errors, ${stats.packetErrors} packet errors (${stats.stateName}, " +
            "${stats.packetsPerUrb} packets × ${stats.serviceUs} µs per URB, thread priority ${stats.priorityName})"
        if (!stats.alive) problems += "stream ${stats.stateName}: errno ${stats.lastErrno}"
        else if (stats.urbErrors > 0 || stats.packetErrors > 0) problems += "transport errors: ${stats.urbErrors} URB, ${stats.packetErrors} packet"

        if (stats.feedbackKind != 0) {
            reasons += "Clock: ${stats.feedbackName}, DAC runs at %.2f Hz (%d values accepted, %d rejected, %d re-arms)".format(
                java.util.Locale.ROOT, stats.feedbackRateHz, stats.feedbackAccepted, stats.feedbackRejected, stats.feedbackRearms)
            if (stats.feedbackLost) problems += "feedback lost: the DAC's clock is not being followed"
        }
        if (stats.recoveries > 0) reasons += "Recovered from ${stats.recoveries} USB stall(s)/error burst(s) this session"
        val integrityOk = !stats.interrupted
        reasons += if (integrityOk) "Session integrity: no underrun or transport error since this track or seek started (${stats.underruns} underruns this session)"
            else "Playback interrupted in this segment (${stats.underruns} underruns this session): the claim stays withdrawn until the next track or seek"
        if (!integrityOk) problems += "interrupted: an underrun or transport error in this segment"

        val sw = setup.softwareVolumeDb
        reasons += when {
            sw != null && sw < 0 -> "Software volume %.1f dB: samples are scaled with TPDF dither (the DAC has no volume Fidelis can control)".format(java.util.Locale.ROOT, sw)
            sw != null -> "Software volume at 0 dB: samples pass unchanged"
            setup.volumeDb != null -> "DAC hardware volume %.1f dB (verified by read-back); samples unchanged".format(java.util.Locale.ROOT, setup.volumeDb)
            else -> "DAC hardware volume not verified"
        }
        if (sw != null && sw < 0) problems += "software volume: digital attenuation is active"
        if (!setup.profileConfirmed) reasons += "This DAC's profile is not confirmed yet, so the bit-perfect badge stays off (experimental)"
        reasons += "Not proven: the DAC's internal processing, its volume implementation and its analogue stage"

        val verified = formatOk && rateOk && transportOk && integrityOk && setup.profileConfirmed && problems.isEmpty()
        val level = if (rateOk && transportOk) VerificationLevel.DEVICE_CONFIRMED else VerificationLevel.REQUESTED_ONLY
        val note = "${src.sourceBits}/${"%.1f".format(java.util.Locale.ROOT, src.sampleRate / 1000.0).removeSuffix(".0")} · not resampled".takeIf { formatOk && rateOk }
        return AudioOutputStatus(OutputMode.DIRECT_USB, level, src, plan.trackFormat, setup.device, reasons, problems, note, verified)
    }
}
