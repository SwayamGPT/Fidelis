package com.fidelis.codec.flac

import java.security.MessageDigest

data class StreamInfo(
    val minBlockSize: Int,
    val maxBlockSize: Int,
    val minFrameSize: Int,
    val maxFrameSize: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    /** 0 = unknown. */
    val totalSamples: Long,
    /** All zeros = the encoder did not compute one. */
    val md5: ByteArray,
) {
    val md5Known: Boolean get() = md5.any { it.toInt() != 0 }
    val durationMs: Long get() = if (sampleRate == 0) 0 else totalSamples * 1000 / sampleRate
    /** Bytes per sample in the decoder's packed little-endian output: 2 for 16-bit, 3 for 24-bit. */
    val bytesPerSample: Int get() = (bitsPerSample + 7) / 8

    override fun equals(other: Any?) = other is StreamInfo && toString() == other.toString() && md5.contentEquals(other.md5)
    override fun hashCode() = toString().hashCode()
    override fun toString() = "StreamInfo(${bitsPerSample}bit/${sampleRate}Hz/${channels}ch, samples=$totalSamples, block=$minBlockSize..$maxBlockSize)"
}

data class SeekPoint(val sample: Long, val offset: Long, val frameSamples: Int)

/** Vorbis comments (tags). Keys upper-cased; multiple values allowed. */
data class VorbisComments(val vendor: String, val tags: Map<String, List<String>>) {
    fun first(key: String): String? = tags[key.uppercase()]?.firstOrNull()
}

/** Result of MD5 verification of the decoded audio against STREAMINFO. */
enum class Md5Status {
    /** Whole stream decoded from the start and the MD5 matched: the decode is bit-exact. */
    VERIFIED,
    MISMATCH,
    /** The file carries no MD5. */
    NOT_PRESENT,
    /** Not decoded completely from the start (seeked, or not finished yet). */
    INCOMPLETE,
}

/** One decoded frame: [samples][channel][i], valid for [blockSize] entries. Arrays are reused. */
class Frame(var channels: Int, var blockSize: Int, var firstSample: Long, val samples: Array<IntArray>) {
    /**
     * DoP only: CRC32C of the source DSD bytes this frame carries, in frame-then-channel order
     * (earlier byte, later byte), so the engine can check the payload it hands on. -1 = none.
     */
    var sourceCrc: Long = -1
}

private class FrameHeader(
    val blockSize: Int,
    val sampleRate: Int,
    val channelAssignment: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val firstSample: Long,
)

/**
 * Bit-exact FLAC decoder (RFC 9639), pure Kotlin. Checks every frame's CRC-8 header and CRC-16
 * footer and, when the stream is decoded from start to end, the STREAMINFO MD5 of the PCM.
 * Supports 4..24-bit audio, 1..8 channels, fixed and variable block sizes, seeking.
 */
class FlacDecoder(private val source: ByteSource) : TrackDecoder {
    override val capabilities = DecoderCapabilities(
        codec = "FLAC", decoder = "Fidelis FLAC (pure Kotlin, RFC 9639)", version = VERSION,
        seek = SeekCapability.SAMPLE_EXACT, integrity = IntegrityCapability.MD5_AND_FRAME_CRC,
        sampleFormat = "signed integer at the stream's bit depth",
        // Evidence: CorePipelineTest's golden SHA-256 tests run in CI on Linux (App: "Test, lint,
        // build debug APK"; Audio tests) and on Windows (App: "Windows player" job).
        crossPlatformDeterministic = true,
    )
    companion object { const val VERSION = "1.0" }

    private val br = BitReader(source)
    override val info: StreamInfo
    val seekTable: List<SeekPoint>
    override val comments: VorbisComments?
    override val pictures: List<Picture>
    /** Absolute offset of the first audio frame. */
    val audioStart: Long

    private var md5: MessageDigest? = MessageDigest.getInstance("MD5")
    private var md5Scratch = ByteArray(0)
    private var nextSample = 0L
    private var ended = false
    override var md5Status: Md5Status = Md5Status.INCOMPLETE; private set
    var framesDecoded = 0L; private set

    private val frame: Frame
    private val residual: IntArray

