package com.fidelis.player.audio.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.fidelis.audio.api.DacProfile
import com.fidelis.audio.api.UsbAudioCapability
import com.fidelis.audio.api.UsbAudioDescription
import com.fidelis.audio.api.UsbAudioDescriptors
import com.fidelis.audio.api.UsbCapabilities
import com.fidelis.audio.api.UsbClockQuery
import com.fidelis.audio.api.UsbControl
import com.fidelis.audio.api.UsbStreamStats
import com.fidelis.audio.api.UsbVolume

/**
 * Fidelis holding the DAC: a claimed connection, a configured alt setting and clock, a verified
 * hardware volume and (when configured) a native stream. Created on acquire, closed on release;
 * a reconnect is always a fresh session. Not thread-safe except where marked @Synchronized.
 */
class DirectUsbSession private constructor(
    val device: UsbDevice,
    private val conn: UsbDeviceConnection,
    val raw: ByteArray,
    val desc: UsbAudioDescription,
    val caps: List<UsbAudioCapability>,
    private val claimed: List<UsbInterface>,
    /** The DAC's hardware volume, or null: then [softwareVolume] attenuates the samples instead. */
    val volume: UsbVolume?,
    val volumeDb: Double,
    /** Why software volume is used (null = hardware volume). */
    val softwareVolumeReason: String?,
    private val quirk1616: Boolean,
    val highSpeed: Boolean,
    val fingerprint: String,
) {
    var handle = 0L; private set
    var capability: UsbAudioCapability? = null; private set
    var rate = 0; private set
    var rateReadback: Int? = null; private set
    var dop = false; private set
    var currentDb = volumeDb; private set
    val softwareVolume get() = volume == null
    val floorDb get() = volume?.floorDb ?: -80.0
    val ceilingDb get() = volume?.ceilingDb ?: 0.0
    /** How long the last alt-setting/rate change took (the audible gap between tracks of different rates). */
    var lastConfigureMs = 0L; private set

    /** Selects the alt setting and rate, reads the rate back, and starts a stream sending silence. */
    @Synchronized fun configure(cap: UsbAudioCapability, rate: Int, bufferMs: Int, dop: Boolean = false): String? {
        val t0 = android.os.SystemClock.elapsedRealtime()
        stopStream()
        val fd = conn.fileDescriptor
        // Rate changes are made with the interface idle (alt 0), then the alt setting is selected.
        UsbNative.setInterface(fd, cap.interfaceNumber, 0)
        if (!setRate(cap, rate)) return "the DAC did not accept $rate Hz"
        val si = UsbNative.setInterface(fd, cap.interfaceNumber, cap.alternate)
        if (si != 0) return "USBDEVFS_SETINTERFACE ${cap.interfaceNumber}/${cap.alternate} failed (errno ${-si})"
        rateReadback = getRate(cap)
        if (rateReadback != rate) return "the DAC reads back ${rateReadback ?: "nothing"} Hz after setting $rate Hz"
        // Implicit feedback: the capture interface runs alongside, at the same rate.
        if (cap.feedbackKind == com.fidelis.audio.api.FeedbackKind.IMPLICIT) {
            val fi = cap.feedbackInterface ?: return "implicit feedback interface unknown"
            val r = UsbNative.setInterface(fd, fi, cap.feedbackAlternate ?: 1)
            if (r != 0) return "could not start the implicit-feedback interface $fi (errno ${-r})"
        }
        val kind = when (cap.feedbackKind) { com.fidelis.audio.api.FeedbackKind.EXPLICIT -> 1; com.fidelis.audio.api.FeedbackKind.IMPLICIT -> 2; else -> 0 }
        val h = UsbNative.streamCreate(fd, cap.endpointAddress, cap.endpointMaxBytes, cap.endpointInterval, highSpeed, cap.frameBytes, rate, bufferMs,
            kind, cap.feedbackEndpoint ?: 0, cap.feedbackMaxBytes ?: 0, cap.feedbackInterval ?: 1, cap.feedbackFrameBytes ?: 0, quirk1616, dop, cap.channels)
        if (UsbNative.isError(h)) return "could not start the stream (errno ${-h})"
        handle = h; capability = cap; this.rate = rate; this.dop = dop
        lastConfigureMs = android.os.SystemClock.elapsedRealtime() - t0
        return null
    }

    @Synchronized fun stats(): UsbStreamStats? {
        val h = handle
        if (h == 0L) return null
        val v = LongArray(UsbNative.STATS)
        UsbNative.streamStats(h, v)
        return UsbStreamStats.of(v)
    }

    /** Hardware: set and verified by read-back. Software: the level the sink applies. */
    @Synchronized fun setVolume(db: Double): Double? {
        val v = volume ?: return db.coerceIn(-80.0, 0.0).let { Math.round(it).toDouble() }.also { currentDb = it }
        return v.set(db)?.also { currentDb = it }
    }

    @Synchronized private fun stopStream() {
        if (handle != 0L) { UsbNative.streamDestroy(handle); handle = 0 }
        capability?.takeIf { it.feedbackKind == com.fidelis.audio.api.FeedbackKind.IMPLICIT }?.feedbackInterface?.let { UsbNative.setInterface(conn.fileDescriptor, it, 0) }
        capability = null
    }

    /** Stops the stream and starts it again on the same settings (after a stream failure). */
    @Synchronized fun restart(bufferMs: Int): String? {
        val cap = capability ?: return "not configured"
        val r = rate
        val d = dop
        stopStream()
        return configure(cap, r, bufferMs, d)
    }

    /** Hands the DAC back to Android: stream stopped, alt 0, original volume, interfaces released. */
    @Synchronized fun release(deviceGone: Boolean = false, reset: Boolean = false) {
        val cap = capability
        stopStream()
        if (!deviceGone) {
            cap?.let { UsbNative.setInterface(conn.fileDescriptor, it.interfaceNumber, 0) }
            runCatching { volume?.restore() }
            claimed.forEach { runCatching { conn.releaseInterface(it) } }
            // Another app or a call needs the DAC now: re-enumerate it (like a replug) so Android's
            // audio stack picks it up again and routes their audio to it straight away.
            if (reset) runCatching { UsbNative.resetDevice(conn.fileDescriptor) }
        }
        conn.close()
    }

    private fun clockIndex(cap: UsbAudioCapability) = ((cap.clockSourceId ?: 0) shl 8) or (desc.controlInterface ?: 0)

    private fun setRate(cap: UsbAudioCapability, rate: Int): Boolean = if (cap.uacVersion == 2) {
        val b = byteArrayOf(rate.toByte(), (rate shr 8).toByte(), (rate shr 16).toByte(), (rate shr 24).toByte())
        conn.controlTransfer(0x21, 0x01, 0x0100, clockIndex(cap), b, 4, 1000) == 4
    } else {
        val b = byteArrayOf(rate.toByte(), (rate shr 8).toByte(), (rate shr 16).toByte())
        conn.controlTransfer(0x22, 0x01, 0x0100, cap.endpointAddress, b, 3, 1000) == 3
    }

    private fun getRate(cap: UsbAudioCapability): Int? = if (cap.uacVersion == 2) {
        val b = ByteArray(4)
        if (conn.controlTransfer(0xA1, 0x01, 0x0100, clockIndex(cap), b, 4, 1000) == 4) UsbAudioDescriptors.le32(b, 0) else null
    } else {
        val b = ByteArray(3)
        if (conn.controlTransfer(0xA2, 0x81, 0x0100, cap.endpointAddress, b, 3, 1000) == 3)
            (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or ((b[2].toInt() and 0xFF) shl 16) else null
    }

    /** UAC2 clock queries on a claimed AudioControl interface; answers are cached by the caller. */
    class Clock(private val c: UsbDeviceConnection, private val ac: Int) : UsbClockQuery {
        val answered = mutableMapOf<Int, List<IntRange>>()
        private fun get(entity: Int, selector: Int, len: Int, request: Int = 0x01): ByteArray? {
            val buf = ByteArray(len)
            val n = c.controlTransfer(0xA1, request, selector shl 8, (entity shl 8) or ac, buf, len, 1000)
            return if (n >= 1) buf.copyOf(n) else null
        }
        override fun selectorInput(selectorId: Int) = get(selectorId, 0x01, 1)?.get(0)?.toInt()?.and(0xFF)
        override fun valid(clockId: Int) = get(clockId, 0x02, 1)?.let { it[0].toInt() != 0 }
        override fun ranges(clockId: Int): List<IntRange>? {
            val head = get(clockId, 0x01, 2, request = 0x02) ?: return null
            val n = (head[0].toInt() and 0xFF) or ((head[1].toInt() and 0xFF) shl 8)
            val full = get(clockId, 0x01, 2 + 12 * n, request = 0x02) ?: return null
            return UsbAudioDescriptors.parseFrequencyRanges(full, full.size).also { answered[clockId] = it }
        }
    }

    companion object {
        /**
         * Opens and claims the DAC, discovers capabilities (caching the clock rates), finds the
         * hardware volume and sets the starting level, verified by read-back. Every failure
         * releases what was taken and returns the reason.
         */
        /**
         * [rememberedDb]: the user's level for this DAC while it stays attached (null = the
         * start level). Either way the DAC is only ever lowered before the first audio.
         */
        fun acquire(um: UsbManager, dev: UsbDevice, prefs: DirectUsbPrefs, rememberedDb: Double? = null): Result<DirectUsbSession> {
            if (!um.hasPermission(dev)) return Result.failure(IllegalStateException("no USB permission for ${dev.productName}"))
            val conn = um.openDevice(dev) ?: return Result.failure(IllegalStateException("Android could not open ${dev.productName}"))
            val claimed = mutableListOf<UsbInterface>()
            fun fail(why: String): Result<DirectUsbSession> {
                claimed.forEach { runCatching { conn.releaseInterface(it) } }
                conn.close()
                return Result.failure(IllegalStateException(why))
            }
            val raw = conn.rawDescriptors ?: return fail("no descriptors")
            val desc = UsbAudioDescriptors.parse(raw)
            val ac = desc.controlInterface ?: return fail("not a USB audio device")
            val ifaces = (0 until dev.interfaceCount).map { dev.getInterface(it) }
            val acIf = ifaces.firstOrNull { it.id == ac && it.alternateSetting == 0 } ?: return fail("no AudioControl interface")
            if (!conn.claimInterface(acIf, true)) return fail("could not claim the AudioControl interface (another app or the system holds the DAC)")
            claimed += acIf
            val fp = DacProfile.fingerprint(raw)
            val clock = Clock(conn, ac)
            val caps = UsbCapabilities.discover(desc, if (desc.uacVersion == 2) clock else null)
            if (clock.answered.isNotEmpty()) prefs.setClockRanges(fp, clock.answered)
            // Claim every streaming interface that carries an OUT capability (and implicit-feedback capture interfaces).
            for (n in (caps.map { it.interfaceNumber } + caps.mapNotNull { it.feedbackInterface }).distinct()) {
                val i = ifaces.firstOrNull { it.id == n && it.alternateSetting == 0 } ?: ifaces.firstOrNull { it.id == n } ?: continue
                if (!conn.claimInterface(i, true)) return fail("could not claim streaming interface $n")
                claimed += i
            }
            val ctl = UsbControl { rt, req, v, idx, buf, len -> conn.controlTransfer(rt, req, v, idx, buf, len, 1000) }
            val streaming = desc.terminals.firstOrNull { it.input && it.isUsbStreaming }?.id
            val start = rememberedDb ?: prefs.initialDb.toDouble()
            // Hardware volume when the DAC has one that reads back; otherwise software volume
            // (dithered digital attenuation) so the DAC never starts at full level.
            var vol = UsbVolume.discover(ctl, desc, streaming)
            var swReason: String? = if (vol == null) "the DAC has no volume control Fidelis can use" else null
            var level = start.coerceIn(-80.0, 0.0)
            vol?.let { v ->
                v.saveOriginal()
                val got = v.lowerTo(start)
                if (got == null) { v.restore(); vol = null; swReason = "the DAC's volume did not read back after setting %.0f dB".format(java.util.Locale.ROOT, start) }
                else level = got
            }
            val speed = UsbNative.speed(conn.fileDescriptor)
            if (speed < 0) { vol?.restore(); return fail("could not read the USB bus speed (errno ${-speed})") }
            val quirk = DacProfile.match(DacProfile.BUILT_IN, dev.vendorId, dev.productId, raw)?.feedback1616AtFullSpeed == true
            return Result.success(DirectUsbSession(dev, conn, raw, desc, caps, claimed, vol, level, swReason, quirk, speed >= 3, fp))
        }

        fun isAudio(d: UsbDevice) = (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
    }
}
