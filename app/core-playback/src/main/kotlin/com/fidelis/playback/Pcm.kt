package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.codec.flac.Frame
import com.fidelis.codec.flac.StreamInfo

/**
 * The source format as the output side sees it: up to 16 bits in 16 (8-bit is carried as 16,
 * exactly), up to 24 in packed 24, up to 32 in 32. Valid bits stay the source's, MSB-aligned.
 */
fun StreamInfo.toFormatSpec(dop: Boolean = false): FormatSpec =
    FormatSpec(sampleRate, PcmEncoding.forSourceBits(bitsPerSample), channels, bitsPerSample, dop)

/**
 * Picks how a DSD track is played and plans it: DoP when the output carries the DoP format
 * bit-exactly (direct USB, or Android's bit-perfect mixer); otherwise PCM conversion at the
 * highest rate the output takes exactly, else 88.2 kHz through whatever the output is. DoP is
 * never planned onto a mixer, DSP or software volume: those would turn it into loud noise.
 */
fun planDsd(dec: com.fidelis.codec.dsd.DsdDecoder, negotiator: OutputNegotiator): com.fidelis.audio.api.OutputPlan {
    val exact = setOf(com.fidelis.audio.api.OutputMode.DIRECT_USB, com.fidelis.audio.api.OutputMode.BIT_PERFECT, com.fidelis.audio.api.OutputMode.BIT_PERFECT_PADDED,
        com.fidelis.audio.api.OutputMode.EXCLUSIVE)
    val ch = dec.dsd.channels
    val dop = FormatSpec(dec.dopRate, PcmEncoding.PCM_24_PACKED, ch, 24, dop = true)
    val pd = negotiator.plan(dop)
    // DoP never goes to an exclusive OS stream: vendor processing after it is unverified.
    if (pd.mode in exact && pd.mode != com.fidelis.audio.api.OutputMode.EXCLUSIVE && pd.trackFormat.sampleRate == dec.dopRate && pd.trackFormat.encoding.integer && pd.trackFormat.encoding.containerBits >= 24) {
        dec.configure(com.fidelis.codec.dsd.DsdDecoder.Mode.Dop)
        return pd
    }
    val rate = dec.pcmRates.firstOrNull { r -> negotiator.plan(FormatSpec(r, PcmEncoding.PCM_24_PACKED, ch, 24)).mode in exact }
        ?: dec.pcmRates.firstOrNull { it == 88200 } ?: dec.pcmRates.last()
    dec.configure(com.fidelis.codec.dsd.DsdDecoder.Mode.Pcm(rate))
    return negotiator.plan(dec.info.toFormatSpec())
}

/** Plans any decoder: FLAC as is, DSD through [planDsd]. */
fun planFor(dec: com.fidelis.codec.flac.TrackDecoder, negotiator: OutputNegotiator): com.fidelis.audio.api.OutputPlan =
    if (dec is com.fidelis.codec.dsd.DsdDecoder) planDsd(dec, negotiator) else negotiator.plan(dec.info.toFormatSpec())

/**
 * Packs decoded integer samples into the output encoding, little-endian interleaved. Integer
 * targets only, MSB-aligned: an N-bit source in an M-bit container is shifted left by M-N, which
 * is exact (zero padding). Float targets are for the DSP path only and are exact up to 24 bits.
 */
class PcmPacker(val sourceBits: Int, val target: PcmEncoding) {
    val bytesPerSample = target.containerBits / 8
    private val shift = if (target.integer) target.containerBits - sourceBits else 0
    private val floatScale = 1.0f / (1 shl (sourceBits - 1))

    init {
        require(!target.integer || target.containerBits >= sourceBits) { "$target cannot carry $sourceBits-bit samples" }
        require(target != PcmEncoding.PCM_8) { "8-bit unsigned output is never used" }
    }

