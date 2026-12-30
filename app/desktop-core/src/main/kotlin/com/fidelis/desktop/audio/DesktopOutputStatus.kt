package com.fidelis.desktop.audio

import com.fidelis.audio.api.AudioOutputStatus
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.VerificationLevel

/**
 * The Windows evidence for a bit-perfect claim: the engine reports an exclusive-mode stream that
 * is running in exactly the planned format. Windows applies no volume, mixing or resampling to an
 * exclusive stream, so that is the OS-level confirmation (FRAMEWORK_CONFIRMED). Whether the DAC
 * itself runs at that rate is not observable here, so DEVICE_CONFIRMED is never claimed.
 */
object DesktopOutputAssessor {
    fun assess(plan: OutputPlan?, status: EngineStatus?, deviceId: String?, deviceName: String?): AudioOutputStatus {
        if (plan == null || status == null) return AudioOutputStatus(OutputMode.UNAVAILABLE, VerificationLevel.NONE, null, null, deviceName, listOf("Nothing playing"))
        val reasons = mutableListOf(plan.reason)
        val problems = mutableListOf<String>()
        val f = plan.trackFormat
        when (status.state) {
            EngineState.RUNNING -> {}
            EngineState.DEVICE_INVALIDATED -> problems += "The device was removed or taken by another application"
            EngineState.ERROR -> problems += "Device error (HRESULT 0x%08x)".format(status.lastHresult)
            EngineState.CLOSED -> problems += "Output is closed"
        }
        if (status.state == EngineState.RUNNING) {
            if (!status.exclusive) problems += "Stream is not in exclusive mode"
            if (status.sampleRate != f.sampleRate) problems += "Device runs at ${status.sampleRate} Hz, source is ${f.sampleRate} Hz"
            if (status.containerBits != f.encoding.containerBits || status.validBits != f.sourceBits)
                problems += "Device format ${status.validBits}/${status.containerBits}-bit differs from the plan (${f.sourceBits}/${f.encoding.containerBits})"
            if (status.channels != f.channels) problems += "Device has ${status.channels} channels, source has ${f.channels}"
            val n = status.processing.activeEffects
            if (n != null && n > 0) problems += "Windows reports $n audio effect(s) active on this stream"
        }
        val simulated = deviceId == "null"
        if (simulated) reasons += "Simulated device: nothing reaches a DAC"
        if (problems.isNotEmpty()) return AudioOutputStatus(plan.mode, VerificationLevel.NONE, plan.source, f, deviceName, reasons, problems)
        if (simulated) return AudioOutputStatus(OutputMode.UNAVAILABLE, VerificationLevel.NONE, plan.source, f, deviceName, reasons)
        reasons += "Windows reports an exclusive stream at ${status.validBits}/${status.containerBits}-bit, ${status.sampleRate} Hz"
        reasons += processingReasons(status.processing)
        if (status.underrunEvents > 0) reasons += "${status.underrunEvents} underrun(s) since the device opened (gaps, not altered samples)"
        return AudioOutputStatus(plan.mode, VerificationLevel.FRAMEWORK_CONFIRMED, plan.source, f, deviceName, reasons)
    }

    /**
     * Windows' own processing, as far as it is observable. Exclusive mode bypasses the audio engine
     * and its enhancement APOs whatever the raw outcome, so a refused raw request is a caveat,
     * not a failure. Active effects reported by Windows are a failure (handled as a problem above).
     */
    fun processingReasons(p: WindowsProcessing): List<String> = buildList {
        add("Windows audio engine and its effects (APOs) bypassed: exclusive stream")
        when (p.rawApplied) {
            true -> add("Raw mode granted: Windows was asked to skip all processing except an endpoint's always-on processing")
            false -> add("The endpoint refused raw mode" + (if (p.rawSupported == false) " (it does not advertise it)" else "") +
                ": processing inside the driver cannot be ruled out")
            null -> {}
        }
        when (p.activeEffects) {
            0 -> add("Windows reports no audio effects active on this stream")
            null -> if (p.rawApplied != null) add("Active effects not reported by this Windows version")
            else -> {}
        }
    }

    /** One line for the signal path; null when nothing is known (simulated device). */
    fun processingSummary(p: WindowsProcessing, exclusive: Boolean): String? {
        if (p == WindowsProcessing() || !exclusive) return null
        return listOfNotNull(
            "Audio engine + APOs bypassed (exclusive)",
            when (p.rawApplied) { true -> "raw mode granted"; false -> "raw mode refused by the endpoint"; null -> null },
            p.activeEffects?.let { if (it == 0) "0 active effects" else "$it ACTIVE effect(s)" },
            p.sysFxDisabled?.let { if (it) "enhancements disabled on the endpoint" else null },
        ).joinToString(" · ")
    }

    /** Desktop wording for the badge (the shared badge text names Android). */
    fun badge(s: AudioOutputStatus): String = when {
        s.showBitPerfectBadge -> if (s.mode == OutputMode.BIT_PERFECT_PADDED) "BIT-PERFECT · padded · WASAPI exclusive" else "BIT-PERFECT · WASAPI exclusive"
        s.problems.isNotEmpty() -> "NOT bit-perfect"
        s.mode == OutputMode.UNAVAILABLE -> if (s.reasons.any { it.startsWith("Simulated") }) "Simulated output" else "No output"
        s.mode == OutputMode.DSP -> "DSP · WASAPI exclusive"
        else -> s.mode.label
    }
}
