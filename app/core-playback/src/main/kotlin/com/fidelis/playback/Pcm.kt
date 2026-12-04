package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.codec.flac.Frame
import com.fidelis.codec.flac.StreamInfo

/** The source format of a FLAC stream as the output side sees it (8-bit is carried as 16). */
fun StreamInfo.toFormatSpec(): FormatSpec {
    val enc = when {
        bitsPerSample <= 16 -> PcmEncoding.PCM_16
        else -> PcmEncoding.PCM_24_PACKED
    }
    return FormatSpec(sampleRate, enc, channels, bitsPerSample)
}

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
    fun create(plan: com.fidelis.audio.api.OutputPlan, info: StreamInfo): FrameRenderer
}
