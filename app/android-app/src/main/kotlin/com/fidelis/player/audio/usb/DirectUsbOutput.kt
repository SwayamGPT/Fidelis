package com.fidelis.player.audio.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.fidelis.audio.api.AudioOutputStatus
import com.fidelis.audio.api.DacProfile
import com.fidelis.audio.api.DirectUsbAssessor
import com.fidelis.audio.api.DirectUsbSetup
import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.SoftwareVolume
import com.fidelis.audio.api.UsbAudioCapability
import com.fidelis.audio.api.UsbAudioDescriptors
import com.fidelis.audio.api.UsbCapabilities
import com.fidelis.audio.api.UsbChoice
import com.fidelis.audio.api.UsbClockQuery
import com.fidelis.audio.api.UsbDacIdentity
import com.fidelis.audio.api.UsbDacReport
import com.fidelis.audio.api.UsbFormatChooser
import com.fidelis.audio.api.UsbStreamStats
import com.fidelis.audio.api.VerificationLevel
import com.fidelis.player.audio.AndroidAudioOutput
import com.fidelis.playback.OutputNegotiator
import com.fidelis.playback.PcmSink
import java.util.Locale
import com.fidelis.audio.api.pipeline.EvidenceState as E
import com.fidelis.audio.api.pipeline.VerificationScope as S

/**
 * The output the playback engine sees: Android's output (bit-perfect mixer or shared mixer), or,
 * when Direct USB is switched on and the DAC offers the source format exactly, Fidelis driving
 * the DAC itself. All USB logic stays behind [PcmSink] and [OutputNegotiator].
 *
 * Threading: every session operation (claim, configure, write, restart, release) runs on the
 * engine thread. Other threads only read stats, change the volume, or raise flags
 * ([deviceDetached], [healthCheck]) that the engine thread acts on.
 *
 * The DAC is claimed only on play() and handed back on close() (the service reopens the engine
 * after a long pause, on Bluetooth, and when switched off) or when a track needs the mixer.
 * Android's own volume does not apply while it is held: the DAC's hardware volume is set and
 * read back before any audio, or, without one, a dithered software volume attenuates.
 */
