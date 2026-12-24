package com.fidelis.analysis

/**
 * Integer PCM as stored (Canonical PCM v1 values: signed, right-aligned, [bits] valid bits), interleaved in
 * the file's channel order. The analysis never depends on a decoder implementation: the app adapts its
 * decoders to this.
 */
interface PcmInput : AutoCloseable {
    val sampleRate: Int
    val channels: Int
    val bits: Int
    /** Frames in the file, or -1 when unknown. */
    val totalFrames: Long
    /** Positions the next [read] at [frame]. */
    fun seek(frame: Long)
    /** Reads up to [frames] interleaved frames into [dst]; returns frames read, 0 at the end. */
    fun read(dst: IntArray, frames: Int): Int
    override fun close() {}
}

/** An in-memory [PcmInput] (tests, and small sources). */
class ArrayPcmInput(private val data: IntArray, override val sampleRate: Int, override val channels: Int, override val bits: Int) : PcmInput {
    override val totalFrames: Long get() = (data.size / channels).toLong()
    private var pos = 0L
    override fun seek(frame: Long) { pos = frame.coerceIn(0, totalFrames) }
    override fun read(dst: IntArray, frames: Int): Int {
        val n = minOf(frames.toLong(), totalFrames - pos).toInt()
        System.arraycopy(data, (pos * channels).toInt(), dst, 0, n * channels)
        pos += n
        return n
    }
}
