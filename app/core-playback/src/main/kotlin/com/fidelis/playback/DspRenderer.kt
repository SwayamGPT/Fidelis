package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.codec.flac.Frame
import com.fidelis.codec.flac.StreamInfo
import com.fidelis.dsp.DspChain
import com.fidelis.dsp.DspReport
import com.fidelis.dsp.DspSettings

/**
 * The DSP path (decision: DSP is always labelled, never called bit-perfect). Decoded integers go
 * through [DspChain] in 64-bit float and leave as float32, or as integers of the target's valid
 * bits with TPDF dither ([FormatSpec.sourceBits] = valid bits, MSB-aligned in the container).
 */
class DspRenderer(private val chain: DspChain, private val target: FormatSpec) : FrameRenderer {
    init {
        require(target.sampleRate == chain.outRate) { "plan rate ${target.sampleRate} ≠ DSP output ${chain.outRate}" }
        require(target.encoding != PcmEncoding.PCM_8) { "8-bit output is never used" }
    }
    private val bytesPerSample = target.encoding.containerBits / 8
    override val bytesPerFrame = bytesPerSample * target.channels
    private val validBits = if (target.encoding.integer) target.sourceBits.coerceAtMost(target.encoding.containerBits) else 32
    private val shift = if (target.encoding.integer) target.encoding.containerBits - validBits else 0
    private var out = ByteArray(0)

    override val description: String get() = chain.description + " → " + target

    fun report(): DspReport = chain.report()
    /** Source seconds per output second (varispeed); 1.0 normally. */
    val timeScale: Double get() = chain.timeScale

    override fun render(f: Frame, from: Int, count: Int): Int {
        val n = chain.process(f.samples, from, count)
        val y = chain.output()
        val need = n * bytesPerFrame
        if (out.size < need) out = ByteArray(need)
        var p = 0
        val ch = target.channels
        for (i in 0 until n) for (c in 0 until ch) {
            val x = y[c][i]
            when (target.encoding) {
                PcmEncoding.FLOAT -> {
                    val v = java.lang.Float.floatToRawIntBits(chain.toFloat(x))
                    out[p] = v.toByte(); out[p + 1] = (v shr 8).toByte(); out[p + 2] = (v shr 16).toByte(); out[p + 3] = (v shr 24).toByte()
                }
                PcmEncoding.PCM_32 -> {
                    val v = chain.toInt(x, validBits, c) shl shift
                    out[p] = v.toByte(); out[p + 1] = (v shr 8).toByte(); out[p + 2] = (v shr 16).toByte(); out[p + 3] = (v shr 24).toByte()
                }
                PcmEncoding.PCM_24_PACKED -> {
                    val v = chain.toInt(x, validBits, c) shl shift
                    out[p] = v.toByte(); out[p + 1] = (v shr 8).toByte(); out[p + 2] = (v shr 16).toByte()
                }
                PcmEncoding.PCM_16 -> {
                    val v = chain.toInt(x, validBits, c) shl shift
                    out[p] = v.toByte(); out[p + 1] = (v shr 8).toByte()
                }
                PcmEncoding.PCM_8 -> error("unreachable")
            }
            p += bytesPerSample
        }
        return need
    }

    override fun buffer() = out
    override fun reset() = chain.reset()

    companion object {
        /** A factory reading the current settings each time a renderer is built (track start / plan change). */
        fun factory(settings: () -> DspSettings): DspRendererFactory = DspRendererFactory { plan: OutputPlan, info: StreamInfo, gainDb: Double? ->
            // The plan decides the output rate (the negotiator may pick one the device accepts).
            val out = plan.trackFormat.sampleRate
            val s = settings().copy(outputRate = out.takeIf { it != info.sampleRate }, loudnessDb = gainDb ?: settings().loudnessDb)
            DspRenderer(DspChain(s, info.sampleRate, info.channels, info.bitsPerSample), plan.trackFormat)
        }
    }
}