class DirectUsbOutput(
    private val ctx: Context,
    val android: AndroidAudioOutput,
    val prefs: DirectUsbPrefs,
    private val dspActive: () -> Boolean,
    /** Called (any thread) when the DAC is taken or handed back, or the volume changes. */
    private val onChange: () -> Unit,
    /** Called (engine thread) after falling back to the mixer: the service reopens playback once Android has the DAC again. */
    private val onFellBack: () -> Unit = {},
) : PcmSink, OutputNegotiator, com.fidelis.playback.pipeline.TransportTap {
    private val digest = com.fidelis.playback.pipeline.SubmittedDigest()
    /** The stream restarted or fell back in this segment: the byte record no longer covers it. */
    @Volatile private var digestBroken = false
    /** DACs (by descriptor fingerprint) where direct USB failed: not retried until re-enabled or re-plugged. */
    private val failed = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun clearFailures() { failed.clear(); lastFailure = null }
    private val um = ctx.getSystemService(UsbManager::class.java)

    private class Target(val cap: UsbAudioCapability, val choice: UsbChoice, val format: FormatSpec, val device: UsbDevice)

    @Volatile private var session: DirectUsbSession? = null
    private var lastPlan: OutputPlan? = null
    private var planned: Target? = null
    private var activePlan: OutputPlan? = null
    private var target: Target? = null
    @Volatile private var direct = false
    @Volatile var lastFailure: String? = null; private set
    @Volatile var lastNote: String? = null; private set
    @Volatile private var setup: DirectUsbSetup? = null
    @Volatile private var transitionAt = 0L
    /** Frames already played (or dropped) by an earlier stream/backend since the last open or flush. */
    private var base = 0L
    private val fingerprints = mutableMapOf<String, String>()
    @Volatile private var gone = false
    /** The next release hands the DAC to another app or a call: reset it so Android takes it over at once. */
    @Volatile var resetOnRelease = false
    @Volatile private var unhealthy: String? = null
    private var restarts = 0

    // Transform: mono duplication and software volume, into a scratch buffer.
    private var soft: SoftwareVolume? = null
    private var dupBytes = 0          // >0: mono samples of this many bytes are sent twice
    private var scratch = ByteArray(0)
    private var scratch2 = ByteArray(0)

    val holding get() = session != null

    /** The DAC Direct USB would use but has no permission for yet (null = nothing to ask). */
    fun needsPermission(): UsbDevice? {
        if (!prefs.enabled || dspActive() || holding) return null
        val dev = audioDevice() ?: return null
        return dev.takeIf { !um.hasPermission(it) }
    }
    val heldSession get() = session
    fun ownsAudioDeviceEvents() = holding || SystemClock.elapsedRealtime() - transitionAt < 5000

    // ---- planning (no side effects: the engine also asks to predict the next track) -----------
    private fun audioDevice(): UsbDevice? = um.deviceList.values.firstOrNull { DirectUsbSession.isAudio(it) }
    /** What "Certify this device" needs about the attached DAC: identity and descriptor capabilities. */
    data class CertInfo(val vid: Int, val pid: Int, val product: String?, val manufacturer: String?, val fingerprint: String?, val caps: List<UsbAudioCapability>)
    fun certInfo(): CertInfo? = audioDevice()?.let { d -> CertInfo(d.vendorId, d.productId, d.productName, d.manufacturerName, fingerprint(d), capabilities(d).orEmpty()) }

    /** The product name of an attached USB audio device, if any (for the "turn on Direct USB" hint). */
    fun attachedDacName(): String? = audioDevice()?.let { it.productName ?: "USB DAC" }

    private fun fingerprint(dev: UsbDevice): String? = fingerprints[dev.deviceName] ?: run {
        val c = um.openDevice(dev) ?: return null
        try { c.rawDescriptors?.let { DacProfile.fingerprint(it) } } finally { c.close() }
    }?.also { fingerprints[dev.deviceName] = it }

    private fun capabilities(dev: UsbDevice): List<UsbAudioCapability>? {
        session?.takeIf { it.device.deviceName == dev.deviceName }?.let { return it.caps }
        val fp = fingerprint(dev) ?: return null
        val ranges = prefs.clockRanges(fp) ?: return null
        val c = um.openDevice(dev) ?: return null
        val raw = try { c.rawDescriptors } finally { c.close() } ?: return null
        return UsbCapabilities.discover(UsbAudioDescriptors.parse(raw), object : UsbClockQuery { override fun ranges(clockId: Int) = ranges[clockId] })
    }

    private fun decide(source: FormatSpec): Pair<Target?, String> {
        if (!prefs.enabled) return null to "Direct USB is off"
        if (dspActive()) return null to "DSP is on"
        android.bluetoothOutput()?.let { return null to "a Bluetooth output (${it.productName}) is connected" }
        val dev = audioDevice() ?: return null to "no USB audio device"
        if (!um.hasPermission(dev)) return null to "no USB permission (turn Direct USB off and on in Sound)"
        fingerprint(dev)?.let { fp -> failed[fp]?.let { return null to "it failed on this DAC ($it); turn Direct USB off and on to retry" } }
        val caps = capabilities(dev) ?: return null to "this DAC's rates are not known yet (open Sound and turn Direct USB on)"
        var c = UsbFormatChooser.choose(caps, source.sampleRate, source.sourceBits, source.channels)
        var outRate = source.sampleRate
        var outBits = source.sourceBits
        if (c.capability == null && !source.dop) {
            // The DAC lacks the source rate: resample to the rate policy's choice (same family, least conversion),
            // rendered as 24-bit with dither. Reported as processed ("resampled A → B Hz").
            val usable = caps.filter { it.unsupported == null && (it.channels == source.channels || (source.channels == 1 && it.channels == 2)) }
            val target = com.fidelis.dsp.RatePolicy.choose(source.sampleRate) { r -> usable.any { it.supports(r) } }
            if (target != null && target != source.sampleRate) {
                val bits = if (usable.any { it.supports(target) && it.bitResolution >= 24 }) 24 else 16
                val rc = UsbFormatChooser.choose(caps, target, bits, source.channels)
                if (rc.capability != null) { c = rc; outRate = target; outBits = bits }
            }
        }
        val cap = c.capability ?: return null to (c.explanation.lastOrNull() ?: "no matching setting")
        val enc = cap.encoding ?: return null to "unsupported subslot"
        // DoP must arrive bit-exactly: never with software volume (it would become loud noise), never duplicated,
        // and only to a DAC the user (or a certified profile) says decodes DoP: descriptors never announce it.
        if (source.dop) {
            val fp = fingerprint(dev)
            val profileDop = DacProfile.match(DacProfile.BUILT_IN, dev.vendorId, dev.productId, rawOf(dev) ?: ByteArray(0))?.dop == true
            if (fp == null || !(prefs.dopEnabled(fp) || profileDop)) return null to "DoP is not enabled for this DAC (Sound → \"This DAC decodes DoP\")"
            if (c.duplicateMono || !hasHardwareVolume(dev)) return null to "DoP needs a DAC with its own volume control"
        }
        // The engine packs the source's channels; a duplicated mono stream is widened here.
        val why = if (outRate != source.sampleRate) "the DAC does not offer ${source.sampleRate} Hz: resampled to $outRate Hz (processed)" else c.explanation.last()
        return Target(cap, c, FormatSpec(outRate, enc, source.channels, outBits, source.dop), dev) to why
    }

    private fun rawOf(dev: UsbDevice): ByteArray? {
        session?.takeIf { it.device.deviceName == dev.deviceName }?.let { return it.raw }
        val c = um.openDevice(dev) ?: return null
        return try { c.rawDescriptors } finally { c.close() }
    }

    /** The current DAC's descriptor fingerprint (for per-DAC settings), or null. */
    fun currentFingerprint(): String? = audioDevice()?.let { fingerprint(it) }

    private fun hasHardwareVolume(dev: UsbDevice): Boolean {
        session?.takeIf { it.device.deviceName == dev.deviceName }?.let { return !it.softwareVolume }
        val c = um.openDevice(dev) ?: return false
        val raw = try { c.rawDescriptors } finally { c.close() } ?: return false
        val d = UsbAudioDescriptors.parse(raw)
        return d.featureUnitFor(d.terminals.firstOrNull { it.input && it.isUsbStreaming }?.id)?.hasWritableVolume == true
    }

    override fun plan(source: FormatSpec): OutputPlan {
        // Order: Android's bit-perfect mixer (when offered) → direct USB → AAudio exclusive → shared mixer.
        val androidPlan = if (!holding) android.plan(source) else null
        if (androidPlan != null && (androidPlan.mode == OutputMode.BIT_PERFECT || androidPlan.mode == OutputMode.BIT_PERFECT_PADDED)) {
            lastPlan = androidPlan; planned = null; return androidPlan
        }
        val (t, why) = runCatching { decide(source) }.getOrElse { null to "error: ${it.message}" }
        val p = if (t != null) {
            OutputPlan(OutputMode.DIRECT_USB, source, t.format, MixerSelection.None("direct USB"),
                "Direct USB (experimental): Fidelis drives the DAC itself, bypassing Android's mixer; $why")
        } else if (holding) {
            OutputPlan(OutputMode.SHARED, source, source, MixerSelection.None("direct USB not used"),
                "Direct USB not used ($why): Android's mixer is used")
        } else {
            val a = androidPlan ?: android.plan(source)
            if (prefs.enabled && why != "Direct USB is off") a.copy(reason = a.reason + " · Direct USB not used: $why") else a
        }
        lastPlan = p
        planned = t
        return p
    }

    // ---- PcmSink ---------------------------------------------------------------------------
    override fun open(format: FormatSpec) {
        val p = lastPlan
        val t = planned
        activePlan = p
        target = t
        base = 0
        restarts = 0
        digest.reset(); digestBroken = false
        if (p?.mode == OutputMode.DIRECT_USB && t != null && t.format == format) {
            android.close()
            direct = true
            lastFailure = null
            session?.let { if (it.device.deviceName != t.device.deviceName) releaseSession(false) }
            session?.let { configure(it, t) }
        } else {
            if (holding) releaseSession(waitForAndroid = true)
            direct = false
            p?.let { android.plan(it.source) }
            android.open(format)
        }
    }

    private fun configure(s: DirectUsbSession, t: Target): Boolean {
        if (s.capability == t.cap && s.rate == t.format.sampleRate && s.handle != 0L) return true
        val err = s.configure(t.cap, t.format.sampleRate, prefs.bufferMs, t.format.dop)
        dupBytes = if (t.choice.duplicateMono) t.cap.subslotBytes else 0
        soft = if (s.softwareVolume && !t.format.dop) t.cap.encoding?.let { SoftwareVolume(t.format.sourceBits.coerceAtLeast(8), it) }?.also { it.gainDb = s.currentDb } else null
        setup = DirectUsbSetup(t.device.productName ?: "USB DAC", t.cap, t.choice, t.format.sampleRate, s.rateReadback,
            if (s.softwareVolume) null else s.currentDb,
            DacProfile.match(DacProfile.BUILT_IN, t.device.vendorId, t.device.productId, s.raw)?.confirmed == true,
            if (s.softwareVolume) s.currentDb else null)
        if (err != null) { fallBack("could not configure the DAC: $err"); return false }
        lastNote = "rate change took ${s.lastConfigureMs} ms"
        return true
    }

    private fun ensureDirect(): Boolean {
        val t = target ?: return false
        val s = session ?: run {
            transitionAt = SystemClock.elapsedRealtime()
            DirectUsbSession.acquire(um, t.device, prefs, remembered[t.device.deviceName]).fold({ it }, { fallBack(it.message ?: "could not take the DAC"); return false })
        }.also { session = it; onChange() }
        return configure(s, t)
    }

    /**
     * Direct USB failed: hand the DAC back and continue through Android's mixer, keeping the
     * position, but only once Android has the DAC again. Otherwise playback pauses: it never
     * moves to the phone speaker.
     */
    private fun fallBack(why: String) {
        Log.w(TAG, "Direct USB: $why")
        lastFailure = why
        digestBroken = true
        (session?.fingerprint ?: target?.device?.let { fingerprint(it) })?.let { failed[it] = why }
        base += carriedFrames()
        releaseSession(waitForAndroid = true)
        direct = false
        if (android.findUsbOutput() == null) {
            onFellBack()
            throw com.fidelis.playback.OutputUnavailableException("Direct USB failed ($why) and Android has not got the DAC back: paused instead of playing on the phone speaker")
        }
        activePlan?.let { android.plan(it.source) }
        activePlan?.trackFormat?.let { android.open(it); android.play() }
        onFellBack()
    }

    /** Frames the current stream accounted for: queued audio is treated as played (it is dropped). */
    private fun carriedFrames(): Long = session?.stats()?.queuedFrames ?: 0

    private fun releaseSession(waitForAndroid: Boolean, deviceGone: Boolean = false) {
        val s = session ?: return
        session = null
        transitionAt = SystemClock.elapsedRealtime()
        val reset = resetOnRelease; resetOnRelease = false
        runCatching { s.release(deviceGone, reset) }
        onChange()
        if (waitForAndroid && !deviceGone) {
            // Never open an AudioTrack before Android has the DAC back: it would play on the speaker.
            val until = SystemClock.elapsedRealtime() + 4000
            while (android.findUsbOutput() == null && SystemClock.elapsedRealtime() < until) Thread.sleep(50)
            Thread.sleep(150)
        }
    }

    private val h get() = session?.handle?.takeIf { it != 0L }

    /**
     * The stream stopped (failure, lost device, revoked permission) or a health check failed:
     * restart it once on the same settings, else hand the DAC to Android's mixer. The position is
     * carried over; only the audio queued in the failed stream (at most the buffer) is skipped.
     * Returns false when playback cannot continue at all (the DAC is gone).
     */
    private fun recover(why: String): Boolean {
        unhealthy = null
        val dev = target?.device
        val present = dev != null && um.deviceList.values.any { it.deviceName == dev.deviceName }
        if (gone || !present) {
            base += carriedFrames()
            releaseSession(waitForAndroid = false, deviceGone = true)
            gone = false
            throw com.fidelis.playback.OutputUnavailableException("The USB DAC was disconnected: paused")
        }
        val s = session
        if (s != null && restarts == 0 && um.hasPermission(dev!!)) {
            restarts++
            val carried = carriedFrames()
            val err = s.restart(prefs.bufferMs)
            if (err == null) {
                digestBroken = true
                base += carried
                lastNote = "stream restarted after: $why"
                h?.let { UsbNative.streamPlay(it) }
                return true
            }
        }
        fallBack(why)
        return true
    }

    override fun write(data: ByteArray, off: Int, len: Int): Int {
        if (!direct) return android.write(data, off, len)
        unhealthy?.let { recover(it); return if (direct) 0 else android.write(data, off, len) }
        val handle = h ?: run { if (!ensureDirect()) return android.write(data, off, len); h ?: return 0 }
        // Mono duplication and software volume go through scratch buffers.
        var src = data; var so = off; var sl = len; var factor = 1
        if (dupBytes > 0) {
            if (scratch2.size < len * 2) scratch2 = ByteArray(len * 2)
            var o = 0; var i = off
            while (i + dupBytes <= off + len) { System.arraycopy(data, i, scratch2, o, dupBytes); System.arraycopy(data, i, scratch2, o + dupBytes, dupBytes); o += 2 * dupBytes; i += dupBytes }
            src = scratch2; so = 0; sl = o; factor = 2
        }
        val sv = soft
        if (sv != null && !sv.unity) {
            if (scratch.size < sl) scratch = ByteArray(sl)
            sv.process(src, so, sl, scratch)
            src = scratch; so = 0
        }
        val n = UsbNative.streamWrite(handle, src, so, sl, 5)
        if (n < 0) { recover("stream stopped (errno ${-n})"); return 0 }
        digest.update(src, so, n)
        return n / factor
    }

    override fun play() {
        if (!direct) return android.play()
        if (h == null && !ensureDirect()) return
        h?.let { UsbNative.streamPlay(it) }
    }

    override fun pause() { if (direct) h?.let { UsbNative.streamPause(it) } else android.pause() }

    override fun flush() {
        base = 0
        digest.reset(); digestBroken = false
        if (!direct) return android.flush()
        h?.let { UsbNative.streamFlush(it) }
    }

    override fun endOfStream() { if (direct) h?.let { UsbNative.streamEndOfStream(it) } else android.endOfStream() }

    fun stats(): UsbStreamStats? = if (direct) session?.stats() else null

    override fun playedFrames(): Long = base + if (!direct) android.playedFrames() else (stats()?.playedFrames ?: 0)
    override fun pendingFrames(): Long {
        if (!direct) return android.pendingFrames()
        val s = stats() ?: return 0
        return (s.queuedFrames - s.playedFrames).coerceAtLeast(0)
    }

    override fun close() {
        android.close()
        releaseSession(waitForAndroid = false, deviceGone = gone)
        gone = false
        unhealthy = null
        direct = false
    }

    /** The DAC was unplugged (any thread): acted on by the engine thread. */
    fun deviceDetached() { fingerprints.clear(); failed.clear(); remembered.clear(); if (holding) gone = true }

    /** The user's DAC level per attached device (forgotten on detach); the DAC is only lowered towards it. */
    private val remembered = java.util.concurrent.ConcurrentHashMap<String, Double>()

    /**
     * Called periodically (any thread). Flags a held DAC whose USB permission was revoked, that
     * disappeared without a detach broadcast, or whose stream died (e.g. another app took it);
     * the engine thread then restarts or falls back on its next write.
     */
    fun healthCheck() {
        val s = session ?: return
        val dev = s.device
        val why = when {
            um.deviceList.values.none { it.deviceName == dev.deviceName } -> { gone = true; "the DAC disappeared" }
            !um.hasPermission(dev) -> "USB permission for the DAC was revoked"
            else -> s.stats()?.takeIf { !it.alive }?.let { "stream ${it.stateName} (errno ${it.lastErrno})" }
        }
        if (why != null) unhealthy = why
    }

    // ---- verification (TransportTap) ----------------------------------------------------------
    private fun transforming() = dupBytes > 0 || soft?.unity == false

    override fun grant(): com.fidelis.audio.api.pipeline.OutputGrant? {
        if (!direct) return android.grant()
        val s = session ?: return null
        val cap = s.capability ?: return null
        val d = s.device
        return com.fidelis.audio.api.pipeline.OutputGrant(
            backend = com.fidelis.audio.api.pipeline.OutputBackend.DIRECT_USB,
            device = d.productName ?: "USB DAC",
            route = "USB (Fidelis driver, ${if (s.highSpeed) "high" else "full"} speed)",
            sharing = "exclusive: interfaces claimed from Android",
            sampleRate = s.rateReadback ?: s.rate,
            layout = com.fidelis.audio.api.pipeline.PcmLayout(com.fidelis.audio.api.pipeline.SampleType.INT, cap.subslotBytes * 8, cap.bitResolution, cap.channels),
            identity = com.fidelis.audio.api.pipeline.DeviceIdentity.usb(d.vendorId, d.productId, null, s.raw),
            capabilities = mapOf(
                "rate read back from the DAC" to if (s.rateReadback == s.rate) E.VERIFIED else E.FAILED,
                "hardware volume" to if (s.softwareVolume) E.UNSUPPORTED else E.VERIFIED,
                "clock" to if (cap.feedbackKind == com.fidelis.audio.api.FeedbackKind.NONE) E.VERIFIED else E.SUPPORTED,
            ),
            notes = listOf(if (cap.feedbackKind == com.fidelis.audio.api.FeedbackKind.NONE) "The DAC follows the USB clock (${cap.syncType.name.lowercase()})." else "The DAC's clock is followed through ${cap.feedbackKind.name.lowercase()} feedback."),
        )
    }

    override fun submitted(): com.fidelis.playback.pipeline.TransportDigest? =
        if (!direct) android.submitted() else if (transforming() || digestBroken) null else digest.digest()

    override fun transformations(): List<com.fidelis.audio.api.pipeline.Transformation> {
        if (!direct) return android.transformations()
        val s = session
        return listOfNotNull(
            if (dupBytes > 0) com.fidelis.audio.api.pipeline.Transformation.ChannelMap("mono sent on both channels", lossless = true) else null,
            if (soft?.unity == false) com.fidelis.audio.api.pipeline.Transformation.Gain(s?.currentDb ?: 0.0, "software volume (TPDF dither)") else null,
        )
    }

    override fun transportChecks(): List<com.fidelis.audio.api.pipeline.Check> {
        if (!direct) return emptyList()
        val st = stats() ?: return emptyList()
        val s0 = session
        val state = when {
            !st.alive -> E.FAILED
            st.urbsCompleted == 0L -> E.UNKNOWN
            st.urbErrors == 0L && st.packetErrors == 0L -> E.VERIFIED
            else -> E.FAILED
        }
        val sub = when {
            st.crcMismatched > 0 -> com.fidelis.audio.api.pipeline.Check(S.HOST_SUBMISSION, E.FAILED,
                "${st.crcMismatched} of ${st.crcMatched + st.crcMismatched} checkpoints differ between the bytes handed to the driver and the bytes placed into URBs")
            st.crcMatched > 0 -> com.fidelis.audio.api.pipeline.Check(S.HOST_SUBMISSION, E.VERIFIED,
                "inside the driver: the bytes placed into URBs equal the bytes handed to it (${st.crcMatched} CRC32C checkpoints, every 64 KiB)" +
                    if (s0?.dop == true) "; DoP markers corrected: ${st.dopMarkerFixes} (marker byte only)" else "")
            else -> com.fidelis.audio.api.pipeline.Check(S.HOST_SUBMISSION, E.UNKNOWN, "inside the driver: no 64 KiB checkpoint reached yet")
        }
        return listOf(sub, com.fidelis.audio.api.pipeline.Check(S.TRANSFER_COMPLETION, state,
            "${st.urbsCompleted} URBs completed by the host controller, ${st.urbErrors} URB errors, ${st.packetErrors} packet errors (session)"))
    }

    override fun transportStats(): Map<String, String> {
        val st = stats() ?: return if (!direct) android.transportStats() else emptyMap()
        return linkedMapOf("underruns" to "${st.underruns}", "recoveries" to "${st.recoveries}", "buffer" to "${st.ringFrames}/${st.ringCapacityFrames} frames",
            "priority" to st.priorityName, "clock" to st.feedbackName)
    }

    // ---- status, volume, report --------------------------------------------------------------
    fun status(plan: OutputPlan): AudioOutputStatus? {
        if (plan.mode != OutputMode.DIRECT_USB) return null
        lastFailure?.let { why ->
            return AudioOutputStatus(OutputMode.SHARED, VerificationLevel.NONE, plan.source, plan.trackFormat, null,
                listOf("Direct USB failed: $why", "Playing through Android's mixer instead"), mixerNote = "direct USB failed")
        }
        val su = setup ?: return null
        val st = stats() ?: return null
        val s = session
        val now = if (s?.softwareVolume == true) su.copy(volumeDb = null, softwareVolumeDb = s.currentDb) else su.copy(volumeDb = s?.currentDb ?: su.volumeDb)
        return DirectUsbAssessor.assess(plan, now, st)
    }

    @Volatile private var duckedFrom: Double? = null

    /**
     * Lowers the DAC's own volume by [byDb] for a notification sound ([on]), or restores it. Only with
     * hardware volume (the samples stay untouched, still bit-perfect); false when that is not possible.
     * The saved volume is not changed.
     */
    fun duck(on: Boolean, byDb: Double = 12.0): Boolean {
        val s = session ?: return false
        if (s.softwareVolume) return false
        return if (on) {
            if (duckedFrom == null) { val now = s.currentDb ?: return false; duckedFrom = now; s.setVolume(now - byDb) ?: return false.also { duckedFrom = null } }
            true
        } else {
            duckedFrom?.let { s.setVolume(it) }; duckedFrom = null; true
        }
    }

    fun setVolumeDb(db: Double): Double? {
        val s = session ?: return null
        val v = s.setVolume(db) ?: return null
        soft?.gainDb = s.currentDb
        remembered[s.device.deviceName] = v
        onChange()
        return v
    }

    /** The USB DAC report with the live playback section, while Fidelis holds the DAC. */
    fun liveReport(redact: Boolean): String? {
        val s = session ?: return null
        val d = s.device
        val id = UsbDacIdentity(d.productName ?: "USB audio device", d.manufacturerName, d.vendorId, d.productId,
            runCatching { d.version.split('.').let { (a, b) -> (a.toInt() shl 8) or b.toInt(16) } }.getOrNull(), runCatching { d.serialNumber }.getOrNull(), d.deviceName)
        val st = stats()
        val rate = s.rate.takeIf { it > 0 }
        val live = buildList {
            // USB Audio Diagnostics, in a fixed order.
            val cap0 = s.capability
            add("Connection: ${s.desc.uacVersion?.let { "USB Audio Class $it" } ?: "?"}, ${if (s.highSpeed) "high" else "full"} speed")
            add("Transport: isochronous, playback" + (cap0?.let { ", ${it.syncType.name.lowercase()} endpoint 0x%02x".format(it.endpointAddress) } ?: ""))
            if (cap0 != null) add("Format: ${s.rate} Hz, ${cap0.bitResolution}-bit in ${cap0.subslotBytes * 8}, ${cap0.channels} ch" + if (s.dop) " (DoP)" else "")
            val stx = stats()
            if (stx != null) {
                add("Feedback: ${if (stx.feedbackKind == 0) "not needed (synchronous/adaptive)" else stx.feedbackName}")
                add("Packet losses: ${stx.lostPackets} · Underruns: ${stx.underruns} · Recoveries: ${stx.recoveries}")
                val drift = stx.driftPpm(s.rate); val wander = stx.wanderPpm(s.rate)
                add("Clock stability: " + when {
                    stx.feedbackKind == 0 -> "follows the USB clock (no drift by construction)"
                    drift == null -> "no feedback yet"
                    else -> "%+.1f ppm vs nominal, %.1f ppm wander%s".format(Locale.ROOT, drift, wander ?: 0.0, if (stx.feedbackLost) ", FEEDBACK LOST" else if ((wander ?: 0.0) < 50) ", stable" else ", unstable")
                })
                if (s.dop) add("DoP markers corrected: ${stx.dopMarkerFixes} (marker byte only)")
            }
            add("Hardware volume: " + if (s.softwareVolume) "not available (${s.softwareVolumeReason}); software volume" else "verified (%.1f dB, read back)".format(Locale.ROOT, s.currentDb))
            add("Setting: " + (s.capability?.let { "${it.label} at ${s.rate} Hz, DAC reads back ${s.rateReadback ?: "nothing"} Hz" } ?: "not configured"))
            add(if (s.softwareVolume) "Volume: software %.0f dB (%s)".format(Locale.ROOT, s.currentDb, s.softwareVolumeReason) else "Volume: DAC hardware %.1f dB (read back)".format(Locale.ROOT, s.currentDb))
            add("Buffer setting: ${prefs.bufferMs} ms; ${lastNote ?: ""}".trimEnd(' ', ';'))
            if (st != null) {
                add("Stream: ${st.stateName}, ${st.packetsPerUrb} packets × ${st.serviceUs} µs per URB, thread priority ${st.priorityName}")
                add("Frames: queued ${st.queuedFrames}, submitted ${st.submittedFrames}, completed ${st.completedFrames} (transport), played ≈ ${st.playedFrames} (estimate)")
                add("Buffer now: ${st.ringFrames} of ${st.ringCapacityFrames} frames" + (rate?.let { " (${st.ringFrames * 1000 / it} ms)" } ?: ""))
                add("Underruns ${st.underruns}, URB errors ${st.urbErrors}, packet errors ${st.packetErrors}, recoveries ${st.recoveries}, URBs completed ${st.urbsCompleted}, last errno ${st.lastErrno}")
                add("Clock: ${st.feedbackName}" + if (st.feedbackKind != 0) ", DAC at %.2f Hz, %d accepted, %d rejected, %d re-arms%s".format(Locale.ROOT,
                    st.feedbackRateHz, st.feedbackAccepted, st.feedbackRejected, st.feedbackRearms, if (st.feedbackLost) ", FEEDBACK LOST" else "") else "")
                add("Segment integrity: " + if (st.interrupted) "interrupted (underrun, transport error or feedback loss since the last track/seek)" else "intact")
            }
            lastFailure?.let { add("Last failure: $it") }
        }
        val android = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}"
        return UsbDacReport.build(id, s.raw, s.desc, s.caps, android, null, DacProfile.match(DacProfile.BUILT_IN, d.vendorId, d.productId, s.raw), redact, live)
    }

    companion object { private const val TAG = "FidelisDirectUsb" }
}
