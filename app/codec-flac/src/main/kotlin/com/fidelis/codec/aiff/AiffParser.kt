package com.fidelis.codec.aiff

import com.fidelis.codec.dsd.Id3
import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.Picture
import com.fidelis.codec.pcm.CanonicalPcm
import com.fidelis.codec.pcm.ChannelDescription
import com.fidelis.codec.pcm.ChannelDescriptions
import com.fidelis.codec.pcm.ChunkReader
import com.fidelis.codec.pcm.IdentityLayout
import com.fidelis.codec.pcm.PcmContainerDecoder
import com.fidelis.codec.pcm.PcmFormatException
import com.fidelis.codec.pcm.PcmLayoutSpec
import com.fidelis.codec.pcm.be16
import com.fidelis.codec.pcm.be32
import com.fidelis.codec.pcm.id
import java.math.BigDecimal
import java.math.BigInteger

data class AiffChunk(val id: String, val headerOffset: Long, val dataOffset: Long, val size: Long)

class AiffStructure(val form: String, val chunks: List<AiffChunk>, val spec: PcmLayoutSpec, val compression: String)

/**
 * Strict AIFF/AIFC parser. Sizes are 32-bit big-endian; chunks are padded to even length.
 * AIFC `NONE` (big-endian) and `sowt` (little-endian) are decoded; other compression is refused.
 * Samples are left-justified in whole bytes (AIFF spec): padding is removed by the decoder.
 */
object AiffParser {
    const val MAX_RATE = 3_072_000
    private val SINGLETONS = setOf("COMM", "SSND", "CHAN", "NAME", "AUTH", "(c) ", "ID3 ", "id3 ", "COMT")

    // CoreAudio layout tags: (id << 16) | channel count
    const val TAG_DESCRIPTIONS = 0L
    const val TAG_BITMAP = 0x10000L
    private val MAPPED = mapOf(
        0x640001L to IdentityLayout.FC,                                                    // Mono
        0x650002L to (IdentityLayout.FL or IdentityLayout.FR),                             // Stereo
        0x6C0004L to (IdentityLayout.FL or IdentityLayout.FR or IdentityLayout.BL or IdentityLayout.BR), // Quadraphonic
        0x790006L to 0x3FL,                                                                // MPEG_5_1_A: L R C LFE Ls Rs
        0x800008L to 0x63FL,                                                               // MPEG_7_1_C
    )

