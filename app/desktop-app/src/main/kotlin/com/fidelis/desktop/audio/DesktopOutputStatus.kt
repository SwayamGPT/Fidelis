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
        }
        val simulated = deviceId == "null"
        if (simulated) reasons += "Simulated device: nothing reaches a DAC"
        if (problems.isNotEmpty()) return AudioOutputStatus(plan.mode, VerificationLevel.NONE, plan.source, f, deviceName, reasons, problems)
        if (simulated) return AudioOutputStatus(OutputMode.UNAVAILABLE, VerificationLevel.NONE, plan.source, f, deviceName, reasons)
        reasons += "Windows reports an exclusive stream at ${status.validBits}/${status.containerBits}-bit, ${status.sampleRate} Hz"
        if (status.underrunEvents > 0) reasons += "${status.underrunEvents} underrun(s) since the device opened (gaps, not altered samples)"
        return AudioOutputStatus(plan.mode, VerificationLevel.FRAMEWORK_CONFIRMED, plan.source, f, deviceName, reasons)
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