    /** Packs samples [from, from+count) of [f]. Returns bytes written. */
    fun pack(f: Frame, from: Int, count: Int, dst: ByteArray, off: Int): Int {
        var p = off
        val ch = f.channels
        val s = f.samples
        when (target) {
            PcmEncoding.PCM_16 -> for (i in from until from + count) for (c in 0 until ch) {
                val v = s[c][i] shl shift; dst[p] = v.toByte(); dst[p + 1] = (v shr 8).toByte(); p += 2
            }
            PcmEncoding.PCM_24_PACKED -> for (i in from until from + count) for (c in 0 until ch) {
                val v = s[c][i] shl shift; dst[p] = v.toByte(); dst[p + 1] = (v shr 8).toByte(); dst[p + 2] = (v shr 16).toByte(); p += 3
            }
            PcmEncoding.PCM_32 -> for (i in from until from + count) for (c in 0 until ch) {
                val v = s[c][i] shl shift
                dst[p] = v.toByte(); dst[p + 1] = (v shr 8).toByte(); dst[p + 2] = (v shr 16).toByte(); dst[p + 3] = (v shr 24).toByte(); p += 4
            }
            PcmEncoding.FLOAT -> for (i in from until from + count) for (c in 0 until ch) {
                val v = java.lang.Float.floatToRawIntBits(s[c][i] * floatScale)
                dst[p] = v.toByte(); dst[p + 1] = (v shr 8).toByte(); dst[p + 2] = (v shr 16).toByte(); dst[p + 3] = (v shr 24).toByte(); p += 4
            }
            PcmEncoding.PCM_8 -> error("unreachable")
        }
        return p - off
    }
}

/**
 * Platform audio output. Implementations: Android AudioTrack (with bit-perfect mixer
 * attributes), the Windows Rust WASAPI engine via JNA, and a test sink.
 */
/** The output cannot play right now (device gone, refused). The engine pauses; it never reroutes. */
class OutputUnavailableException(message: String) : IllegalStateException(message)

interface PcmSink {
    /** Opens or reconfigures for [format]. Throws on failure. Starts paused. */
    fun open(format: FormatSpec)
    /**
     * Writes up to [len] bytes (whole frames). Returns bytes accepted, waiting at most a few
     * milliseconds, so the engine stays responsive to commands. Returns 0 when full.
     */
    fun write(data: ByteArray, off: Int, len: Int): Int
    fun play()
    fun pause()
    /** Drops everything written but not yet played. */
    fun flush()
    /** Frames that have reached the DAC since [open] or the last [flush]. */
    fun playedFrames(): Long
    /** Frames written but not yet played. */
    fun pendingFrames(): Long
    /** Nothing more follows the audio written so far: the silence after it is not an underrun. */
    fun endOfStream() {}
    fun close()
}

/** Chooses the output format for a source (platform: queries the DAC's bit-perfect configs). */
fun interface OutputNegotiator {
    fun plan(source: FormatSpec): com.fidelis.audio.api.OutputPlan
}

/**
 * Turns decoded frames into the sink's bytes. [PackingRenderer] is the bit-perfect path (exact
 * repacking); the DSP path processes in 64-bit float and may change the rate.
 */
interface FrameRenderer {
    /** Bytes per frame of the output (sink) format. */
    val bytesPerFrame: Int
    /** Renders frames [from, from+count) of [f]; the result is in [buffer], [return] bytes long. */
    fun render(f: Frame, from: Int, count: Int): Int
    fun buffer(): ByteArray
    /** Drops filter/resampler state (seek, new stream). */
    fun reset() {}
    /** Shown in the signal path, e.g. "DSP: 64-bit float, preset X…"; null for the bit-perfect path. */
    val description: String? get() = null
}

class PackingRenderer(sourceBits: Int, target: FormatSpec) : FrameRenderer {
    private val packer = PcmPacker(sourceBits, target.encoding)
    override val bytesPerFrame = packer.bytesPerSample * target.channels
    private var out = ByteArray(0)
    override fun render(f: Frame, from: Int, count: Int): Int {
        val need = count * bytesPerFrame
        if (out.size < need) out = ByteArray(need)
        return packer.pack(f, from, count, out, 0)
    }
    override fun buffer() = out
}

/** Creates the DSP renderer for a plan whose mode is DSP. */
fun interface DspRendererFactory {
    /** [gainDb]: loudness normalisation for this track (null = none). */
    fun create(plan: com.fidelis.audio.api.OutputPlan, info: StreamInfo, gainDb: Double?): FrameRenderer
}