    init {
        br.ensure(4)
        if (br.readUInt(32) != 0x664C6143L) throw FlacFormatException("not a FLAC stream (no fLaC marker)")
        var si: StreamInfo? = null
        val seek = mutableListOf<SeekPoint>()
        var vc: VorbisComments? = null
        val pics = mutableListOf<Picture>()
        while (true) {
            val last = br.readBit() == 1
            val type = br.readInt(7)
            val len = br.readInt(24)
            val start = br.bytePosition
            when (type) {
                0 -> si = readStreamInfo()
                3 -> repeat(len / 18) {
                    val s = br.readUInt(32) shl 32 or br.readUInt(32)
                    val off = br.readUInt(32) shl 32 or br.readUInt(32)
                    val n = br.readInt(16)
                    if (s != -1L) seek += SeekPoint(s, off, n) // 0xFFFF.. = placeholder
                }
                4 -> vc = runCatching { readVorbisComments(br.readBytes(len)) }.getOrNull()
                6 -> runCatching { Picture.parse(br.readBytes(len)) }.getOrNull()?.let { pics += it }
            }
            br.seek(start + len)
            if (last) break
        }
        info = si ?: throw FlacFormatException("missing STREAMINFO")
        if (info.bitsPerSample !in 4..24) throw FlacFormatException("${info.bitsPerSample}-bit FLAC is not supported (4..24)")
        seekTable = seek
        comments = vc
        pictures = pics
        audioStart = br.bytePosition
        if (!info.md5Known) { md5 = null; md5Status = Md5Status.NOT_PRESENT }
        val maxBlock = maxOf(info.maxBlockSize, 16)
        frame = Frame(info.channels, 0, 0, Array(8) { IntArray(maxBlock) })
        residual = IntArray(maxBlock)
    }

    private fun readStreamInfo(): StreamInfo {
        val minB = br.readInt(16); val maxB = br.readInt(16)
        val minF = br.readInt(24); val maxF = br.readInt(24)
        val rate = br.readInt(20); val ch = br.readInt(3) + 1; val bps = br.readInt(5) + 1
        val total = br.readUInt(36)
        val md5 = ByteArray(16) { br.readInt(8).toByte() }
        return StreamInfo(minB, maxB, minF, maxF, rate, ch, bps, total, md5)
    }

    private fun readVorbisComments(b: ByteArray): VorbisComments {
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fun str(): String { val n = bb.int; val s = String(b, bb.position(), n, Charsets.UTF_8); bb.position(bb.position() + n); return s }
        val vendor = str()
        val count = bb.int
        val tags = linkedMapOf<String, MutableList<String>>()
        repeat(count) {
            val kv = str(); val i = kv.indexOf('=')
            if (i > 0) tags.getOrPut(kv.substring(0, i).uppercase()) { mutableListOf() } += kv.substring(i + 1)
        }
        return VorbisComments(vendor, tags)
    }

    // ------------------------------------------------------------------------------------------
    // Frames

    /** Decodes the next frame, or returns null at end of stream. The returned [Frame] is reused. */
    override fun decodeFrame(): Frame? {
        if (ended) return null
        if (br.ensure(2) < 2) return finish()
        val start = br.bytePosition
        br.mark = start
        br.ensure(maxOf(info.maxFrameSize, 1 shl 16) + 16)
        val h = readFrameHeader() ?: run {
            // Trailing garbage (e.g. ID3v1 tag) after the last frame ends the stream.
            if (info.totalSamples != 0L && nextSample >= info.totalSamples) return finish()
            throw FlacFormatException("lost frame sync at byte $start")
        }
        if (h.blockSize > frame.samples[0].size) throw FlacFormatException("block size ${h.blockSize} > STREAMINFO max ${info.maxBlockSize}")
        val n = h.blockSize
        for (c in 0 until h.channels) {
            // Side channels carry one extra bit.
            val extra = when (h.channelAssignment) {
                8 -> if (c == 1) 1 else 0
                9 -> if (c == 0) 1 else 0
                10 -> if (c == 1) 1 else 0
                else -> 0
            }
            readSubframe(frame.samples[c], n, h.bitsPerSample + extra)
        }
        br.alignToByte()
        val crcEnd = br.bytePosition
        val crc = br.readInt(16)
        if (br.crc16(start, crcEnd) != crc) throw FlacFormatException("frame CRC-16 mismatch at byte $start")
        br.mark = -1
        decorrelate(h, n)
        frame.channels = h.channels; frame.blockSize = n; frame.firstSample = h.firstSample
        nextSample = h.firstSample + n
        framesDecoded++
        md5?.let { updateMd5(it, n, h.channels) }
        return frame
    }

