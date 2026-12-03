package com.fidelis.spike

import org.jflac.FLACDecoder
import org.jflac.util.ByteData
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

data class PcmFormat(val sampleRate: Int, val containerBits: Int, val validBits: Int, val channels: Int) {
    val bytesPerFrame: Int get() = channels * containerBits / 8
    override fun toString() = "${validBits}bit(${containerBits})/${sampleRate}Hz/${channels}ch"
}

/** Pull-model PCM source: fills little-endian interleaved frames in [format]. */
interface PcmSource : AutoCloseable {
    val format: PcmFormat
    /** Returns frames written (0 = end of stream). */
    fun read(dst: ByteArray, maxFrames: Int): Int
    override fun close() {}
}

/** Quiet (-30 dBFS) 1 kHz tone, endless unless [totalFrames] is set. */
class ToneSource(override val format: PcmFormat, private val totalFrames: Long = Long.MAX_VALUE, levelDb: Double = -30.0) : PcmSource {
    private val amp = 10.0.pow(levelDb / 20.0)
    private var n = 0L
    override fun read(dst: ByteArray, maxFrames: Int): Int {
        val frames = minOf(maxFrames.toLong(), totalFrames - n, (dst.size / format.bytesPerFrame).toLong()).toInt()
        var p = 0
        val full = (1L shl (format.validBits - 1)) - 1
        val shift = format.containerBits - format.validBits
        repeat(frames) {
            val v = (amp * sin(2.0 * PI * 1000.0 * n / format.sampleRate) * full).toLong() shl shift
            n++
            repeat(format.channels) {
                for (b in 0 until format.containerBits / 8) dst[p++] = (v shr (8 * b)).toByte()
            }
        }
        return frames
    }
}

/**
 * FLAC file via jFLAC (pure Java). Output: the file's own bit depth in the smallest container
 * (16 -> 16, 24 -> 24 packed), little-endian, never resampled or dithered.
 */
class FlacSource(file: File) : PcmSource {
    private val input = BufferedInputStream(FileInputStream(file), 1 shl 16)
    private val decoder = FLACDecoder(input)
    private val info = decoder.readStreamInfo() ?: error("no STREAMINFO in $file")
    override val format = PcmFormat(info.sampleRate, ((info.bitsPerSample + 7) / 8) * 8, info.bitsPerSample, info.channels)
    private var pcm: ByteData? = null
    private var pending: ByteArray = ByteArray(0)
    private var pendingOff = 0
    private var pendingLen = 0

    init { decoder.readMetadata(info) }

    override fun read(dst: ByteArray, maxFrames: Int): Int {
        val bpf = format.bytesPerFrame
        val want = minOf(maxFrames, dst.size / bpf) * bpf
        var written = 0
        while (written < want) {
            if (pendingOff >= pendingLen) {
                if (decoder.isEOF) break
                val frame = decoder.readNextFrame() ?: break
                pcm = decoder.decodeFrame(frame, pcm)
                pending = pcm!!.data
                pendingLen = pcm!!.len
                pendingOff = 0
            }
            val n = minOf(want - written, pendingLen - pendingOff)
            System.arraycopy(pending, pendingOff, dst, written, n)
            pendingOff += n
            written += n
        }
        return written / bpf
    }

    override fun close() = input.close()
}
