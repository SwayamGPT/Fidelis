package com.fidelis.codec.flac

/**
 * MSB-first bit reader over a windowed buffer of a [ByteSource]. Byte positions are absolute
 * file offsets, so frame CRCs can be computed over the exact bytes of a frame.
 */
internal class BitReader(private val src: ByteSource, private val window: Int = 1 shl 22) {
    private var buf = ByteArray(window)
    /** Absolute file offset of buf[0]. */
    private var bufStart = 0L
    private var bufLen = 0
    /** Read position inside buf, in bytes, plus [bitPos] bits (0..7) into that byte. */
    private var pos = 0
    private var bitPos = 0

    /** Absolute offset that must stay buffered (start of the current frame), or -1. */
    var mark: Long = -1

    val bytePosition: Long get() = bufStart + pos
    val isByteAligned: Boolean get() = bitPos == 0

    fun seek(absolute: Long) {
        if (absolute >= bufStart && absolute <= bufStart + bufLen) {
            pos = (absolute - bufStart).toInt(); bitPos = 0; return
        }
        bufStart = absolute; bufLen = 0; pos = 0; bitPos = 0
    }

    /** Makes sure at least [n] bytes from the current position are buffered (fewer only at EOF). Returns available. */
    fun ensure(n: Int): Int {
        if (bufLen - pos >= n) return bufLen - pos
        // Compact, keeping the unread tail and everything from the mark (for frame CRCs).
        val keep = if (mark in bufStart..(bufStart + pos)) (mark - bufStart).toInt() else pos
        if (keep > 0) {
            System.arraycopy(buf, keep, buf, 0, bufLen - keep)
            bufStart += keep; bufLen -= keep; pos -= keep
        }
        if (pos + n > buf.size) buf = buf.copyOf(maxOf(pos + n, buf.size * 2))
        while (bufLen < n) {
            val r = src.read(bufStart + bufLen, buf, bufLen, buf.size - bufLen)
            if (r <= 0) break
            bufLen += r
        }
        return bufLen - pos
    }

    private fun need(bytes: Int) {
        if (bufLen - pos < bytes && ensure(bytes) < bytes) throw java.io.EOFException("unexpected end of FLAC data")
    }

    fun readBit(): Int {
        need(1)
        val v = (buf[pos].toInt() shr (7 - bitPos)) and 1
        if (++bitPos == 8) { bitPos = 0; pos++ }
        return v
    }

    /** Reads [n] (0..32) bits as an unsigned value. */
    fun readUInt(n: Int): Long {
        if (n == 0) return 0
        need((bitPos + n + 7) / 8)
        var v = 0L
        var left = n
        while (left > 0) {
            val avail = 8 - bitPos
            val take = minOf(avail, left)
            val b = buf[pos].toInt() and 0xFF
            val bits = (b shr (avail - take)) and ((1 shl take) - 1)
            v = (v shl take) or bits.toLong()
            left -= take
            bitPos += take
            if (bitPos == 8) { bitPos = 0; pos++ }
        }
        return v
    }

    fun readInt(n: Int): Int = readUInt(n).toInt()

    /** Two's-complement signed value of [n] bits. */
    fun readSigned(n: Int): Long {
        if (n == 0) return 0
        val u = readUInt(n)
        return (u shl (64 - n)) shr (64 - n)
    }

    /** Number of 0 bits before the next 1 bit (the 1 is consumed). */
    fun readUnary(): Int {
        var count = 0
        while (true) {
            need(1)
            val b = (buf[pos].toInt() shl bitPos) and 0xFF
            if (b != 0) {
                val lz = Integer.numberOfLeadingZeros(b) - 24
                count += lz
                bitPos += lz + 1
                if (bitPos >= 8) { bitPos -= 8; pos++ }
                return count
            }
            count += 8 - bitPos
            bitPos = 0; pos++
        }
    }

    /**
     * Decodes [count] Rice-coded signed values with parameter [k] into [out] starting at [off].
     * The hot loop of FLAC decoding.
     */
    fun readRiceBlock(out: IntArray, off: Int, count: Int, k: Int) {
        for (i in 0 until count) {
            val q = readUnary()
            val u = (q.toLong() shl k) or readUInt(k)
            out[off + i] = ((u ushr 1) xor -(u and 1)).toInt()
        }
    }

    fun alignToByte() { if (bitPos != 0) { bitPos = 0; pos++ } }

    /** Copies already-read bytes [from, to) (absolute offsets, must still be buffered) for CRC. */
    fun crc8(from: Long, to: Long): Int {
        var c = 0
        for (p in from until to) c = Crc.CRC8[(c xor (buf[(p - bufStart).toInt()].toInt() and 0xFF))]
        return c
    }

    fun crc16(from: Long, to: Long): Int {
        var c = 0
        for (p in from until to) c = ((c shl 8) xor Crc.CRC16[((c ushr 8) xor (buf[(p - bufStart).toInt()].toInt() and 0xFF))]) and 0xFFFF
        return c
    }

    fun isBuffered(absolute: Long) = absolute >= bufStart && absolute <= bufStart + bufLen

    /** Raw byte at absolute offset (must be buffered). */
    fun byteAt(absolute: Long): Int = buf[(absolute - bufStart).toInt()].toInt() and 0xFF

    fun readBytes(n: Int): ByteArray {
        check(isByteAligned)
        need(n)
        val out = buf.copyOfRange(pos, pos + n)
        pos += n
        return out
    }

    fun skipBytes(n: Long) { check(isByteAligned); seek(bytePosition + n) }
}

internal object Crc {
    val CRC8 = IntArray(256) { i ->
        var c = i
        repeat(8) { c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF }
        c
    }
    val CRC16 = IntArray(256) { i ->
        var c = i shl 8
        repeat(8) { c = if (c and 0x8000 != 0) ((c shl 1) xor 0x8005) and 0xFFFF else (c shl 1) and 0xFFFF }
        c
    }
}
