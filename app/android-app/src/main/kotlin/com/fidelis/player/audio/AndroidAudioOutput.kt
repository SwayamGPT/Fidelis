package com.fidelis.player.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.util.Log
import com.fidelis.audio.api.CHANNEL_OUT_STEREO
import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerCandidate
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.OutputPlanner
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.playback.OutputNegotiator
import com.fidelis.playback.PcmSink
import com.fidelis.audio.api.pipeline.EvidenceState as E
import com.fidelis.audio.api.pipeline.VerificationScope as S

val MEDIA_ATTRS: AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
    .build()

private val USB_TYPES = setOf(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE)
val BLUETOOTH_TYPES = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST)

/**
 * Android output: negotiates a bit-perfect mixer configuration on the USB DAC
 * (AudioManager.setPreferredMixerAttributes, Android 14+) and plays through an AudioTrack in
 * exactly that format. Without a DAC (or without a matching config) it plays through Android's
 * mixer and says so.
 */
class AndroidAudioOutput(private val ctx: Context, private val dsp: () -> com.fidelis.dsp.DspSettings = { com.fidelis.dsp.DspSettings() }) : PcmSink, OutputNegotiator,
    com.fidelis.playback.pipeline.TransportTap {
    private val digest = com.fidelis.playback.pipeline.SubmittedDigest()
    private val am = ctx.getSystemService(AudioManager::class.java)
    private var track: AudioTrack? = null

    /** Plays at a quarter of the level (about -12 dB) while a notification sounds ([on]); false without a stream. */
    fun duck(on: Boolean): Boolean { val t = track ?: return false; return runCatching { t.setVolume(if (on) 0.25f else 1f) }.isSuccess }
    private var format: FormatSpec? = null
    private var bpf = 1
    private var written = 0L
    private var headBase = 0L
    private var lastHead = 0L
    private var headWraps = 0L

    @Volatile var lastPlan: OutputPlan? = null; private set
    @Volatile var preferredSetAccepted: Boolean? = null; private set
    @Volatile var usbDevice: AudioDeviceInfo? = null; private set

    fun findUsbOutput(): AudioDeviceInfo? = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in USB_TYPES }

    /** A connected Bluetooth media output (A2DP or LE audio), if any. */
    fun bluetoothOutput(): AudioDeviceInfo? = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in BLUETOOTH_TYPES }

    // ---- OutputNegotiator ----------------------------------------------------------------
    override fun plan(source: FormatSpec): OutputPlan {
        val dev = findUsbOutput()
        usbDevice = dev
        val offered = dev?.let { d ->
            am.getSupportedMixerAttributes(d).map { m -> m to candidate(m) }
        } ?: emptyList()
        val d = dsp()
        val plan = OutputPlanner.plan(source, offered.map { it.second }, dev != null, d.active, d.outputRate)
        preferredSetAccepted = null
        if (dev != null) {
            val chosen = when (val s = plan.selection) {
                is MixerSelection.Exact -> s.candidate
                is MixerSelection.LosslessWidening -> s.candidate
                is MixerSelection.None -> null
            }
            val raw = offered.firstOrNull { it.second == chosen }?.first
            if (raw != null && (plan.mode == OutputMode.BIT_PERFECT || plan.mode == OutputMode.BIT_PERFECT_PADDED)) {
                preferredSetAccepted = runCatching { am.setPreferredMixerAttributes(MEDIA_ATTRS, dev, raw) }.getOrElse {
                    Log.w(TAG, "setPreferredMixerAttributes failed", it); false
                }
            } else {
                // Leave no stale bit-perfect preference behind when this track can't use it.
                runCatching { am.clearPreferredMixerAttributes(MEDIA_ATTRS, dev) }
            }
        }
        val p = if (plan.mode == OutputMode.SHARED) exclusivePlan(source, plan) ?: plan else plan
        lastPlan = p
        return p
    }

    // ---- AAudio exclusive (phones and DAPs, any route) -----------------------------------------
    private val prefs = ctx.getSharedPreferences("output", Context.MODE_PRIVATE)
    var exclusiveEnabled: Boolean
        get() = prefs.getBoolean("aaudio_exclusive", false)
        set(v) { prefs.edit().putBoolean("aaudio_exclusive", v).apply(); exclusiveFailures.clear() }
    /** Route + format → why exclusive was refused, so it is not retried blindly. */
    private val exclusiveFailures = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile var exclusiveNote: String? = null; private set

    /** The output Android would route media to now (USB > wired > built-in). Bluetooth: none (no exclusive there). */
    private fun currentRoute(): AudioDeviceInfo? {
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (outs.any { it.type in BLUETOOTH_TYPES }) return null
        return outs.firstOrNull { it.type in USB_TYPES }
            ?: outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
            ?: outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private fun aaudioFormat(e: PcmEncoding) = when (e) {
        PcmEncoding.PCM_16 -> com.fidelis.player.audio.aaudio.AAudioNative.I16
        PcmEncoding.PCM_24_PACKED -> com.fidelis.player.audio.aaudio.AAudioNative.I24_PACKED
        PcmEncoding.PCM_32 -> com.fidelis.player.audio.aaudio.AAudioNative.I32
        PcmEncoding.FLOAT -> com.fidelis.player.audio.aaudio.AAudioNative.FLOAT
        else -> 0
    }

    /**
     * An exclusive plan at the source's exact format, if switched on and plausible. The route's
     * advertised rates/encodings are only advice; the opened stream is what counts (see open()).
     */
    private fun exclusivePlan(source: FormatSpec, shared: OutputPlan): OutputPlan? {
        if (!exclusiveEnabled || source.dop || dsp().active || !com.fidelis.player.audio.aaudio.AAudioNative.loaded) return null
        val route = currentRoute() ?: run { exclusiveNote = "no route for exclusive output (Bluetooth or none)"; return null }
        val key = "${route.id}:${source.sampleRate}:${source.encoding}:${source.channels}"
        exclusiveFailures[key]?.let { exclusiveNote = "exclusive refused earlier on this route: $it"; return null }
        if (route.sampleRates.isNotEmpty() && source.sampleRate !in route.sampleRates) {
            exclusiveNote = "${route.productName} does not list ${source.sampleRate} Hz"; return null
        }
        return OutputPlan(OutputMode.EXCLUSIVE, source, source, MixerSelection.None("AAudio exclusive"),
            "AAudio exclusive at the source format on ${route.productName}; " + shared.reason)
    }

    private var ex = 0L
    private var exRoute: AudioDeviceInfo? = null
    private val exGranted = IntArray(7)
    private val exStats = LongArray(10)

    /** Opens the exclusive stream; null when Android granted something else (then it is closed and the reason cached). */
    private fun openExclusive(format: FormatSpec): String? {
        val route = currentRoute()
        val f = aaudioFormat(format.encoding)
        val h = com.fidelis.player.audio.aaudio.AAudioNative.open(route?.id ?: 0, format.sampleRate, format.channels, f, 200, exGranted)
        val key = "${route?.id}:${format.sampleRate}:${format.encoding}:${format.channels}"
        if (com.fidelis.player.audio.aaudio.AAudioNative.isError(h)) return "AAudio refused the stream (error $h)".also { exclusiveFailures[key] = it }
        val why = when {
            exGranted[0] != 1 -> "Android granted a shared stream, not exclusive"
            exGranted[1] != format.sampleRate -> "Android granted ${exGranted[1]} Hz, not ${format.sampleRate} Hz"
            exGranted[2] != format.channels -> "Android granted ${exGranted[2]} channels"
            exGranted[3] != f -> "Android granted another sample format"
            else -> null
        }
        if (why != null) { com.fidelis.player.audio.aaudio.AAudioNative.close(h); exclusiveFailures[key] = why; return why }
        ex = h; exRoute = route
        return null
    }

    private fun exStatsNow(): LongArray? = ex.takeIf { it != 0L }?.let { com.fidelis.player.audio.aaudio.AAudioNative.stats(it, exStats); exStats }

    private fun candidate(m: AudioMixerAttributes): MixerCandidate {
        val f = m.format
        return MixerCandidate(f.sampleRate, PcmEncoding.fromAndroid(f.encoding), f.encoding, f.channelMask, f.channelCount,
            m.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT)
    }

    fun readbackMixer(): AudioMixerAttributes? = usbDevice?.let { am.getPreferredMixerAttributes(MEDIA_ATTRS, it) }

    fun releasePreference() { usbDevice?.let { runCatching { am.clearPreferredMixerAttributes(MEDIA_ATTRS, it) } } }

    // ---- PcmSink ---------------------------------------------------------------------------
    override fun open(format: FormatSpec) {
        close()
        if (lastPlan?.mode == OutputMode.EXCLUSIVE) {
            val why = openExclusive(format)
            if (why == null) {
                this.format = format
                bpf = format.channels * format.encoding.containerBits / 8
                digest.reset()
                exclusiveNote = null
                return
            }
            // Refused: the same route through Android's mixer, and the report says so.
            exclusiveNote = why
        }
        val enc = format.encoding.androidConstant
        val mask = if (format.channels == 2) CHANNEL_OUT_STEREO else if (format.channels == 1) AudioFormat.CHANNEL_OUT_MONO
        else AudioFormat.CHANNEL_OUT_5POINT1.takeIf { format.channels == 6 } ?: error("${format.channels} channels not supported")
        val af = AudioFormat.Builder().setEncoding(enc).setSampleRate(format.sampleRate).setChannelMask(mask).build()
        bpf = format.channels * format.encoding.containerBits / 8
        val min = AudioTrack.getMinBufferSize(format.sampleRate, mask, enc)
        // ~250 ms of buffer: enough to ride over GC/scheduling hiccups without making seeks sluggish.
        val size = maxOf(if (min > 0) min * 2 else 0, format.sampleRate / 4 * bpf)
        val t = AudioTrack.Builder()
            .setAudioAttributes(MEDIA_ATTRS)
            .setAudioFormat(af)
            .setBufferSizeInBytes(size)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
            .build()
        usbDevice?.let { t.setPreferredDevice(it) }
        track = t
        this.format = format
        written = 0; headBase = 0; lastHead = 0; headWraps = 0
        digest.reset()
    }

    override fun write(data: ByteArray, off: Int, len: Int): Int {
        if (ex != 0L) {
            val n = com.fidelis.player.audio.aaudio.AAudioNative.write(ex, data, off, len / bpf * bpf)
            if (n == com.fidelis.player.audio.aaudio.AAudioNative.ERROR_DISCONNECTED)
                throw com.fidelis.playback.OutputUnavailableException("The exclusive route changed or disconnected: paused (no reroute)")
            if (n < 0) throw com.fidelis.playback.OutputUnavailableException("AAudio error $n: paused")
            digest.update(data, off, n)
            if (n == 0) Thread.sleep(2)
            return n
        }
        val t = track ?: return 0
        val n = t.write(data, off, len / bpf * bpf, AudioTrack.WRITE_NON_BLOCKING)
        if (n < 0) throw IllegalStateException("AudioTrack.write error $n")
        digest.update(data, off, n)
        written += n / bpf
        return n
    }

    override fun play() { if (ex != 0L) com.fidelis.player.audio.aaudio.AAudioNative.play(ex) else track?.play() }
    override fun pause() { if (ex != 0L) com.fidelis.player.audio.aaudio.AAudioNative.pause(ex) else track?.pause() }
    override fun endOfStream() { if (ex != 0L) com.fidelis.player.audio.aaudio.AAudioNative.endOfStream(ex) }

    override fun flush() {
        if (ex != 0L) { com.fidelis.player.audio.aaudio.AAudioNative.flush(ex); digest.reset(); return }
        val t = track ?: return
        t.flush()
        digest.reset()
        written = 0
        // Some platforms reset the head on flush: re-sync without counting it as a 32-bit wrap.
        lastHead = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        headBase = (headWraps shl 32) + lastHead
    }

    /** Playback head as a 64-bit frame count (the platform value is an unsigned 32-bit counter). */
    private fun head(): Long {
        val raw = (track?.playbackHeadPosition ?: 0).toLong() and 0xFFFFFFFFL
        if (raw < lastHead) headWraps++
        lastHead = raw
        return (headWraps shl 32) + raw
    }

    override fun playedFrames(): Long = exStatsNow()?.let { it[4] } ?: (head() - headBase).coerceIn(0, written)
    override fun pendingFrames(): Long = exStatsNow()?.let { (it[0] - it[4]).coerceAtLeast(0) } ?: (written - playedFrames()).coerceAtLeast(0)

    override fun close() {
        if (ex != 0L) { com.fidelis.player.audio.aaudio.AAudioNative.close(ex); ex = 0L; exRoute = null }
        track?.let { runCatching { it.pause(); it.flush(); it.release() } }
        track = null
    }

    val currentTrack: AudioTrack? get() = track

    // ---- verification ------------------------------------------------------------------------
    private fun bitPerfectPlanned() = lastPlan?.mode == OutputMode.BIT_PERFECT || lastPlan?.mode == OutputMode.BIT_PERFECT_PADDED

    override fun grant(): com.fidelis.audio.api.pipeline.OutputGrant? {
        if (ex != 0L) {
            val f = format ?: return null
            val st = exStatsNow()
            val granted = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == exGranted[4] }
            return com.fidelis.audio.api.pipeline.OutputGrant(
                backend = com.fidelis.audio.api.pipeline.OutputBackend.AAUDIO_EXCLUSIVE,
                device = granted?.productName?.toString() ?: "device ${exGranted[4]}",
                route = "requested ${exRoute?.productName ?: "default"}, granted ${granted?.productName ?: exGranted[4]} (type ${granted?.type ?: "?"})",
                sharing = "exclusive (AAudio)",
                sampleRate = exGranted[1],
                layout = com.fidelis.audio.api.pipeline.PcmLayout.of(f),
                capabilities = mapOf("exclusive access" to E.VERIFIED, "granted format = requested" to E.VERIFIED),
                notes = listOfNotNull("Vendor processing after AAudio is not verifiable.",
                    st?.let { "Inserted silence ${it[2]} frames, underruns ${it[3]}, xruns ${it[5]}" }),
            )
        }
        val t = track ?: return null
        val f = format ?: return null
        val routed = t.routedDevice
        return com.fidelis.audio.api.pipeline.OutputGrant(
            backend = if (bitPerfectPlanned()) com.fidelis.audio.api.pipeline.OutputBackend.ANDROID_BIT_PERFECT_MIXER else com.fidelis.audio.api.pipeline.OutputBackend.ANDROID_MIXER,
            device = usbDevice?.productName?.toString() ?: "Phone",
            route = routed?.let { "${it.productName} (type ${it.type})" },
            sharing = if (bitPerfectPlanned()) "bit-perfect mixer" else "shared mixer",
            sampleRate = t.sampleRate,
            layout = com.fidelis.audio.api.pipeline.PcmLayout.of(f),
            capabilities = mapOf(
                "bit-perfect mixer requested" to when (preferredSetAccepted) { true -> E.SUPPORTED; false -> E.FAILED; null -> E.UNSUPPORTED },
                "routed to the USB DAC" to if (usbDevice == null) E.UNSUPPORTED else if (routed?.id == usbDevice?.id) E.VERIFIED else E.UNKNOWN,
            ),
            notes = listOf("What Android's mixer finally sends is read from audio_flinger (see the output status)."),
        )
    }

    override fun submitted() = digest.digest()

    override fun transformations(): List<com.fidelis.audio.api.pipeline.Transformation> =
        if (ex != 0L || bitPerfectPlanned()) emptyList()
        else listOf(com.fidelis.audio.api.pipeline.Transformation.SystemMixer("Android may resample, mix and apply volume"))

    companion object { private const val TAG = "FidelisAudio" }
}
