package com.losslesshub.diag

import com.losslesshub.diag.core.PcmEncoding
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Quiet 1 kHz test tone. Level is -30 dBFS on purpose: in bit-perfect mode the phone's volume
 * keys no longer attenuate the signal, only the DAC's own volume does.
 */
class ToneGenerator(
    private val sampleRate: Int,
    private val channels: Int,
    private val encoding: PcmEncoding,
    private val freqHz: Double = 1000.0,
    levelDbfs: Double = -30.0,
) {
    private val amp = Math.pow(10.0, levelDbfs / 20.0)
    private var n = 0L
    private val fadeFrames = sampleRate / 20 // 50 ms fade-in against clicks

    val bytesPerFrame: Int = channels * encoding.containerBits / 8

    /** Fills [buf] (little-endian) with whole frames; returns bytes written. */
    fun fill(buf: ByteBuffer, maxFrames: Int): Int {
        buf.clear()
        buf.order(ByteOrder.LITTLE_ENDIAN)
        val frames = min(maxFrames, buf.capacity() / bytesPerFrame)
        for (f in 0 until frames) {
            val gain = if (n < fadeFrames) n.toDouble() / fadeFrames else 1.0
            val x = amp * gain * sin(2.0 * PI * freqHz * n / sampleRate)
            n++
            repeat(channels) { writeSample(buf, x) }
        }
        buf.flip()
        return frames * bytesPerFrame
    }

    private fun writeSample(buf: ByteBuffer, x: Double) {
        when (encoding) {
            PcmEncoding.PCM_16 -> buf.putShort((x * 32767).toInt().toShort())
            PcmEncoding.PCM_24_PACKED -> {
                val v = (x * 8_388_607).toInt()
                buf.put(v.toByte()); buf.put((v shr 8).toByte()); buf.put((v shr 16).toByte())
            }
            // 24-bit value left-justified in 32 bits: the low byte is zero padding, no precision invented.
            PcmEncoding.PCM_32 -> buf.putInt((x * 8_388_607).toInt() shl 8)
            PcmEncoding.FLOAT -> buf.putFloat(x.toFloat())
            PcmEncoding.PCM_8 -> buf.put(((x * 127).toInt() + 128).toByte())
        }
    }
}

object WavWriter {
    /** Writes a plain PCM WAV (format tag 1) with the tone, for feeding Media3's WavExtractor. */
    fun writeTone(file: File, sampleRate: Int, bits: Int, channels: Int, seconds: Int) {
        val enc = when (bits) { 16 -> PcmEncoding.PCM_16; 24 -> PcmEncoding.PCM_24_PACKED; else -> PcmEncoding.PCM_32 }
        val gen = ToneGenerator(sampleRate, channels, enc)
        val totalFrames = sampleRate.toLong() * seconds
        val dataBytes = totalFrames * gen.bytesPerFrame
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0)
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()); h.putInt((36 + dataBytes).toInt()); h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(channels.toShort())
            h.putInt(sampleRate); h.putInt(sampleRate * gen.bytesPerFrame); h.putShort(gen.bytesPerFrame.toShort())
            h.putShort(bits.toShort())
            h.put("data".toByteArray()); h.putInt(dataBytes.toInt())
            raf.write(h.array())
            val buf = ByteBuffer.allocate(gen.bytesPerFrame * 4096)
            var left = totalFrames
            while (left > 0) {
                val bytes = gen.fill(buf, min(left, 4096L).toInt())
                raf.write(buf.array(), 0, bytes)
                left -= bytes / gen.bytesPerFrame
            }
        }
    }
}
