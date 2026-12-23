package com.fidelis.codec.wav

import com.fidelis.codec.dsd.Id3
import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.Picture
import com.fidelis.codec.pcm.CanonicalPcm
import com.fidelis.codec.pcm.ChunkReader
import com.fidelis.codec.pcm.IdentityLayout
import com.fidelis.codec.pcm.PcmContainerDecoder
import com.fidelis.codec.pcm.PcmFormatException
import com.fidelis.codec.pcm.PcmLayoutSpec
import com.fidelis.codec.pcm.id
import com.fidelis.codec.pcm.le16
import com.fidelis.codec.pcm.le32
import com.fidelis.codec.pcm.le64

/** One chunk as found in the file, with its real (ds64-resolved) size. */
data class WavChunk(val id: String, val headerOffset: Long, val dataOffset: Long, val size: Long, val listType: String? = null)

/** The parsed structure, shared by the decoder and the tag writer. */
class WavStructure(
    /** "RIFF", "RF64" or "BW64". */
    val form: String,
    val chunks: List<WavChunk>,
    val spec: PcmLayoutSpec,
    val formatTag: Int,
)

/**
 * Strict RIFF/RF64/BW64 WAVE parser (EBU Tech 3306 for RF64/BW64). Sizes use checked 64-bit
 * arithmetic. Malformed structure throws [PcmFormatException]; truncation and frame-count problems
 * are recorded as [PcmLayoutSpec.problems] so the file stays playable up to the damage.
 */