    fun parse(src: ByteSource): AiffStructure {
        val r = ChunkReader(src)
        val head = r.exact(0, 12, "FORM header")
        if (head.id(0) != "FORM") throw PcmFormatException("not an IFF FORM")
        val form = head.id(8)
        if (form != "AIFF" && form != "AIFC") throw PcmFormatException("not an AIFF file")
        val formSize = head.be32(4)
        val problems = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        if (formSize + 8 != r.length) warnings += "FORM size (${formSize + 8}) differs from the file length (${r.length})"

        val chunks = mutableListOf<AiffChunk>()
        val seen = mutableSetOf<String>()
        var pos = 12L
        while (pos + 8 <= r.length) {
            val h = r.exact(pos, 8, "chunk header")
            val id = h.id(0); val size = h.be32(4)
            if (id in SINGLETONS && !seen.add(id)) throw PcmFormatException("duplicate '$id' chunk")
            chunks += AiffChunk(id, pos, pos + 8, size)
            val end = Math.addExact(pos + 8, size)
            if (end > r.length) {
                if (id != "SSND") problems += "chunk '$id' extends past the end of the file"
                break
            }
            pos = end + (size and 1)
        }

        val comm = chunks.firstOrNull { it.id == "COMM" } ?: throw PcmFormatException("no COMM chunk")
        val cb = r.exact(comm.dataOffset, minOf(comm.size, 256L).toInt(), "COMM chunk")
        val minComm = if (form == "AIFC") 22 else 18
        if (cb.size < minComm) throw PcmFormatException("COMM chunk is too short")
        val ch = cb.be16(0)
        val frames = cb.be32(2)
        val bits = cb.be16(6)
        val rate = extendedRate(cb, 8)
        if (ch == 0 || ch > 32767) throw PcmFormatException("$ch channels")
        if (ch > CanonicalPcm.MAX_CHANNELS) throw PcmFormatException("$ch channels (at most ${CanonicalPcm.MAX_CHANNELS})")
        if (bits !in 1..32) throw PcmFormatException("$bits-bit samples")
        val compression = if (form == "AIFC") cb.id(18) else "NONE"
        val littleEndian = when (compression) {
            "NONE" -> false
            "sowt" -> true
            else -> throw PcmFormatException("AIFC compression '$compression' is not supported")
        }
        val container = 8 * ((bits + 7) / 8)
        val blockAlign = ch.toLong() * (container / 8)

        val ssnd = chunks.firstOrNull { it.id == "SSND" }
        val dataOffset: Long; val dataBytes: Long; val available: Long
        if (ssnd == null) {
            if (frames != 0L) problems += "no SSND chunk but COMM declares $frames frames"
            dataOffset = r.length; dataBytes = 0; available = 0
        } else {
            if (ssnd.size < 8) throw PcmFormatException("SSND chunk is too short")
            val sh = r.exact(ssnd.dataOffset, 8, "SSND header")
            val offset = sh.be32(0); val blockSize = sh.be32(4)
            if (blockSize != 0L) throw PcmFormatException("SSND block size $blockSize is not supported (must be 0)")
            if (8 + offset > ssnd.size) throw PcmFormatException("SSND offset $offset exceeds the chunk")
            dataOffset = ssnd.dataOffset + 8 + offset
            dataBytes = ssnd.size - 8 - offset
            available = minOf(dataBytes, r.length - dataOffset).coerceAtLeast(0)
            if (available < dataBytes) problems += "sound data is truncated: $available of $dataBytes bytes present"
        }
        val expected = Math.multiplyExact(frames, blockAlign)
        if (dataBytes % blockAlign != 0L) problems += "sound data is not a whole number of frames"
        if (dataBytes < expected) problems += "sound data holds fewer frames than COMM declares ($frames)"
        if (dataBytes > expected) problems += "sound data holds more bytes than COMM's $frames frames"
        val playable = minOf(frames, available / blockAlign)

        val chan = chunks.firstOrNull { it.id == "CHAN" }?.let { readChan(r, it, ch) }
        val layout = chan?.first ?: IdentityLayout.conventional(ch)
        val source = chan?.second ?: "conventional"

        val tags = linkedMapOf<String, MutableList<String>>()
        val pics = mutableListOf<Picture>()
        fun text(id: String, key: String) = chunks.firstOrNull { it.id == id }?.takeIf { it.size <= 65536 }?.let { c ->
            val s = String(r.bytes(c.dataOffset, c.size.toInt()), Charsets.ISO_8859_1).trimEnd('\u0000').trim()
            if (s.isNotEmpty()) tags.getOrPut(key) { mutableListOf() } += s
        }
        text("NAME", "TITLE"); text("AUTH", "ARTIST"); text("(c) ", "COPYRIGHT")
        chunks.filter { it.id == "ANNO" && it.size <= 65536 }.forEach { c ->
            val s = String(r.bytes(c.dataOffset, c.size.toInt()), Charsets.ISO_8859_1).trimEnd('\u0000').trim()
            if (s.isNotEmpty()) tags.getOrPut("COMMENT") { mutableListOf() } += s
        }
        chunks.firstOrNull { it.id == "COMT" && it.size <= 65536 }?.let { c -> readComt(r.bytes(c.dataOffset, c.size.toInt()), tags) }
        chunks.firstOrNull { it.id == "ID3 " || it.id == "id3 " }?.let { c ->
            if (c.size in 10..(64L shl 20)) Id3.parse(r.bytes(c.dataOffset, c.size.toInt()))?.let { t ->
                t.tags.forEach { (k, v) -> tags[k] = v.toMutableList() }
                pics += t.pictures
            }
        }

        val spec = PcmLayoutSpec(
            codec = "AIFF", dataOffset = dataOffset, playableFrames = playable, declaredFrames = frames,
            channels = ch, sampleRate = rate, containerBits = container, validBits = bits,
            bigEndian = !littleEndian, unsigned8 = false, layout = layout, sourceLayout = source,
            tags = tags, pictures = pics, problems = problems, warnings = warnings,
        )
        return AiffStructure(form, chunks, spec, compression)
    }

