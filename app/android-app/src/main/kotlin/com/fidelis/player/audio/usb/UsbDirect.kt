package com.fidelis.player.audio.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import com.fidelis.audio.api.DacProfile
import com.fidelis.audio.api.ProbeStage
import com.fidelis.audio.api.UsbAudioCapability
import com.fidelis.audio.api.UsbAudioDescription
import com.fidelis.audio.api.UsbAudioDescriptors
import com.fidelis.audio.api.UsbCapabilities
import com.fidelis.audio.api.UsbClockQuery
import com.fidelis.audio.api.UsbDacIdentity
import com.fidelis.audio.api.UsbDacReport
import com.fidelis.audio.api.UsbFormatChooser
import com.fidelis.audio.api.UsbProbeResult
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Direct USB, stages P0–P2: finds the USB audio device, asks for permission, reads and parses its
 * descriptors (the USB DAC report) and runs the usbfs probe. Every run opens a fresh connection
 * and closes it; nothing is cached across reconnects. Claiming the interfaces detaches Android's
 * own USB audio driver for the duration; releasing them lets Android reattach it.
 */
class UsbDirect(private val ctx: Context) {
    private val um = ctx.getSystemService(UsbManager::class.java)
    private val prefs = DirectUsbPrefs(ctx)

    fun audioDevice(): UsbDevice? = um.deviceList.values.firstOrNull { d ->
        (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
    }

    /** Asks for permission once (system dialog). False when denied, revoked or timed out. */
    suspend fun ensurePermission(dev: UsbDevice): Boolean {
        if (um.hasPermission(dev)) return true
        val action = "${ctx.packageName}.USB_PERMISSION"
        val granted = withTimeoutOrNull(60_000) {
            suspendCancellableCoroutine { cont ->
                val rx = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        runCatching { ctx.unregisterReceiver(this) }
                        if (cont.isActive) cont.resume(i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                    }
                }
                ctx.registerReceiver(rx, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
                cont.invokeOnCancellation { runCatching { ctx.unregisterReceiver(rx) } }
                // Mutable: UsbManager adds the device and the result to this intent.
                val pi = PendingIntent.getBroadcast(ctx, 7, Intent(action).setPackage(ctx.packageName), PendingIntent.FLAG_MUTABLE)
                um.requestPermission(dev, pi)
            }
        }
        return granted == true && um.hasPermission(dev)
    }

    private fun identity(dev: UsbDevice) = UsbDacIdentity(
        dev.productName ?: "USB audio device", dev.manufacturerName, dev.vendorId, dev.productId,
        runCatching { dev.version.split('.').let { (a, b) -> (a.toInt() shl 8) or b.toInt(16) } }.getOrNull(),
        runCatching { dev.serialNumber }.getOrNull(), dev.deviceName)

    private val android get() = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}"

    private fun describe(c: UsbDeviceConnection, claimAc: Boolean, d: UsbDevice): Triple<ByteArray, UsbAudioDescription, List<UsbAudioCapability>> {
        val raw = c.rawDescriptors ?: ByteArray(0)
        val desc = UsbAudioDescriptors.parse(raw)
        val ac = desc.controlInterface
        val acIf = ac?.let { n -> (0 until d.interfaceCount).map { d.getInterface(it) }.firstOrNull { it.id == n && it.alternateSetting == 0 } }
        // UAC2 rates come from the clock: the AudioControl interface must be ours for class requests.
        val claimed = desc.uacVersion == 2 && claimAc && acIf != null && c.claimInterface(acIf, true)
        var clock: DirectUsbSession.Clock? = null
        val caps = UsbCapabilities.discover(desc, if (desc.uacVersion == 2 && ac != null) DirectUsbSession.Clock(c, ac).also { clock = it } else null)
        clock?.answered?.takeIf { it.isNotEmpty() }?.let { prefs.setClockRanges(DacProfile.fingerprint(raw), it) }
        if (claimed) c.releaseInterface(acIf)
        return Triple(raw, desc, caps)
    }