    private fun finish(): Frame? {
        ended = true
        md5?.let { md5Status = if (it.digest().contentEquals(info.md5)) Md5Status.VERIFIED else Md5Status.MISMATCH; md5 = null }
        return null
    }

    private fun readFrameHeader(): FrameHeader? {
        val start = br.bytePosition
        if (br.readUInt(15) != 0x7FFCL) return null // 1111 1111 1111 100 (sync + reserved 0)
        val variable = br.readBit() == 1
        val bsCode = br.readInt(4)
        val srCode = br.readInt(4)
        val chCode = br.readInt(4)
        val ssCode = br.readInt(3)
        if (br.readBit() != 0) return null
        val number = readUtf8Number() ?: return null
        val blockSize = when (bsCode) {
            0 -> return null
            1 -> 192
            in 2..5 -> 576 shl (bsCode - 2)
            6 -> br.readInt(8) + 1
            7 -> br.readInt(16) + 1
            else -> 256 shl (bsCode - 8)
        }
        val rate = when (srCode) {
            0 -> info.sampleRate
            1 -> 88200; 2 -> 176400; 3 -> 192000; 4 -> 8000; 5 -> 16000; 6 -> 22050; 7 -> 24000
            8 -> 32000; 9 -> 44100; 10 -> 48000; 11 -> 96000
            12 -> br.readInt(8) * 1000
            13 -> br.readInt(16)
            14 -> br.readInt(16) * 10
            else -> return null
        }
        val bps = when (ssCode) {
            0 -> info.bitsPerSample
            1 -> 8; 2 -> 12; 4 -> 16; 5 -> 20; 6 -> 24
            else -> return null
        }
        val channels = when {
            chCode <= 7 -> chCode + 1
            chCode <= 10 -> 2
            else -> return null
        }
        val end = br.bytePosition
        val crc = br.readInt(8)
        if (br.crc8(start, end) != crc) return null
        if (rate != info.sampleRate || bps != info.bitsPerSample || channels != info.channels) {
            throw FlacFormatException("frame format ${bps}bit/${rate}Hz/${channels}ch differs from STREAMINFO: unsupported")
        }
        val first = if (variable) number else number * info.minBlockSize
        return FrameHeader(blockSize, rate, chCode, channels, bps, first)
    }

    /** UTF-8-like coded frame/sample number (up to 36 bits). */
    private fun readUtf8Number(): Long? {
        val b0 = br.readInt(8)
        var v: Long
        val extra: Int
        when {
            b0 and 0x80 == 0 -> return b0.toLong()
            b0 and 0xE0 == 0xC0 -> { v = (b0 and 0x1F).toLong(); extra = 1 }
            b0 and 0xF0 == 0xE0 -> { v = (b0 and 0x0F).toLong(); extra = 2 }
            b0 and 0xF8 == 0xF0 -> { v = (b0 and 0x07).toLong(); extra = 3 }
            b0 and 0xFC == 0xF8 -> { v = (b0 and 0x03).toLong(); extra = 4 }
            b0 and 0xFE == 0xFC -> { v = (b0 and 0x01).toLong(); extra = 5 }
            b0 == 0xFE -> { v = 0; extra = 6 }
            else -> return null
        }
        repeat(extra) {
            val b = br.readInt(8)
            if (b and 0xC0 != 0x80) return null
            v = (v shl 6) or (b and 0x3F).toLong()
        }
        return v
    }

    // ------------------------------------------------------------------------------------------
    // Subframes

    private fun readSubframe(out: IntArray, n: Int, bps0: Int) {
        if (br.readBit() != 0) throw FlacFormatException("subframe padding bit set")
        val type = br.readInt(6)
        var wasted = 0
        if (br.readBit() == 1) wasted = br.readUnary() + 1
        val bps = bps0 - wasted
        when {
            type == 0 -> { val v = br.readSigned(bps).toInt(); java.util.Arrays.fill(out, 0, n, v) }
            type == 1 -> for (i in 0 until n) out[i] = br.readSigned(bps).toInt()
            type in 8..12 -> fixed(out, n, bps, type - 8)
            type >= 32 -> lpc(out, n, bps, type - 31)
            else -> throw FlacFormatException("reserved subframe type $type")
        }
        if (wasted > 0) for (i in 0 until n) out[i] = out[i] shl wasted
    }

