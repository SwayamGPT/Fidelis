package com.fidelis.player.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioMixerAttributes
import com.fidelis.audio.api.AudioFlingerParser
import com.fidelis.audio.api.AudioOutputStatus
import com.fidelis.audio.api.FlingerParse
import com.fidelis.audio.api.OutputAssessor
import com.fidelis.audio.api.OutputObservation
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import java.util.concurrent.TimeUnit

/**
 * Gathers evidence while a track plays and turns it into an [AudioOutputStatus]. Framework
 * confirmation needs `dumpsys media.audio_flinger`, which needs the DUMP permission: a one-time
 * `adb shell pm grant com.fidelis.player android.permission.DUMP`. Without it the status stays at
 * REQUESTED_ONLY and the UI never claims bit-perfect.
 */
class OutputVerifier(private val ctx: Context, private val output: AndroidAudioOutput) {

    fun dumpGranted(): Boolean = ctx.checkSelfPermission(Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED

    private fun flinger(): FlingerParse? {
        if (!dumpGranted()) return null
        return runCatching {
            val p = ProcessBuilder("dumpsys", "media.audio_flinger").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor(5, TimeUnit.SECONDS)
            AudioFlingerParser.parse(text)
        }.getOrNull()
    }

    /** Call off the main thread, while playing. */
    fun assess(plan: OutputPlan): AudioOutputStatus {
        val track = output.currentTrack
        val readback = runCatching { output.readbackMixer() }.getOrNull()
        val routed = track?.routedDevice
        val dev = output.usbDevice
        val obs = OutputObservation(
            plan = plan,
            device = dev?.productName?.toString(),
            preferredSetAccepted = output.preferredSetAccepted,
            readbackBitPerfect = readback?.let { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT },
            readbackRate = readback?.format?.sampleRate,
            trackEncoding = track?.audioFormat?.let { PcmEncoding.fromAndroid(it) },
            trackSampleRate = track?.sampleRate,
            routedToUsb = routed?.let { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE },
            flinger = flinger(),
            // The DAC's own clock is owned by the kernel driver on phones; see Phase 0 (A-tests).
            deviceRate = null,
            deviceRateSource = null,
        )
        return OutputAssessor.assess(obs)
    }
}
