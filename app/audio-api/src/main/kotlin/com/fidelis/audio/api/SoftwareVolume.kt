package com.fidelis.audio.api

import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Digital attenuation for DACs without a hardware volume Fidelis can control. At 0 dB it is a
 * byte-exact copy (bit-perfect). Below 0 dB each sample is scaled and requantised to its valid
 * bits with TPDF dither (two uniform values, ±1 LSB triangular): not bit-perfect, and the
 * status says so ("software volume").
 *
 * Samples are little-endian integers MSB-aligned in [encoding]'s container; the bits below
 * [validBits] stay zero (the zero padding of the format is kept).
 */
class SoftwareVolume(val validBits: Int, val encoding: PcmEncoding) {
    init { require(encoding.integer && encoding != PcmEncoding.PCM_8 && validBits in 8..encoding.containerBits) }

    var gainDb: Double = 0.0
        set(v) { field = v.coerceIn(-120.0, 0.0); gain = 10.0.pow(field / 20.0) }
    private var gain = 1.0
    /** True when samples pass through unchanged. */
    val unity get() = gainDb >= 0.0

    private val bytes = encoding.containerBits / 8
    private val shift = encoding.containerBits - validBits
    private val max = (1L shl (validBits - 1)) - 1
    private val min = -(1L shl (validBits - 1))
    private var seed = 0x9E3779B97F4A7C15uL.toLong()

    private fun uniform(): Double {
        seed = seed xor (seed shl 13); seed = seed xor (seed ushr 7); seed = seed xor (seed shl 17)
        return ((seed ushr 11).toDouble() / (1L shl 53).toDouble()) - 0.5
    }

    /** Writes [len] bytes from [src] into [dst] (same offsets from 0 in dst). */
    fun process(src: ByteArray, off: Int, len: Int, dst: ByteArray) {
        if (unity) { System.arraycopy(src, off, dst, 0, len); return }
        var i = 0
        while (i + bytes <= len) {
            var raw = 0L
            for (b in 0 until bytes) raw = raw or ((src[off + i + b].toLong() and 0xFF) shl (8 * b))
            val signBit = encoding.containerBits - 1
            if (raw and (1L shl signBit) != 0L) raw -= 1L shl encoding.containerBits
            val x = raw shr shift
            val y = (x * gain + uniform() + uniform()).roundToLong().coerceIn(min, max)
            val out = y shl shift
            for (b in 0 until bytes) dst[i + b] = (out shr (8 * b)).toByte()
            i += bytes
        }
    }
}

/**
 * DSD over PCM (DoP 1.1): 16 DSD bits per channel in each 24-bit PCM sample, below a marker byte
 * alternating 0x05 / 0xFA per frame. DSD64 travels as 176.4 kHz, DSD128 as 352.8 kHz; the DAC
 * must accept 24 bits (or more) at that rate untouched.
 */
object DopPacker {
    const val MARKER_A = 0x05
    const val MARKER_B = 0xFA.toByte().toInt()

    /** PCM rate DoP needs for a DSD bit rate (2822400 → 176400). */
    fun pcmRate(dsdRate: Int) = dsdRate / 16

    /**
     * Packs [frames] DoP frames. [dsd] holds, per channel, the DSD bytes in time order with the
     * oldest bit in the MSB. Output: 24-bit little-endian, [channels] interleaved. Returns the
     * next marker phase.
     */
    fun pack(dsd: Array<ByteArray>, frames: Int, out: ByteArray, startWithA: Boolean = true): Boolean {
        var a = startWithA
        var p = 0
        for (f in 0 until frames) {
            val marker = if (a) MARKER_A else MARKER_B
            for (ch in dsd.indices) {
                out[p] = dsd[ch][2 * f + 1]        // later byte in the low byte
                out[p + 1] = dsd[ch][2 * f]        // earlier byte above it
                out[p + 2] = marker.toByte()
                p += 3
            }
            a = !a
        }
        return a
    }

    /** What a DAC can do for DSD, from its capabilities. */
    fun support(caps: List<UsbAudioCapability>): String {
        val native = caps.filter { it.rawData }
        val dop = listOf(2822400 to "DSD64", 5644800 to "DSD128").filter { (r, _) ->
            caps.any { it.unsupported == null && it.bitResolution >= 24 && it.supports(pcmRate(r)) }
        }.map { it.second }
        return buildList {
            add(if (native.isNotEmpty()) "native DSD offered (alt ${native.joinToString { "${it.alternate}" }})" else "no native DSD setting")
            add(if (dop.isNotEmpty()) "DoP possible for ${dop.joinToString()}" else "DoP not possible (needs 24-bit at 176.4 or 352.8 kHz)")
        }.joinToString("; ")
    }
}