object WavParser {
    const val SENTINEL = 0xFFFFFFFFL
    private const val PCM = 1
    private const val FLOAT = 3
    private const val EXTENSIBLE = 0xFFFE
    private val GUID_TAIL = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x10, 0x00, 0x80.toByte(), 0x00, 0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71)
    private val SINGLETONS = setOf("fmt ", "data", "ds64", "id3 ", "ID3 ")

    fun parse(src: ByteSource): WavStructure {
        val r = ChunkReader(src)
        val head = r.exact(0, 12, "WAVE header")
        val form = head.id(0)
        if (form == "RIFX") throw PcmFormatException("big-endian RIFX WAVE is not supported")
        if (form !in setOf("RIFF", "RF64", "BW64") || head.id(8) != "WAVE") throw PcmFormatException("not a WAVE file")
        val large = form != "RIFF"
        val riffField = head.le32(4)
        if (large && riffField != SENTINEL) throw PcmFormatException("$form header size must be 0xFFFFFFFF")

        val problems = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val chunks = mutableListOf<WavChunk>()
        var ds64: Ds64? = null
        var pos = 12L
        var first = true
        val seen = mutableSetOf<String>()
        var dataChunkCount = 0
        val sentinelIds = mutableListOf<String>()

        while (pos + 8 <= r.length) {
            val h = r.exact(pos, 8, "chunk header")
            val id = h.id(0)
            val field = h.le32(4)
            if (first && large && id != "ds64") throw PcmFormatException("$form must start with a ds64 chunk")
            if (!large && id == "ds64") throw PcmFormatException("ds64 chunk in a plain RIFF file")
            var size = field
            if (id == "ds64") {
                if (!first) throw PcmFormatException("ds64 must be the first chunk")
                ds64 = readDs64(r, pos + 8, field)
            } else if (large && field == SENTINEL) {
                size = if (id == "data" && dataChunkCount == 0) ds64!!.dataSize
                else {
                    if (id in sentinelIds) throw PcmFormatException("two '$id' chunks with sentinel sizes cannot both be described by ds64")
                    sentinelIds += id
                    ds64!!.table[id] ?: throw PcmFormatException("chunk '$id' has a sentinel size but no ds64 table entry")
                }
            } else if (large && id == "data" && dataChunkCount == 0 && field != ds64!!.dataSize) {
                throw PcmFormatException("data size field ($field) disagrees with ds64.dataSize (${ds64.dataSize})")
            }
            var listType: String? = null
            if (id == "LIST" && size >= 4) listType = r.bytes(pos + 8, 4).takeIf { it.size == 4 }?.id(0)
            val key = if (id == "LIST" && listType == "INFO") "LIST/INFO" else id
            if (key in SINGLETONS || key == "LIST/INFO") {
                if (!seen.add(key)) throw PcmFormatException("duplicate '$key' chunk")
            }
            if (id == "data") dataChunkCount++
            val dataOffset = pos + 8
            val end = Math.addExact(dataOffset, size)
            chunks += WavChunk(id, pos, dataOffset, size, listType)
            first = false
            if (end > r.length) {
                if (id == "data") problems += "audio data is truncated: ${r.length - dataOffset} of $size bytes present"
                else problems += "chunk '$id' extends past the end of the file"
                break
            }
            pos = Math.addExact(end, size and 1)          // word padding
        }
        if (pos < r.length && pos + 8 > r.length && r.length - pos > 1) warnings += "${r.length - pos} stray bytes after the last chunk"

        // RIFF size consistency (a mismatch alone is a warning: the chunk walk is authoritative)
        val riffSize = if (large) ds64!!.riffSize else riffField
        if (riffSize + 8 != r.length) warnings += "RIFF size (${riffSize + 8}) differs from the file length (${r.length})"

        val fmt = chunks.firstOrNull { it.id == "fmt " } ?: throw PcmFormatException("no fmt chunk")
        val data = chunks.firstOrNull { it.id == "data" } ?: throw PcmFormatException("no data chunk")
        val f = readFmt(r, fmt)

        val blockAlign = f.channels.toLong() * (f.container / 8)
        val available = minOf(data.size, r.length - data.dataOffset).coerceAtLeast(0)
        val wholeFrames = available / blockAlign
        if (data.size % blockAlign != 0L) problems += "audio data is not a whole number of frames (${data.size % blockAlign} extra bytes)"
        val declared = data.size / blockAlign
        if (large && ds64!!.sampleCount != 0L && ds64.sampleCount != declared) problems += "ds64 sample count (${ds64.sampleCount}) disagrees with the data size ($declared frames)"

        val tags = linkedMapOf<String, MutableList<String>>()
        val pics = mutableListOf<Picture>()
        chunks.firstOrNull { it.id == "LIST" && it.listType == "INFO" }?.let { readInfo(r, it, tags) }
        chunks.firstOrNull { it.id == "id3 " || it.id == "ID3 " }?.let { c ->
            if (c.size in 10..(64L shl 20)) Id3.parse(r.bytes(c.dataOffset, c.size.toInt()))?.let { t ->
                t.tags.forEach { (k, v) -> tags[k] = v.toMutableList() }       // ID3 wins
                pics += t.pictures
            }
        }

        val spec = PcmLayoutSpec(
            codec = "WAV", dataOffset = data.dataOffset, playableFrames = wholeFrames, declaredFrames = declared,
            channels = f.channels, sampleRate = f.rate, containerBits = f.container, validBits = f.valid,
            bigEndian = false, unsigned8 = f.container == 8, layout = f.layout, sourceLayout = f.sourceLayout,
            tags = tags, pictures = pics, problems = problems, warnings = warnings,
        )
        return WavStructure(form, chunks, spec, f.tag)
    }

    class Ds64(val riffSize: Long, val dataSize: Long, val sampleCount: Long, val table: Map<String, Long>)

    private fun readDs64(r: ChunkReader, at: Long, size: Long): Ds64 {
        if (size < 28 || size > (1L shl 20)) throw PcmFormatException("ds64 chunk size $size is invalid")
        val b = r.exact(at, size.toInt(), "ds64 chunk")
        val riff = b.le64(0); val data = b.le64(8); val count = b.le64(16)
        if (riff < 0 || data < 0 || count < 0) throw PcmFormatException("ds64 sizes overflow")
        val n = b.le32(24)
        if (28 + n * 12 > size) throw PcmFormatException("ds64 table ($n entries) does not fit its chunk")
        val table = linkedMapOf<String, Long>()
        for (i in 0 until n.toInt()) {
            val o = 28 + i * 12
            val id = b.id(o); val s = b.le64(o + 4)
            if (s < 0) throw PcmFormatException("ds64 table size overflows")
            if (table.put(id, s) != null) throw PcmFormatException("duplicate ds64 table entry for '$id'")
        }
        return Ds64(riff, data, count, table)
    }

    private class Fmt(val tag: Int, val channels: Int, val rate: Int, val container: Int, val valid: Int, val layout: IdentityLayout, val sourceLayout: String)

    private fun readFmt(r: ChunkReader, c: WavChunk): Fmt {
        if (c.size < 16) throw PcmFormatException("fmt chunk is too short (${c.size} bytes)")
        if (c.size > 1024) throw PcmFormatException("fmt chunk is implausibly large")
        val b = r.exact(c.dataOffset, c.size.toInt(), "fmt chunk")
        val tag = b.le16(0); val ch = b.le16(2); val rate = b.le32(4); val byteRate = b.le32(8)
        val blockAlign = b.le16(12); val bits = b.le16(14)
        if (ch == 0) throw PcmFormatException("zero channels")
        if (ch > CanonicalPcm.MAX_CHANNELS) throw PcmFormatException("$ch channels (at most ${CanonicalPcm.MAX_CHANNELS})")
        if (rate == 0L || rate > Int.MAX_VALUE) throw PcmFormatException("sample rate $rate")
        val cb = if (c.size >= 18) b.le16(16) else -1
        val container: Int; val valid: Int; val layout: IdentityLayout; val source: String
        when (tag) {
            FLOAT -> throw PcmFormatException("floating-point WAV is recognised but not supported")
            PCM -> {
                if (c.size != 16L && !(c.size >= 18 && cb == 0 && c.size == 18L)) throw PcmFormatException("bad cbSize for a PCM fmt chunk")
                if (bits !in 1..32) throw PcmFormatException("$bits bits per sample")
                container = 8 * ((bits + 7) / 8); valid = bits
                layout = IdentityLayout.conventional(ch); source = "conventional"
            }
            EXTENSIBLE -> {
                if (c.size < 40 || cb < 22) throw PcmFormatException("bad cbSize for WAVE_FORMAT_EXTENSIBLE")
                val v = b.le16(18); val mask = b.le32(20)
                val guidTag = b.le16(24); val guidRest = b.copyOfRange(26, 40)
                if (!guidRest.contentEquals(GUID_TAIL)) throw PcmFormatException("unknown WAVE subformat GUID")
                if (guidTag == FLOAT) throw PcmFormatException("floating-point WAV is recognised but not supported")
                if (guidTag != PCM) throw PcmFormatException("unsupported WAVE subformat $guidTag")
                if (bits !in setOf(8, 16, 24, 32)) throw PcmFormatException("extensible container of $bits bits")
                if (v < 1 || v > bits) throw PcmFormatException("valid bits $v for a $bits-bit container")
                IdentityLayout.checkMask(mask, ch)
                container = bits; valid = v
                layout = if (mask == 0L) IdentityLayout.UNSPECIFIED else IdentityLayout.mask(mask)
                source = "mask 0x%x".format(mask)
            }
            else -> throw PcmFormatException("unsupported WAVE format tag 0x%x".format(tag))
        }
        if (blockAlign != ch * (container / 8)) throw PcmFormatException("blockAlign $blockAlign does not match $ch × ${container / 8}")
        if (byteRate != rate * blockAlign) throw PcmFormatException("byteRate $byteRate does not match the rate and block size")
        return Fmt(tag, ch, rate.toInt(), container, valid, layout, source)
    }

    private val INFO = mapOf("INAM" to "TITLE", "IART" to "ARTIST", "IPRD" to "ALBUM", "ICMT" to "COMMENT", "ICRD" to "DATE",
        "IGNR" to "GENRE", "ITRK" to "TRACKNUMBER", "IPRT" to "TRACKNUMBER", "ICOP" to "COPYRIGHT", "ISFT" to "ENCODER")

    private fun readInfo(r: ChunkReader, c: WavChunk, out: MutableMap<String, MutableList<String>>) {
        if (c.size > (4L shl 20)) return
        val b = r.bytes(c.dataOffset, c.size.toInt())
        var p = 4
        while (p + 8 <= b.size) {
            val id = b.id(p); val n = b.le32(p + 4)
            if (n < 0 || p + 8 + n > b.size) break
            val key = INFO[id]
            if (key != null) {
                val s = String(b, p + 8, n.toInt(), Charsets.UTF_8).trimEnd('\u0000').trim()
                if (s.isNotEmpty()) out.getOrPut(key) { mutableListOf() } += s
            }
            p += 8 + n.toInt() + (n.toInt() and 1)
        }
    }
}

/** WAV for the player: a [PcmContainerDecoder] over the parsed structure. */
class WavDecoder(src: ByteSource, val structure: WavStructure = WavParser.parse(src)) : PcmContainerDecoder(src, structure.spec)
