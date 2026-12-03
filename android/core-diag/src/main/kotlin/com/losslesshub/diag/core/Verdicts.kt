package com.losslesshub.diag.core

/**
 * Everything observed during one playback test. Built by the app, judged here.
 * Rule of the project: a test never PASSes on a request alone (REQUESTED_ONLY is not a pass).
 */
data class PlaybackObservation(
    val testName: String,
    val source: FormatSpec,
    val selection: MixerSelection,
    val setPreferredReturned: Boolean?,
    /** Read back via getPreferredMixerAttributes after setting. */
    val readbackBitPerfect: Boolean?,
    val readbackRate: Int?,
    /** Encoding of the AudioTrack that actually played (from our own track or Media3's AudioTrackConfig). */
    val trackEncoding: PcmEncoding?,
    val trackRawEncoding: Int?,
    val trackSampleRate: Int?,
    val routedToUsb: Boolean?,
    /** null = dumpsys not available (no DUMP permission or exec blocked). */
    val flinger: FlingerParse?,
    /**
     * Device-side sample rate: DAC's UAC2 clock (GET_CUR) or the kernel's feedback-derived
     * "Momentary freq" from /proc/asound. null if neither could be read.
     */
    val deviceRate: Int?,
    val deviceRateSource: String?,
    /** Bits per sample on the USB wire from /proc/asound (e.g. 24 for S24_3LE), if readable. */
    val wireBits: Int?,
    val indicator: IndicatorAnswer,
)

object Verdicts {