    /** The 80-bit IEEE extended rate; accepted only if it is exactly an integer in 1..[MAX_RATE]. */
    fun extendedRate(b: ByteArray, o: Int): Int {
        val se = b.be16(o)
        val sign = se and 0x8000 != 0
        val exp = se and 0x7FFF
        var mant = BigInteger.ZERO
        for (i in 0 until 8) mant = mant.shiftLeft(8).or(BigInteger.valueOf((b[o + 2 + i].toLong() and 0xFF)))
        if (exp == 0x7FFF) throw PcmFormatException("sample rate is infinite or NaN")
        if (sign || mant.signum() == 0) throw PcmFormatException("sample rate must be positive")
        val shift = exp - 16383 - 63
        val value = if (shift >= 0) BigDecimal(mant.shiftLeft(minOf(shift, 64))) else BigDecimal(mant).divide(BigDecimal(BigInteger.ONE.shiftLeft(-shift)))
        val exact = try { value.toBigIntegerExact() } catch (e: ArithmeticException) {
            throw PcmFormatException("sample rate $value is not an integer")
        }
        if (exact > BigInteger.valueOf(MAX_RATE.toLong())) throw PcmFormatException("sample rate $exact is implausible")
        return exact.toInt()
    }

    private fun readChan(r: ChunkReader, c: AiffChunk, channels: Int): Pair<IdentityLayout, String> {
        if (c.size < 12) throw PcmFormatException("CHAN chunk is too short")
        val b = r.exact(c.dataOffset, minOf(c.size, 12L + 20L * CanonicalPcm.MAX_CHANNELS).toInt(), "CHAN chunk")
        val tag = b.be32(0); val bitmap = b.be32(4); val n = b.be32(8)
        if (n > CanonicalPcm.MAX_CHANNELS) throw PcmFormatException("CHAN declares $n descriptions")
        if (c.size != 12 + 20 * n) throw PcmFormatException("CHAN size ${c.size} does not match $n descriptions")
        val raw = "CHAN tag 0x%x bitmap 0x%x".format(tag, bitmap)
        return when (tag) {
            TAG_DESCRIPTIONS -> {
                if (n != channels.toLong()) throw PcmFormatException("CHAN has $n descriptions for $channels channels")
                val list = (0 until n.toInt()).map { i ->
                    val o = 12 + 20 * i
                    ChannelDescription(b.be32(o), b.be32(o + 4),
                        java.lang.Float.intBitsToFloat(b.be32(o + 8).toInt()),
                        java.lang.Float.intBitsToFloat(b.be32(o + 12).toInt()),
                        java.lang.Float.intBitsToFloat(b.be32(o + 16).toInt()))
                }
                val diag = CanonicalPcm.hex(b.copyOfRange(12, minOf(b.size, 12 + 4096)))
                ChannelDescriptions.layout(list) to "$raw descriptions $diag"
            }
            TAG_BITMAP -> {
                if (n != 0L) throw PcmFormatException("CHAN bitmap layout must have no descriptions")
                if (bitmap == 0L) throw PcmFormatException("CHAN bitmap is empty")
                IdentityLayout.checkMask(bitmap, channels)
                IdentityLayout.mask(bitmap) to raw
            }
            else -> {
                if (n != 0L) throw PcmFormatException("CHAN layout tag must have no descriptions")
                if ((tag and 0xFFFF) != channels.toLong()) throw PcmFormatException("CHAN tag is for ${tag and 0xFFFF} channels, file has $channels")
                val mask = MAPPED[tag]
                if (mask != null) { IdentityLayout.checkMask(mask, channels); IdentityLayout.mask(mask) to raw }
                else IdentityLayout.tag(tag) to raw
            }
        }
    }

    private fun readComt(b: ByteArray, out: MutableMap<String, MutableList<String>>) {
        if (b.size < 2) return
        var p = 2
        repeat(b.be16(0)) {
            if (p + 8 > b.size) return
            val count = b.be16(p + 6)
            if (p + 8 + count > b.size) return
            val s = String(b, p + 8, count, Charsets.ISO_8859_1).trim()
            if (s.isNotEmpty()) out.getOrPut("COMMENT") { mutableListOf() } += s
            p += 8 + count + (count and 1)
        }
    }
}

class AiffDecoder(src: ByteSource, val structure: AiffStructure = AiffParser.parse(src)) : PcmContainerDecoder(src, structure.spec)
