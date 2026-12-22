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
class AndroidAudioOutput(private val ctx: Context, private val dsp: () -> com.fidelis.dsp.DspSettings = { com.fidelis.dsp.DspSettings() }) : PcmSink, OutputNegotiator {
    private val am = ctx.getSystemService(AudioManager::class.java)
    private var track: AudioTrack? = null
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
        lastPlan = plan
        return plan
    }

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
    }

    override fun write(data: ByteArray, off: Int, len: Int): Int {
        val t = track ?: return 0
        val n = t.write(data, off, len / bpf * bpf, AudioTrack.WRITE_NON_BLOCKING)
        if (n < 0) throw IllegalStateException("AudioTrack.write error $n")
        written += n / bpf
        return n
    }

    override fun play() { track?.play() }
    override fun pause() { track?.pause() }

    override fun flush() {
        val t = track ?: return
        t.flush()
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

    override fun playedFrames(): Long = (head() - headBase).coerceIn(0, written)
    override fun pendingFrames(): Long = (written - playedFrames()).coerceAtLeast(0)

    override fun close() {
        track?.let { runCatching { it.pause(); it.flush(); it.release() } }
        track = null
    }

    val currentTrack: AudioTrack? get() = track

    companion object { private const val TAG = "FidelisAudio" }
}
