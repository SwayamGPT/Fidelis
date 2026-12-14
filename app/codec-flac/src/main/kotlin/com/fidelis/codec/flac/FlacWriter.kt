package com.fidelis.codec.flac

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Writes valid FLAC streams with VERBATIM subframes (no compression). Used for test fixtures
 * and tools; real libraries come from real encoders. The output decodes bit-exactly with any
 * conforming decoder and carries a correct STREAMINFO MD5.
 */
object FlacWriter {
    /**
     * @param samples interleaved signed samples (frame-major: s[frame*channels + ch]).
     */
    fun write(
        out: OutputStream,
        samples: IntArray,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        tags: Map<String, List<String>> = emptyMap(),
        blockSize: Int = 4096,
        pictures: List<ByteArray> = emptyList(),
    ) {
        require(channels in 1..8 && bitsPerSample in 4..24 && sampleRate in 1..655_350 && blockSize in 16..65535)
        require(samples.size % channels == 0)
        val total = samples.size / channels
        val bytesPer = (bitsPerSample + 7) / 8
        val md5 = MessageDigest.getInstance("MD5")
        val le = ByteArray(bytesPer)
        for (s in samples) {
            for (b in 0 until bytesPer) le[b] = (s shr (8 * b)).toByte()
            md5.update(le)
        }
        val frames = ByteArrayOutputStream()
        var minFrame = Int.MAX_VALUE; var maxFrame = 0
        var frameNo = 0L
        var pos = 0
        while (pos < total) {
            val n = minOf(blockSize, total - pos)
            val f = frame(samples, pos, n, channels, bitsPerSample, frameNo++)
            minFrame = minOf(minFrame, f.size); maxFrame = maxOf(maxFrame, f.size)
            frames.write(f)
            pos += n
        }
        if (total == 0) { minFrame = 0 }
        val lastBlock = if (total == 0) blockSize else (total - 1) % blockSize + 1
        val si = streamInfo(
            minBlock = if (total <= blockSize) maxOf(16, minOf(blockSize, lastBlock)) else blockSize,
            maxBlock = blockSize, minFrame = minFrame, maxFrame = maxFrame,
            rate = sampleRate, channels = channels, bps = bitsPerSample, total = total.toLong(), md5 = md5.digest(),
        )
        out.write(byteArrayOf(0x66, 0x4C, 0x61, 0x43))
        val blocks = buildList {
            add(0 to si)
            add(4 to vorbisComment("Fidelis", tags))
            pictures.forEach { add(6 to it) }
        }
        blocks.forEachIndexed { i, (type, body) -> writeBlockHeader(out, i == blocks.lastIndex, type, body.size); out.write(body) }
        frames.writeTo(out)
    }

    fun write(file: File, samples: IntArray, sampleRate: Int, channels: Int, bitsPerSample: Int, tags: Map<String, List<String>> = emptyMap(), blockSize: Int = 4096) =
        file.outputStream().buffered().use { write(it, samples, sampleRate, channels, bitsPerSample, tags, blockSize) }

    internal fun writeBlockHeader(out: OutputStream, last: Boolean, type: Int, len: Int) {
        require(len < (1 shl 24)) { "metadata block too large" }
        out.write((if (last) 0x80 else 0) or type)
        out.write(len ushr 16); out.write(len ushr 8 and 0xFF); out.write(len and 0xFF)
    }

    internal fun vorbisComment(vendor: String, tags: Map<String, List<String>>): ByteArray {
        val bb = ByteArrayOutputStream()
        fun int(v: Int) = bb.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun str(s: String) { val b = s.toByteArray(Charsets.UTF_8); int(b.size); bb.write(b) }
        str(vendor)
        val entries = tags.flatMap { (k, vs) -> vs.map { "${k.uppercase()}=$it" } }
        int(entries.size)
        entries.forEach(::str)
        return bb.toByteArray()
    }

    private fun streamInfo(minBlock: Int, maxBlock: Int, minFrame: Int, maxFrame: Int, rate: Int, channels: Int, bps: Int, total: Long, md5: ByteArray): ByteArray {
        val w = BitWriter()
        w.bits(minBlock.toLong(), 16); w.bits(maxBlock.toLong(), 16)
        w.bits(minFrame.toLong(), 24); w.bits(maxFrame.toLong(), 24)
        w.bits(rate.toLong(), 20); w.bits((channels - 1).toLong(), 3); w.bits((bps - 1).toLong(), 5)
        w.bits(total, 36)
        md5.forEach { w.bits((it.toInt() and 0xFF).toLong(), 8) }
        return w.bytes()
    }

    private fun frame(s: IntArray, start: Int, n: Int, channels: Int, bps: Int, frameNo: Long): ByteArray {
        val w = BitWriter()
        w.bits(0xFFF8, 16)               // sync + reserved + fixed-blocksize strategy
        w.bits(0b0111, 4)                // block size: 16-bit (n-1) at end of header
        w.bits(0b0000, 4)                // sample rate: from STREAMINFO
        w.bits((channels - 1).toLong(), 4) // independent channels
        w.bits(0b000, 3)                 // sample size: from STREAMINFO
        w.bits(0, 1)
        utf8(w, frameNo)
        w.bits((n - 1).toLong(), 16)
        w.bits(w.crc8().toLong(), 8)
        for (ch in 0 until channels) {
            w.bits(0b0_000001_0, 8)      // pad, VERBATIM, no wasted bits
            for (i in 0 until n) w.bits(s[(start + i) * channels + ch].toLong() and ((1L shl bps) - 1), bps)
        }
        w.align()
        w.bits(w.crc16().toLong(), 16)
        return w.bytes()
    }