    fun judgePlayback(o: PlaybackObservation): TestResult {
        val reasons = mutableListOf<String>()
        val fails = mutableListOf<String>()

        // 1. Was the format offered at all?
        val candidate = when (val s = o.selection) {
            is MixerSelection.Exact -> { reasons += "Bit-perfect mixer config offered exactly for ${o.source}"; s.candidate }
            is MixerSelection.LosslessWidening -> {
                reasons += "Bit-perfect config offered with wider container ${s.candidate.encoding} for ${o.source.sourceBits}-bit source (lossless zero-padding)"
                s.candidate
            }
            is MixerSelection.None -> {
                return TestResult(o.testName, TestStatus.NOT_SUPPORTED, VerificationLevel.NONE,
                    listOf("Not offered by phone+DAC: ${s.reason}"))
            }
        }

        // 2. Request accepted and read back?
        if (o.setPreferredReturned != true) fails += "setPreferredMixerAttributes returned ${o.setPreferredReturned}"
        if (o.readbackBitPerfect != true) fails += "getPreferredMixerAttributes readback is not bit-perfect (${o.readbackBitPerfect})"
        if (o.readbackRate != null && o.readbackRate != o.source.sampleRate) fails += "Readback rate ${o.readbackRate} != ${o.source.sampleRate}"

        // 3. The track that actually played.
        if (o.trackSampleRate != null && o.trackSampleRate != o.source.sampleRate) {
            fails += "Playing AudioTrack rate ${o.trackSampleRate} Hz != source ${o.source.sampleRate} Hz (resampled before the mixer)"
        }
        when {
            o.trackEncoding == null && o.trackRawEncoding != null ->
                fails += "Playing AudioTrack uses unrecognised encoding ${o.trackRawEncoding}"
            o.trackEncoding != null && !MixerSelector.preservesPrecision(o.trackEncoding, o.source.sourceBits) ->
                fails += "Playing AudioTrack encoding ${o.trackEncoding} cannot carry ${o.source.sourceBits}-bit integer PCM"
            o.trackEncoding != null && candidate.encoding != null && o.trackEncoding != candidate.encoding ->
                fails += "AudioTrack encoding ${o.trackEncoding} differs from mixer encoding ${candidate.encoding}; bit-perfect requires the same AudioFormat"
            o.trackEncoding != null -> reasons += "AudioTrack encoding ${o.trackEncoding} matches mixer config"
        }
        if (o.routedToUsb == false) fails += "AudioTrack is not routed to the USB DAC"
        if (o.routedToUsb == true) reasons += "AudioTrack routed to USB device"

        if (fails.isNotEmpty()) {
            return TestResult(o.testName, TestStatus.FAIL, VerificationLevel.NONE, fails + reasons)
        }
        var level = VerificationLevel.REQUESTED_ONLY

        // 4. Framework observation (audio_flinger).
        val flinger = o.flinger
        when {
            flinger == null -> reasons += "dumpsys unavailable: framework not observed (grant DUMP, see README)"
            flinger.permissionDenied -> reasons += "dumpsys permission denied: framework not observed (grant DUMP, see README)"
            flinger.threads.isEmpty() -> reasons += "dumpsys returned no parsable output threads (format changed?); raw dump saved"
            else -> {
                val bp = flinger.threads.filter { it.isBitPerfect }
                val match = bp.firstOrNull {
                    it.sampleRate == o.source.sampleRate && it.standby != true && !it.halIsFloat &&
                        (it.halBits == null || it.halBits!! >= o.source.sourceBits)
                }
                if (match != null) {
                    level = VerificationLevel.FRAMEWORK_CONFIRMED
                    reasons += "audio_flinger: active BIT_PERFECT thread ${match.name} @ ${match.sampleRate} Hz, HAL ${match.halFormat}, devices ${match.outputDevices}"
                } else {
                    val detail = if (bp.isEmpty()) "no BIT_PERFECT thread present"
                    else bp.joinToString { "${it.name}@${it.sampleRate} ${it.halFormat} standby=${it.standby}" }
                    fails += "audio_flinger does not show an active bit-perfect thread matching the source ($detail)"
                }
            }
        }
        if (fails.isNotEmpty()) {
            return TestResult(o.testName, TestStatus.FAIL, level, fails + reasons)
        }

        // 5. Device observation (DAC's own report, or its indicator).
        var deviceConfirmed = false
        if (o.deviceRate != null) {
            if (AsoundParser.rateMatches(o.deviceRate, o.source.sampleRate)) {
                deviceConfirmed = true
                reasons += "Device side reports ${o.deviceRate} Hz (${o.deviceRateSource})"
            } else {
                fails += "Device side reports ${o.deviceRate} Hz (${o.deviceRateSource}), expected ${o.source.sampleRate} Hz"
            }
        }
        if (o.wireBits != null) {
            if (o.wireBits >= o.source.sourceBits) reasons += "USB wire format carries ${o.wireBits} bits"
            else fails += "USB wire format carries only ${o.wireBits} bits for a ${o.source.sourceBits}-bit source"
        }
        when (o.indicator) {
            IndicatorAnswer.MATCHES -> { deviceConfirmed = true; reasons += "User: DAC indicator matches" }
            IndicatorAnswer.DOES_NOT_MATCH -> fails += "User: DAC indicator does NOT match ${o.source.sampleRate} Hz"
            IndicatorAnswer.NO_INDICATOR -> reasons += "DAC has no rate indicator"
            IndicatorAnswer.NOT_ASKED -> {}
        }
        if (fails.isNotEmpty()) {
            return TestResult(o.testName, TestStatus.FAIL, level, fails + reasons)
        }
        if (deviceConfirmed && level == VerificationLevel.FRAMEWORK_CONFIRMED) {
            level = VerificationLevel.DEVICE_CONFIRMED
        } else if (!deviceConfirmed) {
            reasons += "Device-side rate not confirmed"
        }

        val status = if (level == VerificationLevel.DEVICE_CONFIRMED) TestStatus.PASS else TestStatus.INCONCLUSIVE
        return TestResult(o.testName, status, level, reasons)
    }

    fun judgeUsbDetection(
        usbOutputFound: Boolean,
        productName: String?,
        offered: List<MixerCandidate>,
    ): TestResult {
        if (!usbOutputFound) {
            return TestResult("usb_detection", TestStatus.FAIL, VerificationLevel.NONE,
                listOf("No USB audio output device found. Is the DAC plugged in (and not in a hub that hides it)?"))
        }
        val bp = offered.filter { it.bitPerfect }
        val reasons = mutableListOf("USB output found: $productName", "Mixer attributes offered: ${offered.size}, bit-perfect: ${bp.size}")
        if (bp.isNotEmpty()) {
            reasons += "Bit-perfect formats: " + bp.joinToString { "${it.encoding ?: it.rawEncoding}@${it.sampleRate}/${it.channelCount}ch" }
        }
        val status = if (bp.isNotEmpty()) TestStatus.PASS else TestStatus.FAIL
        if (bp.isEmpty()) reasons += "This phone/DAC combination exposes no bit-perfect mixer configuration"
        return TestResult("usb_detection", status, VerificationLevel.NONE, reasons)
    }
}