    private fun fixed(out: IntArray, n: Int, bps: Int, order: Int) {
        for (i in 0 until order) out[i] = br.readSigned(bps).toInt()
        readResidual(n, order)
        val r = residual
        when (order) {
            0 -> System.arraycopy(r, 0, out, 0, n)
            1 -> for (i in 1 until n) out[i] = r[i - 1] + out[i - 1]
            2 -> for (i in 2 until n) out[i] = r[i - 2] + 2 * out[i - 1] - out[i - 2]
            3 -> for (i in 3 until n) out[i] = r[i - 3] + 3 * out[i - 1] - 3 * out[i - 2] + out[i - 3]
            4 -> for (i in 4 until n) out[i] = r[i - 4] + 4 * out[i - 1] - 6 * out[i - 2] + 4 * out[i - 3] - out[i - 4]
        }
    }

    private fun lpc(out: IntArray, n: Int, bps: Int, order: Int) {
        for (i in 0 until order) out[i] = br.readSigned(bps).toInt()
        val precision = br.readInt(4) + 1
        if (precision == 16) throw FlacFormatException("invalid LPC precision")
        val shift = br.readSigned(5).toInt()
        if (shift < 0) throw FlacFormatException("negative LPC shift")
        val coefs = IntArray(order) { br.readSigned(precision).toInt() }
        readResidual(n, order)
        val r = residual
        // 64-bit accumulation: 24-bit samples x 15-bit coefficients x 32 taps overflow 32 bits.
        for (i in order until n) {
            var sum = 0L
            for (j in 0 until order) sum += coefs[j].toLong() * out[i - 1 - j]
            out[i] = r[i - order] + (sum shr shift).toInt()
        }
    }

    private fun readResidual(n: Int, predictorOrder: Int) {
        val method = br.readInt(2)
        if (method > 1) throw FlacFormatException("reserved residual coding method")
        val paramBits = if (method == 0) 4 else 5
        val escape = (1 shl paramBits) - 1
        val partitionOrder = br.readInt(4)
        val partitions = 1 shl partitionOrder
        if (n % partitions != 0 || (n shr partitionOrder) < predictorOrder) throw FlacFormatException("invalid residual partition order")
        var k = 0
        for (p in 0 until partitions) {
            val count = if (p == 0) (n shr partitionOrder) - predictorOrder else n shr partitionOrder
            val param = br.readInt(paramBits)
            if (param == escape) {
                val bits = br.readInt(5)
                for (i in 0 until count) residual[k + i] = br.readSigned(bits).toInt()
            } else {
                br.readRiceBlock(residual, k, count, param)
            }
            k += count
        }
    }