    /**
     * Turning Direct USB on: asks for permission and reads the DAC's clock rates once (briefly
     * taking the AudioControl interface), so playback can be planned without touching the DAC.
     * Returns null when ready, else why not.
     */
    suspend fun prepare(): String? {
        val dev = audioDevice() ?: return "Plug in the USB DAC first."
        if (!ensurePermission(dev)) return "USB permission was not granted."
        val c = um.openDevice(dev) ?: return "Android could not open ${dev.productName}."
        return try {
            val (_, desc, caps) = describe(c, true, dev)
            when {
                desc.uacVersion == null -> "${dev.productName} is not a USB audio device."
                caps.none { it.unsupported == null } -> "No usable streaming setting: " + caps.joinToString { "${it.label}: ${it.unsupported}" }
                else -> null
            }
        } finally { c.close() }
    }

    /** Sound → Copy USB DAC report. Briefly claims the AudioControl interface on UAC2 DACs to read the clock. */
    suspend fun report(redact: Boolean): String {
        val dev = audioDevice() ?: return "No USB audio device is connected."
        if (!ensurePermission(dev)) return "USB permission was not granted for ${dev.productName}."
        val c = um.openDevice(dev) ?: return "Android could not open ${dev.productName}."
        return try {
            val (raw, desc, caps) = describe(c, true, dev)
            UsbDacReport.build(identity(dev), raw, desc, caps, android, null, DacProfile.match(DacProfile.BUILT_IN, dev.vendorId, dev.productId, raw), redact)
        } finally { c.close() }
    }

