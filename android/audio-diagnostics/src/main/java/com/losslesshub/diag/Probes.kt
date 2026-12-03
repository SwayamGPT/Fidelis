package com.losslesshub.diag

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioMixerAttributes
import com.losslesshub.diag.core.AsoundParser
import com.losslesshub.diag.core.AsoundStream
import com.losslesshub.diag.core.MixerCandidate
import com.losslesshub.diag.core.PcmEncoding
import com.losslesshub.diag.core.UsbAudioDescriptors
import com.losslesshub.diag.core.UsbAudioInfo
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

val MEDIA_ATTRS: AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
    .build()

/** A mixer config together with the framework object we must pass back to setPreferredMixerAttributes. */
data class OfferedMixer(val candidate: MixerCandidate, val raw: AudioMixerAttributes)

object AudioProbe {
    private val USB_TYPES = setOf(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE)

    fun findUsbOutput(am: AudioManager): AudioDeviceInfo? =
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in USB_TYPES }

    fun isUsb(dev: AudioDeviceInfo?): Boolean = dev != null && dev.type in USB_TYPES

    fun offeredMixers(am: AudioManager, dev: AudioDeviceInfo): List<OfferedMixer> =
        am.getSupportedMixerAttributes(dev).map { m ->
            val f = m.format
            OfferedMixer(
                MixerCandidate(
                    sampleRate = f.sampleRate,
                    encoding = PcmEncoding.fromAndroid(f.encoding),
                    rawEncoding = f.encoding,
                    channelMask = f.channelMask,
                    channelCount = f.channelCount,
                    bitPerfect = m.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT,
                ),
                m,
            )
        }

    data class Readback(val bitPerfect: Boolean?, val rate: Int?, val encoding: Int?)

    fun readback(am: AudioManager, dev: AudioDeviceInfo): Readback {
        val m = am.getPreferredMixerAttributes(MEDIA_ATTRS, dev) ?: return Readback(null, null, null)
        return Readback(
            m.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT,
            m.format.sampleRate,
            m.format.encoding,
        )
    }

    /** Devices that active playbacks (ours included) are routed to. null if the framework hides it. */
    fun activePlaybackRoutedToUsb(am: AudioManager): Boolean? {
        val devices = am.activePlaybackConfigurations
            .filter { it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA }
            .mapNotNull { it.audioDeviceInfo }
        if (devices.isEmpty()) return null
        return devices.any { isUsb(it) }
    }
}

object FlingerProbe {
    fun dumpPermissionGranted(ctx: Context): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED

    /** Runs `dumpsys media.audio_flinger`. Returns null if it cannot be executed at all. */
    fun dump(): String? = runCatching {
        val p = ProcessBuilder("dumpsys", "media.audio_flinger").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(8, TimeUnit.SECONDS)
        out
    }.getOrNull()
}

object AsoundProbe {
    data class Snapshot(val path: String, val raw: String, val parsed: AsoundStream?)

    /**
     * Reads every /proc/asound/cardN/streamM file and returns the parsed streams. SELinux usually blocks
     * this for normal apps; then the adb helper script captures it instead.
     */
    fun runningStreams(): Pair<List<Snapshot>, String?> {
        val root = File("/proc/asound")
        val cards = runCatching { root.listFiles { f -> f.name.matches(Regex("card\\d+")) }?.toList() }
            .getOrNull() ?: return emptyList<Snapshot>() to "cannot list /proc/asound (likely SELinux)"
        val out = mutableListOf<Snapshot>()
        var err: String? = null
        for (card in cards) {
            val streams = card.listFiles { f -> f.name.startsWith("stream") } ?: continue
            for (s in streams) {
                runCatching { s.readText() }
                    .onSuccess { txt -> out += Snapshot(s.path, txt, AsoundParser.parsePlayback(txt)) }
                    .onFailure { err = "read ${s.path}: ${it.javaClass.simpleName}" }
            }
        }
        if (out.isEmpty() && err == null) err = "no USB stream files visible"
        return out to err
    }
}

/** Read-only USB descriptor inspection and UAC2 clock queries. Never claims interfaces itself. */
class UsbProbe(private val ctx: Context) {
    private val um = ctx.getSystemService(UsbManager::class.java)

    data class Result(
        val device: UsbDevice?,
        val permission: Boolean,
        val rawDescriptors: ByteArray?,
        val info: UsbAudioInfo?,
        val currentRate: Int?,
        val rateRanges: List<IntRange>,
        val notes: List<String>,
    )

    fun findAudioDevice(): UsbDevice? = um.deviceList.values.firstOrNull { d ->
        (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
    }

    /** Blocks (call off the main thread) until the user answers the USB permission dialog. */
    fun ensurePermission(dev: UsbDevice): Boolean {
        if (um.hasPermission(dev)) return true
        val action = "${ctx.packageName}.USB_PERMISSION"
        val latch = CountDownLatch(1)
        var granted = false
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                latch.countDown()
            }
        }
        ctx.registerReceiver(rx, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        try {
            val pi = PendingIntent.getBroadcast(
                ctx, 0, Intent(action).setPackage(ctx.packageName), PendingIntent.FLAG_MUTABLE
            )
            um.requestPermission(dev, pi)
            latch.await(60, TimeUnit.SECONDS)
        } finally {
            ctx.unregisterReceiver(rx)
        }
        return granted || um.hasPermission(dev)
    }

    fun probe(queryClock: Boolean): Result {
        val notes = mutableListOf<String>()
        val dev = findAudioDevice() ?: return Result(null, false, null, null, null, emptyList(), listOf("No USB audio-class device in UsbManager"))
        val perm = ensurePermission(dev)
        if (!perm) return Result(dev, false, null, null, null, emptyList(), listOf("USB permission denied"))
        val conn = um.openDevice(dev) ?: return Result(dev, true, null, null, null, emptyList(), listOf("openDevice returned null"))
        try {
            val raw = conn.rawDescriptors
            val info = raw?.let { UsbAudioDescriptors.parse(it) }
            var rate: Int? = null
            var ranges: List<IntRange> = emptyList()
            val acIface = info?.audioControlInterface
            if (queryClock && info?.uacVersion == 2 && acIface != null && info.clockSourceIds.isNotEmpty()) {
                val clock = info.clockSourceIds.first()
                val wIndex = (clock shl 8) or acIface
                // GET CUR, CS_SAM_FREQ_CONTROL (0x01), class request to interface, device-to-host.
                val cur = ByteArray(4)
                val n = conn.controlTransfer(0xA1, 0x01, 0x0100, wIndex, cur, 4, 1000)
                if (n == 4) rate = UsbAudioDescriptors.le32(cur, 0)
                else notes += "UAC2 GET_CUR failed ($n): the kernel audio driver owns the interface; expected on most phones"
                val rbuf = ByteArray(2 + 12 * 32)
                val rn = conn.controlTransfer(0xA1, 0x02, 0x0100, wIndex, rbuf, rbuf.size, 1000)
                if (rn > 0) ranges = UsbAudioDescriptors.parseFrequencyRanges(rbuf, rn)
                else notes += "UAC2 GET RANGE failed ($rn)"
            } else if (queryClock) {
                notes += "Clock query skipped: not a UAC2 device or no clock source in descriptors"
            }
            return Result(dev, true, raw, info, rate, ranges, notes)
        } finally {
            conn.close()
        }
    }
}