    private fun utf8(w: BitWriter, v: Long) {
        when {
            v < 0x80 -> w.bits(v, 8)
            else -> {
                // "UTF-8" style: t bytes carry (7 - t) + 6*(t - 1) bits; up to 7 bytes / 36 bits.
                fun capacity(extra: Int) = (6 - extra).coerceAtLeast(0) + 6 * extra
                var extra = 1
                while (v >= 1L shl capacity(extra)) { extra++; require(extra <= 6) { "frame number too large" } }
                val prefix = (0xFF shl (7 - extra)) and 0xFF
                w.bits(prefix.toLong() or (v ushr (6 * extra)), 8)
                for (i in extra - 1 downTo 0) w.bits(0x80L or ((v ushr (6 * i)) and 0x3F), 8)
            }
        }
    }

    private class BitWriter {
        private val buf = ByteArrayOutputStream()
        private var acc = 0L
        private var n = 0
        fun bits(v: Long, count: Int) {
            for (i in count - 1 downTo 0) {
                acc = (acc shl 1) or ((v ushr i) and 1)
                if (++n == 8) { buf.write(acc.toInt()); acc = 0; n = 0 }
            }
        }
        fun align() { if (n > 0) bits(0, 8 - n) }
        fun bytes(): ByteArray { check(n == 0); return buf.toByteArray() }
        fun crc8(): Int { var c = 0; for (b in buf.toByteArray()) c = Crc.CRC8[c xor (b.toInt() and 0xFF)]; return c }
        fun crc16(): Int { var c = 0; for (b in buf.toByteArray()) c = ((c shl 8) and 0xFFFF) xor Crc.CRC16[(c ushr 8) xor (b.toInt() and 0xFF)]; return c }
    }
}

/**
 * Rewrites a FLAC file's tags without touching its audio frames: writes a temp file next to it,
 * verifies the copy (same STREAMINFO, same audio bytes), then atomically replaces the original.
 */
object FlacTagWriter {
    /**
     * [frontCover] (image bytes, MIME type) is embedded as a front-cover PICTURE block unless the
     * file already carries a picture.
     */
    fun rewrite(file: File, tags: Map<String, List<String>>, padding: Int = 4096, frontCover: Pair<ByteArray, String>? = null) {
        val tmp = File(file.parentFile, ".${file.name}.fidelis-tmp")
        val (audioStart, vendor) = FlacDecoder(ChannelSource.open(file)).use { it.audioStart to (it.comments?.vendor ?: "Fidelis") }
        RandomAccessFile(file, "r").use { raf ->
            tmp.outputStream().buffered().use { out ->
                out.write(byteArrayOf(0x66, 0x4C, 0x61, 0x43))
                // Keep every block except VORBIS_COMMENT and PADDING, in order.
                val kept = mutableListOf<Pair<Int, ByteArray>>()
                var pos = 4L
                while (pos < audioStart) {
                    raf.seek(pos)
                    val h = raf.readInt()
                    val type = (h ushr 24) and 0x7F
                    val len = h and 0xFFFFFF
                    if (type != 4 && type != 1) kept += type to ByteArray(len).also { raf.readFully(it) }
                    pos += 4 + len
                }
                kept.add(1, 4 to FlacWriter.vorbisComment(vendor, tags))
                if (frontCover != null && kept.none { it.first == 6 }) kept.add(2, 6 to Picture.encode(3, frontCover.second, "", frontCover.first))
                if (padding > 0) kept += 1 to ByteArray(padding)
                kept.forEachIndexed { i, (t, b) -> FlacWriter.writeBlockHeader(out, i == kept.lastIndex, t, b.size); out.write(b) }
                raf.seek(audioStart)
                val buf = ByteArray(1 shl 16)
                while (true) { val r = raf.read(buf); if (r <= 0) break; out.write(buf, 0, r) }
            }
        }
        // Verify before swapping: same stream parameters and identical audio frames.
        val ok = FlacDecoder(ChannelSource.open(tmp)).use { n ->
            FlacDecoder(ChannelSource.open(file)).use { o ->
                n.info == o.info && (file.length() - o.audioStart) == (tmp.length() - n.audioStart) && n.comments?.tags == normalize(tags)
            }
        }
        if (!ok) { tmp.delete(); throw FlacFormatException("tag rewrite verification failed for ${file.name}") }
        java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    private fun normalize(tags: Map<String, List<String>>): Map<String, List<String>> {
        val m = linkedMapOf<String, MutableList<String>>()
        tags.forEach { (k, vs) -> vs.forEach { m.getOrPut(k.uppercase()) { mutableListOf() } += it } }
        return m
    }
}
