package com.fidelis.player.audio.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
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
import com.fidelis.audio.api.UsbAudioCapability
import com.fidelis.audio.api.UsbAudioDescriptors
import com.fidelis.audio.api.UsbCapabilities
import com.fidelis.audio.api.UsbChoice
import com.fidelis.audio.api.UsbClockQuery
import com.fidelis.audio.api.UsbFormatChooser
import com.fidelis.audio.api.UsbStreamStats
import com.fidelis.player.audio.AndroidAudioOutput
import com.fidelis.playback.OutputNegotiator
import com.fidelis.playback.PcmSink

/**
 * The output the playback engine sees: Android's output (bit-perfect mixer or shared mixer), or,
 * when Direct USB is switched on and the DAC offers the source format exactly, Fidelis driving
 * the DAC itself. All USB logic stays behind [PcmSink] and [OutputNegotiator].
 *
 * The DAC is claimed only on play() (lazily) and handed back on close() (the service reopens the
 * engine after a long pause so other apps get the DAC back) or on a switch to the mixer. Android's own volume does not apply while it is held, so the
 * session sets and verifies the DAC's hardware volume before any audio is sent.
 */
class DirectUsbOutput(
    private val ctx: Context,
    val android: AndroidAudioOutput,
    val prefs: DirectUsbPrefs,
    private val dspActive: () -> Boolean,
    /** Called (any thread) when the DAC is taken or handed back, or the volume changes. */
    private val onChange: () -> Unit,
) : PcmSink, OutputNegotiator {
    private val um = ctx.getSystemService(UsbManager::class.java)

    private class Target(val cap: UsbAudioCapability, val choice: UsbChoice, val format: FormatSpec, val device: UsbDevice)

    @Volatile private var session: DirectUsbSession? = null
    /** The latest plan() answer (may be a prediction for the next track)... */
    private var lastPlan: OutputPlan? = null
    private var planned: Target? = null
    /** ...and what the sink was actually opened for. */
    private var activePlan: OutputPlan? = null
    private var target: Target? = null
    /** true: this sink plays through [session]; false: through [android]. */
    @Volatile private var direct = false
    @Volatile var lastFailure: String? = null; private set
    @Volatile private var setup: DirectUsbSetup? = null
    /** Android sees the DAC disappear and reappear when it is claimed and released: those events are ours. */
    @Volatile private var transitionAt = 0L
    private var playedBase = 0L
    private val fingerprints = mutableMapOf<String, String>()

    val holding get() = session != null
    val heldSession get() = session
    fun ownsAudioDeviceEvents() = holding || SystemClock.elapsedRealtime() - transitionAt < 5000

    // ---- planning (no side effects: the engine also asks to predict the next track) -----------
    private fun audioDevice(): UsbDevice? = um.deviceList.values.firstOrNull { DirectUsbSession.isAudio(it) }

    private fun fingerprint(dev: UsbDevice): String? = fingerprints[dev.deviceName] ?: run {
        val c = um.openDevice(dev) ?: return null
        try { c.rawDescriptors?.let { DacProfile.fingerprint(it) } } finally { c.close() }
    }?.also { fingerprints[dev.deviceName] = it }

    /** Capabilities from the held session, else from descriptors plus cached clock rates. */
    private fun capabilities(dev: UsbDevice): List<UsbAudioCapability>? {
        session?.takeIf { it.device.deviceName == dev.deviceName }?.let { return it.caps }
        val fp = fingerprint(dev) ?: return null
        val ranges = prefs.clockRanges(fp) ?: return null
        val c = um.openDevice(dev) ?: return null
        val raw = try { c.rawDescriptors } finally { c.close() } ?: return null
        return UsbCapabilities.discover(UsbAudioDescriptors.parse(raw), object : UsbClockQuery { override fun ranges(clockId: Int) = ranges[clockId] })
    }

    /** Why direct USB is not used for [source], or null with the target when it is. */
    private fun decide(source: FormatSpec): Pair<Target?, String> {
        if (!prefs.enabled) return null to "Direct USB is off"
        if (dspActive()) return null to "DSP is on"
        val dev = audioDevice() ?: return null to "no USB audio device"
        if (!um.hasPermission(dev)) return null to "no USB permission yet (turn Direct USB off and on in Sound)"
        val caps = capabilities(dev) ?: return null to "this DAC's rates are not known yet (open Sound and turn Direct USB on)"
        val c = UsbFormatChooser.choose(caps, source.sampleRate, source.sourceBits, source.channels)
        val cap = c.capability ?: return null to (c.explanation.lastOrNull() ?: "no matching setting")
        val enc = cap.encoding ?: return null to "unsupported subslot"
        return Target(cap, c, FormatSpec(source.sampleRate, enc, source.channels, source.sourceBits), dev) to c.explanation.last()
    }

    override fun plan(source: FormatSpec): OutputPlan {
        val (t, why) = runCatching { decide(source) }.getOrElse { null to "error: ${it.message}" }
        val p = if (t != null) {
            OutputPlan(OutputMode.DIRECT_USB, source, t.format, MixerSelection.None("direct USB"),
                "Direct USB (experimental): Fidelis drives the DAC itself, bypassing Android's mixer; $why")
        } else if (holding) {
            // Android cannot see the DAC while Fidelis holds it: plan its shared mixer at the source format.
            OutputPlan(OutputMode.SHARED, source, source, MixerSelection.None("direct USB not used"),
                "Direct USB not used ($why): Android's mixer is used")
        } else {
            val a = android.plan(source)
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
        if (p?.mode == OutputMode.DIRECT_USB && t != null && t.format == format) {
            android.close()
            direct = true
            lastFailure = null
            // The DAC is claimed on play(); keep a held session only if it is the same DAC.
            session?.let { if (it.device.deviceName != t.device.deviceName) releaseSession(false) }
            session?.let { configure(it, t) }
        } else {
            if (holding) releaseSession(waitForAndroid = true)
            direct = false
            // Re-plan now that Android sees the DAC again, so a bit-perfect mixer is requested if offered.
            p?.let { android.plan(it.source) }
            android.open(format)
        }
        playedBase = 0
    }

    private fun configure(s: DirectUsbSession, t: Target): Boolean {
        if (s.capability == t.cap && s.rate == t.format.sampleRate && s.handle != 0L) return true
        val err = s.configure(t.cap, t.format.sampleRate, prefs.bufferMs)
        setup = DirectUsbSetup(t.device.productName ?: "USB DAC", t.cap, t.choice, t.format.sampleRate, s.rateReadback, s.currentDb,
            DacProfile.match(DacProfile.BUILT_IN, t.device.vendorId, t.device.productId, s.raw)?.confirmed == true)
        if (err != null) { fallBack("could not configure the DAC: $err"); return false }
        return true
    }

    /** Claims the DAC and configures it for the current target. False = fell back to the mixer. */
    private fun ensureDirect(): Boolean {
        val t = target ?: return false
        val s = session ?: run {
            transitionAt = SystemClock.elapsedRealtime()
            DirectUsbSession.acquire(um, t.device, prefs).fold({ it }, { fallBack(it.message ?: "could not take the DAC"); return false })
        }.also { session = it; onChange() }
        return configure(s, t)
    }

    /** Direct USB failed: hand the DAC back and continue through Android's mixer at the same format. */
    private fun fallBack(why: String) {
        Log.w(TAG, "Direct USB: $why")
        lastFailure = why
        releaseSession(waitForAndroid = true)
        direct = false
        activePlan?.let { android.plan(it.source) }
        activePlan?.trackFormat?.let { android.open(it) }
    }

    private fun releaseSession(waitForAndroid: Boolean, deviceGone: Boolean = false) {
        val s = session ?: return
        session = null
        transitionAt = SystemClock.elapsedRealtime()
        runCatching { s.release(deviceGone) }
        onChange()
        if (waitForAndroid && !deviceGone) {
            // Never open an AudioTrack before Android has the DAC back: it would play on the speaker.
            val until = SystemClock.elapsedRealtime() + 4000
            while (android.findUsbOutput() == null && SystemClock.elapsedRealtime() < until) Thread.sleep(50)
            Thread.sleep(150)
        }
    }

    private val h get() = session?.handle?.takeIf { it != 0L }

    override fun write(data: ByteArray, off: Int, len: Int): Int {
        if (!direct) return android.write(data, off, len)
        val handle = h ?: run { if (!ensureDirect()) return android.write(data, off, len); h ?: return 0 }
        val n = UsbNative.streamWrite(handle, data, off, len, 5)
        if (n < 0) throw IllegalStateException("Direct USB stream stopped (errno ${-n})")
        return n
    }

    override fun play() {
        if (!direct) return android.play()
        if (h == null && !ensureDirect()) return android.play()
        h?.let { UsbNative.streamPlay(it) }
    }

    override fun pause() { if (direct) h?.let { UsbNative.streamPause(it) } else android.pause() }

    override fun flush() {
        if (!direct) return android.flush()
        playedBase = 0
        h?.let { UsbNative.streamFlush(it) }
    }

    override fun endOfStream() { if (direct) h?.let { UsbNative.streamEndOfStream(it) } else android.endOfStream() }

    fun stats(): UsbStreamStats? = if (direct) session?.stats() else null

    override fun playedFrames(): Long = if (!direct) android.playedFrames() else playedBase + (stats()?.playedFrames ?: 0)
    override fun pendingFrames(): Long {
        if (!direct) return android.pendingFrames()
        val s = stats() ?: return 0
        return (s.queuedFrames - s.playedFrames).coerceAtLeast(0)
    }

    override fun close() {
        android.close()
        releaseSession(waitForAndroid = false, deviceGone = gone)
        gone = false
        direct = false
    }

    @Volatile private var gone = false

    /**
     * The DAC was unplugged (any thread). Only marks it: the native stream already stops on
     * ENODEV, and the session is dropped on the engine thread when the service reopens the engine.
     */
    fun deviceDetached() { fingerprints.clear(); if (holding) gone = true }

    // ---- status and volume -------------------------------------------------------------------
    /** Status for the UI when the current plan is direct, null otherwise (the mixer verifier applies). */
    fun status(plan: OutputPlan): AudioOutputStatus? {
        if (plan.mode != OutputMode.DIRECT_USB) return null
        lastFailure?.let { why ->
            return AudioOutputStatus(OutputMode.SHARED, com.fidelis.audio.api.VerificationLevel.NONE, plan.source, plan.trackFormat, null,
                listOf("Direct USB failed: $why", "Playing through Android's mixer instead"), mixerNote = "direct USB failed")
        }
        val su = setup ?: return null
        val st = stats() ?: return null
        return DirectUsbAssessor.assess(plan, su.copy(volumeDb = session?.currentDb ?: su.volumeDb), st)
    }

    fun setVolumeDb(db: Double): Double? {
        val s = session ?: return null
        val v = s.setVolume(db) ?: return null
        prefs.setLastDb(s.fingerprint, v.toFloat())
        onChange()
        return v
    }

    companion object { private const val TAG = "FidelisDirectUsb" }
}