    private fun decorrelate(h: FrameHeader, n: Int) {
        val a = frame.samples[0]
        val b = frame.samples[1]
        when (h.channelAssignment) {
            8 -> for (i in 0 until n) b[i] = a[i] - b[i]                  // left/side
            9 -> for (i in 0 until n) a[i] = a[i] + b[i]                  // side/right
            10 -> for (i in 0 until n) {                                  // mid/side
                val side = b[i]
                val mid = (a[i] shl 1) or (side and 1)
                a[i] = (mid + side) shr 1
                b[i] = (mid - side) shr 1
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Output

    private fun updateMd5(md: MessageDigest, n: Int, channels: Int) {
        val need = n * channels * info.bytesPerSample
        if (md5Scratch.size < need) md5Scratch = ByteArray(need)
        val len = interleave(frame, md5Scratch, 0, 0, n)
        md.update(md5Scratch, 0, len)
    }

    /**
     * Writes frames [from, from+count) of [f] interleaved, little-endian, signed, in
     * [StreamInfo.bytesPerSample] bytes per sample (the stream's own precision, unpadded).
     * Returns bytes written.
     */
    fun interleave(f: Frame, dst: ByteArray, dstOff: Int, from: Int, count: Int): Int {
        var p = dstOff
        val ch = f.channels
        when (info.bytesPerSample) {
            1 -> for (i in from until from + count) for (c in 0 until ch) dst[p++] = f.samples[c][i].toByte()
            2 -> for (i in from until from + count) for (c in 0 until ch) {
                val v = f.samples[c][i]; dst[p] = v.toByte(); dst[p + 1] = (v shr 8).toByte(); p += 2
            }
            3 -> for (i in from until from + count) for (c in 0 until ch) {
                val v = f.samples[c][i]; dst[p] = v.toByte(); dst[p + 1] = (v shr 8).toByte(); dst[p + 2] = (v shr 16).toByte(); p += 3
            }
        }
        return p - dstOff
    }

    // ------------------------------------------------------------------------------------------
    // Seeking

    /**
     * Positions the decoder so the next [decodeFrame] returns the frame containing [sample];
     * returns that frame's first sample (the caller drops `sample - returned` leading samples).
     * MD5 verification is abandoned once the decoder seeks anywhere but the start.
     */
    override fun seek(sample: Long): Long {
        val target = sample.coerceAtLeast(0)
        ended = false
        if (target == 0L) {
            br.seek(audioStart); nextSample = 0
            md5 = if (info.md5Known) MessageDigest.getInstance("MD5") else null
            md5Status = if (info.md5Known) Md5Status.INCOMPLETE else Md5Status.NOT_PRESENT
            return 0
        }
        md5 = null
        if (md5Status != Md5Status.NOT_PRESENT) md5Status = Md5Status.INCOMPLETE
        if (source is RemoteByteSource) return seekRemote(target)
        // Narrow the byte range with the seek table, then bisect on frame headers.
        var lo = audioStart
        var hi = source.length
        seekTable.lastOrNull { it.sample <= target }?.let { lo = audioStart + it.offset }
        seekTable.firstOrNull { it.sample > target }?.let { hi = audioStart + it.offset }
        var best = frameAt(lo) ?: throw FlacFormatException("no frame at seek start")
        while (hi - lo > 4096) {
            val mid = (lo + hi) / 2
            val f = frameAt(mid)
            if (f == null || f.second > target) hi = mid
            else { lo = f.first + 1; best = f }
        }
        // Walk forward frame by frame until the next frame would start after the target.
        var cur = best
        while (true) {
            val next = frameAt(cur.first + 1) ?: break
            if (next.second > target) break
            cur = next
        }
        br.seek(cur.first); nextSample = cur.second
        return cur.second
    }

    /**
     * Seeking over a network: no bisection (each probe would be a jump the transfer must chase). The
     * seek table, or else the average bitrate, gives a starting point a little before the target;
     * from there the frames are walked forward, which reads sequentially. If the estimate landed
     * after the target, it steps back (rare: VBR far from the average).
     */
    private fun seekRemote(target: Long): Long {
        val total = info.totalSamples.takeIf { it > 0 }
        val span = source.length - audioStart
        var margin = 64L * 1024
        val fromTable = seekTable.lastOrNull { it.sample <= target }?.let { audioStart + it.offset }
        repeat(6) {
            val estimate = fromTable ?: if (total == null) audioStart
                else (audioStart + span * target / total - margin).coerceIn(audioStart, maxOf(audioStart, source.length - 2))
            val first = frameAt(estimate)
            if (first == null || first.second > target) {
                if (estimate == audioStart) { br.seek(audioStart); nextSample = 0; return 0 }
                margin *= 4; return@repeat
            }
            var cur: Pair<Long, Long> = first
            while (true) {
                val next = frameAt(cur.first + 1) ?: break
                if (next.second > target) break
                cur = next
            }
            br.seek(cur.first); nextSample = cur.second
            return cur.second
        }
        br.seek(audioStart); nextSample = 0
        return 0
    }

    /** First valid frame header at or after [from]: (byte offset, first sample), or null. */
    private fun frameAt(from: Long): Pair<Long, Long>? {
        var p = from
        val end = source.length - 2
        while (p < end) {
            br.seek(p)
            if (br.ensure(32) < 2) return null
            val b0 = br.byteAt(p)
            val b1 = br.byteAt(p + 1)
            if (b0 == 0xFF && (b1 and 0xFE) == 0xF8) {
                val h = runCatching { readFrameHeader() }.getOrNull()
                if (h != null) return p to h.firstSample
            }
            p++
        }
        return null
    }

    override fun close() = source.close()
}