    /**
     * Sound → Test direct USB: the eight-stage P0 probe. Plays ~16 ms of silence. Stops at the first
     * failing stage, always cleans up, and returns the full report with the probe result.
     */
    suspend fun probe(redact: Boolean = false): String {
        val st = mutableListOf<ProbeStage>()
        fun t0() = System.nanoTime()
        fun us(t: Long) = (System.nanoTime() - t) / 1000
        if (!UsbNative.loaded) return "The native direct-USB library is missing from this build."
        val dev = audioDevice() ?: return "No USB audio device is connected."
        var t = t0()
        if (!ensurePermission(dev)) return "USB permission was not granted for ${dev.productName}."
        val c = um.openDevice(dev)
        st += ProbeStage("open", c != null, if (c != null) "fd ${c.fileDescriptor}" else "openDevice returned null", micros = us(t))
        if (c == null) return finish(dev, null, st, redact)
        val claimed = mutableListOf<android.hardware.usb.UsbInterface>()
        var altSet: Pair<Int, Int>? = null
        var raw = ByteArray(0); var desc: UsbAudioDescription? = null; var caps = emptyList<UsbAudioCapability>()
        try {
            // Claim AudioControl first (the clock needs it), then the streaming interface.
            val d0 = UsbAudioDescriptors.parse(c.rawDescriptors ?: ByteArray(0))
            val ifaces = (0 until dev.interfaceCount).map { dev.getInterface(it) }
            t = t0()
            val acIf = ifaces.firstOrNull { it.id == d0.controlInterface && it.alternateSetting == 0 }
            val acOk = acIf != null && c.claimInterface(acIf, true)
            if (acOk) claimed += acIf!!
            st += ProbeStage("claim control", acOk, if (acOk) "interface ${acIf!!.id} claimed (Android's driver detached)" else "claimInterface(${d0.controlInterface}) failed: another app or the kernel holds it", micros = us(t))
            if (!acOk) return finish(dev, Triple(c.rawDescriptors ?: ByteArray(0), d0, emptyList()), st, redact)
            raw = c.rawDescriptors ?: ByteArray(0)
            desc = d0
            val clock = if (d0.uacVersion == 2) DirectUsbSession.Clock(c, d0.controlInterface!!) else null
            caps = UsbCapabilities.discover(d0, clock)
            clock?.answered?.takeIf { it.isNotEmpty() }?.let { prefs.setClockRanges(DacProfile.fingerprint(raw), it) }
            val pick = listOf(48000 to 16, 44100 to 16, 48000 to 24, 44100 to 24).firstNotNullOfOrNull { (r, b) -> UsbFormatChooser.choose(caps, r, b, 2).capability?.let { it to r } }
                ?: caps.firstOrNull { it.unsupported == null }?.let { it to it.rates.first().first }
            if (pick == null) { st += ProbeStage("alt setting", false, "no usable streaming setting: " + caps.joinToString { "${it.label}: ${it.unsupported}" }); return finish(dev, Triple(raw, d0, caps), st, redact) }
            val (cap, rate) = pick
            t = t0()
            val asIf = ifaces.firstOrNull { it.id == cap.interfaceNumber && it.alternateSetting == 0 } ?: ifaces.firstOrNull { it.id == cap.interfaceNumber }
            val asOk = asIf != null && c.claimInterface(asIf, true)
            if (asOk) claimed += asIf!!
            st += ProbeStage("claim streaming", asOk, if (asOk) "interface ${cap.interfaceNumber} claimed" else "claimInterface(${cap.interfaceNumber}) failed", micros = us(t))
            if (!asOk) return finish(dev, Triple(raw, d0, caps), st, redact)
            t = t0()
            val si = UsbNative.setInterface(c.fileDescriptor, cap.interfaceNumber, cap.alternate)
            if (si == 0) altSet = cap.interfaceNumber to cap.alternate
            st += ProbeStage("alt setting", si == 0, "USBDEVFS_SETINTERFACE ${cap.interfaceNumber}/${cap.alternate} (${cap.label}, ${cap.syncType.name.lowercase()})" + if (si != 0) " failed" else "", errno = if (si < 0) -si else null, micros = us(t))
            if (si != 0) return finish(dev, Triple(raw, d0, caps), st, redact)
            // Clock: set the rate and read it back from the DAC.
            t = t0()
            val readback = setRate(c, d0, cap, rate)
            st += ProbeStage("clock", readback == rate, "set $rate Hz" + (cap.clockSourceId?.let { " on clock $it via ${cap.clockPath}" } ?: " on endpoint 0x%02x".format(cap.endpointAddress)) +
                ", DAC reads back ${readback ?: "nothing"}" + (if (d0.clockSources.size > 1) " (${d0.clockSources.size} clock domains)" else ""), micros = us(t))
            if (readback != rate) return finish(dev, Triple(raw, d0, caps), st, redact)
            // Native stages: submit, complete, feedback, discard.
            val lines = UsbNative.probeStream(c.fileDescriptor, cap.interfaceNumber, cap.alternate, cap.endpointAddress, cap.endpointMaxBytes, cap.endpointInterval,
                cap.feedbackEndpoint ?: 0, cap.feedbackMaxBytes ?: 0, cap.feedbackInterval ?: 0, cap.frameBytes, rate)
            lines.lines().filter { it.isNotBlank() }.forEach { l ->
                val p = l.split('|', limit = 5)
                if (p.size == 5) st += ProbeStage(p[0], p[1] == "1", p[4], p[2].toIntOrNull()?.takeIf { it != 0 }, p[3].toLongOrNull())
            }
            // The streaming engine itself: create, play ~150 ms of silence, read its counters, destroy.
            if (st.all { it.ok }) {
                t = t0()
                val kind = when (cap.feedbackKind) { com.fidelis.audio.api.FeedbackKind.EXPLICIT -> 1; com.fidelis.audio.api.FeedbackKind.IMPLICIT -> 2; else -> 0 }
                val hs = UsbNative.speed(c.fileDescriptor) >= 3
                val h = UsbNative.streamCreate(c.fileDescriptor, cap.endpointAddress, cap.endpointMaxBytes, cap.endpointInterval, hs, cap.frameBytes, rate, 200,
                    kind, cap.feedbackEndpoint ?: 0, cap.feedbackMaxBytes ?: 0, cap.feedbackInterval ?: 1, cap.feedbackFrameBytes ?: 0, false, false, cap.channels)
                if (UsbNative.isError(h)) st += ProbeStage("stream engine", false, "streamCreate failed", errno = (-h).toInt(), micros = us(t))
                else {
                    val silence = ByteArray(cap.frameBytes * rate / 10)
                    UsbNative.streamWrite(h, silence, 0, silence.size, 50)
                    UsbNative.streamPlay(h)
                    Thread.sleep(150)
                    val v = LongArray(UsbNative.STATS); UsbNative.streamStats(h, v)
                    val s = com.fidelis.audio.api.UsbStreamStats.of(v)
                    UsbNative.streamDestroy(h)
                    val ok = s.urbsCompleted > 5 && s.urbErrors == 0L && s.packetErrors == 0L && s.alive
                    st += ProbeStage("stream engine", ok, "${s.stateName}: ${s.urbsCompleted} URBs completed, ${s.completedFrames} frames, " +
                        "${s.urbErrors} URB errors, ${s.packetErrors} packet errors, priority ${s.priorityName}, ${s.feedbackName}",
                        errno = s.lastErrno.takeIf { it != 0 }, micros = us(t))
                }
            }
        } catch (e: Exception) {
            st += ProbeStage("error", false, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            // Cleanup always runs: zero-bandwidth alt, release (Android reattaches its driver), close.
            val t1 = t0()
            val back = altSet?.let { (i, _) -> UsbNative.setInterface(c.fileDescriptor, i, 0) } ?: 0
            val released = claimed.all { c.releaseInterface(it) }
            c.close()
            st += ProbeStage("cleanup", back == 0 && released, "alt 0 ${if (back == 0) "set" else "failed"}, ${claimed.size} interface(s) ${if (released) "released" else "NOT all released"}, connection closed",
                errno = if (back < 0) -back else null, micros = us(t1))
        }
        return finish(dev, desc?.let { Triple(raw, it, caps) }, st, redact)
    }

    /** UAC2: SET_CUR on the clock source, GET_CUR back. UAC1: SET_CUR/GET_CUR on the endpoint. */
    private fun setRate(c: UsbDeviceConnection, d: UsbAudioDescription, cap: UsbAudioCapability, rate: Int): Int? {
        return if (cap.uacVersion == 2) {
            val clock = cap.clockSourceId ?: return null
            val idx = (clock shl 8) or (d.controlInterface ?: 0)
            val out = byteArrayOf(rate.toByte(), (rate shr 8).toByte(), (rate shr 16).toByte(), (rate shr 24).toByte())
            c.controlTransfer(0x21, 0x01, 0x0100, idx, out, 4, 1000)
            val back = ByteArray(4)
            if (c.controlTransfer(0xA1, 0x01, 0x0100, idx, back, 4, 1000) == 4) UsbAudioDescriptors.le32(back, 0) else null
        } else {
            val out = byteArrayOf(rate.toByte(), (rate shr 8).toByte(), (rate shr 16).toByte())
            c.controlTransfer(0x22, 0x01, 0x0100, cap.endpointAddress, out, 3, 1000)
            val back = ByteArray(3)
            if (c.controlTransfer(0xA2, 0x81, 0x0100, cap.endpointAddress, back, 3, 1000) == 3)
                (back[0].toInt() and 0xFF) or ((back[1].toInt() and 0xFF) shl 8) or ((back[2].toInt() and 0xFF) shl 16)
            else null
        }
    }

    private fun finish(dev: UsbDevice, parsed: Triple<ByteArray, UsbAudioDescription, List<UsbAudioCapability>>?, st: List<ProbeStage>, redact: Boolean): String {
        val (raw, desc, caps) = parsed ?: Triple(ByteArray(0), UsbAudioDescriptors.parse(ByteArray(0)), emptyList())
        return UsbDacReport.build(identity(dev), raw, desc, caps, android, UsbProbeResult(st), DacProfile.match(DacProfile.BUILT_IN, dev.vendorId, dev.productId, raw), redact)
    }
}
