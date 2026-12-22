package com.fidelis.codec.dsd

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.FlacFormatException

/**
 * Raw DSD from a DSF or DFF file: per channel, a stream of bits at [dsdRate], read as bytes with
 * the OLDEST bit in the MSB (DSF stores LSB first and is reversed here).
 */
class DsdSource(private val src: ByteSource) {
    val kind: String
    val dsdRate: Int
    val channels: Int
    /** Bits per channel. */
    val totalBits: Long
    val tags: Map<String, List<String>>
    val pictures: List<com.fidelis.codec.flac.Picture>
    private val dataStart: Long
    private val blockPerChannel: Int    // DSF: 4096; DFF: 1 (byte-interleaved)
    private val lsbFirst: Boolean

    private fun bytes(pos: Long, n: Int): ByteArray {
        val b = ByteArray(n); var got = 0
        while (got < n) { val r = src.read(pos + got, b, got, n - got); if (r <= 0) break; got += r }
        if (got < n) throw FlacFormatException("truncated DSD file")
        return b
    }
    private fun le(b: ByteArray, o: Int, n: Int): Long { var v = 0L; for (i in n - 1 downTo 0) v = (v shl 8) or (b[o + i].toLong() and 0xFF); return v }
    private fun be(b: ByteArray, o: Int, n: Int): Long { var v = 0L; for (i in 0 until n) v = (v shl 8) or (b[o + i].toLong() and 0xFF); return v }
    private fun id(b: ByteArray, o: Int) = String(b, o, 4, Charsets.ISO_8859_1)

    init {
        val head = bytes(0, 4)
        when (id(head, 0)) {
            "DSD " -> {
                kind = "DSF"
                val h = bytes(0, 28)
                val meta = le(h, 20, 8)
                val fmt = bytes(28, 52)
                if (id(fmt, 0) != "fmt ") throw FlacFormatException("DSF: no fmt chunk")
                val fmtSize = le(fmt, 4, 8)
                if (le(fmt, 16, 4) != 0L) throw FlacFormatException("DSF: only raw DSD is supported")
                channels = le(fmt, 24, 4).toInt()
                dsdRate = le(fmt, 28, 4).toInt()
                lsbFirst = le(fmt, 32, 4) == 1L
                totalBits = le(fmt, 36, 8)
                blockPerChannel = le(fmt, 44, 4).toInt()
                val dataHdr = 28 + fmtSize
                val d = bytes(dataHdr, 12)
                if (id(d, 0) != "data") throw FlacFormatException("DSF: no data chunk")
                dataStart = dataHdr + 12
                val t = if (meta > 0) runCatching {
                    val head10 = bytes(meta, 10)
                    val size = ((head10[6].toInt() and 0x7F) shl 21) or ((head10[7].toInt() and 0x7F) shl 14) or ((head10[8].toInt() and 0x7F) shl 7) or (head10[9].toInt() and 0x7F)
                    Id3.parse(bytes(meta, 10 + size))
                }.getOrNull() else null
                tags = t?.tags.orEmpty(); pictures = t?.pictures.orEmpty()
            }
            "FRM8" -> {
                kind = "DFF"
                lsbFirst = false; blockPerChannel = 1
                val form = bytes(0, 16)
                if (id(form, 12) != "DSD ") throw FlacFormatException("DFF: not a DSD form")
                val formEnd = 12 + be(form, 4, 8)
                var p = 16L
                var rate = 0; var ch = 0; var start = -1L; var size = 0L; var comp = "DSD "
                val t = linkedMapOf<String, MutableList<String>>(); var pics = emptyList<com.fidelis.codec.flac.Picture>()
                while (p + 12 <= formEnd) {
                    val c = bytes(p, 12)
                    val cid = id(c, 0); val len = be(c, 4, 8); val body = p + 12
                    when (cid) {
                        "PROP" -> {
                            var q = body + 4
                            while (q + 12 <= body + len) {
                                val s = bytes(q, 12); val sid = id(s, 0); val sl = be(s, 4, 8); val sb = q + 12
                                when (sid) {
                                    "FS  " -> rate = be(bytes(sb, 4), 0, 4).toInt()
                                    "CHNL" -> ch = be(bytes(sb, 2), 0, 2).toInt()
                                    "CMPR" -> comp = id(bytes(sb, 4), 0)
                                }
                                q = sb + sl + (sl and 1)
                            }
                        }
                        "DSD " -> { start = body; size = len }
                        "DST " -> comp = "DST "
                        "DIIN" -> {
                            var q = body
                            while (q + 12 <= body + len) {
                                val s = bytes(q, 12); val sid = id(s, 0); val sl = be(s, 4, 8); val sb = q + 12
                                if ((sid == "DITI" || sid == "DIAR") && sl > 4) {
                                    val b = bytes(sb, sl.toInt()); val n = be(b, 0, 4).toInt().coerceAtMost(b.size - 4)
                                    t.getOrPut(if (sid == "DITI") "TITLE" else "ARTIST") { mutableListOf() } += String(b, 4, n, Charsets.UTF_8).trim()
                                }
                                q = sb + sl + (sl and 1)
                            }
                        }
                        "ID3 " -> runCatching { Id3.parse(bytes(body, len.toInt())) }.getOrNull()?.let { x ->
                            x.tags.forEach { (k, v) -> t[k] = v.toMutableList() }; pics = x.pictures
                        }
                    }
                    p = body + len + (len and 1)
                }
                if (comp != "DSD ") throw FlacFormatException("DFF: DST-compressed DSD is not supported")
                if (rate == 0 || ch == 0 || start < 0) throw FlacFormatException("DFF: missing FS, CHNL or DSD data")
                dsdRate = rate; channels = ch; dataStart = start; totalBits = size / ch * 8
                tags = t; pictures = pics
            }
            else -> throw FlacFormatException("not a DSF or DFF file")
        }
        if (channels !in 1..8 || dsdRate % 44100 != 0 || dsdRate < 2822400) throw FlacFormatException("unsupported DSD: $channels ch at $dsdRate Hz")
    }

    private val scratch = ByteArray(65536)

    /**
     * Reads [n] bytes per channel starting at byte [pos] of each channel's stream into
     * [dst][channel][0 until n], oldest bit in the MSB. Returns bytes per channel read (less at the end).
     */
    fun read(pos: Long, n: Int, dst: Array<ByteArray>): Int {
        val avail = (totalBits / 8 - pos).coerceAtLeast(0).coerceAtMost(n.toLong()).toInt()
        if (avail == 0) return 0
        if (blockPerChannel == 1) {
            // DFF: byte-interleaved.
            var done = 0
            while (done < avail) {
                val chunk = minOf(avail - done, scratch.size / channels)
                val raw = bytes(dataStart + (pos + done) * channels, chunk * channels)
                for (i in 0 until chunk) for (c in 0 until channels) dst[c][done + i] = raw[i * channels + c]
                done += chunk
            }
        } else {
            // DSF: blocks of blockPerChannel bytes per channel, channel after channel.
            val bs = blockPerChannel
            var done = 0
            while (done < avail) {
                val at = pos + done
                val block = at / bs; val off = (at % bs).toInt()
                val chunk = minOf(avail - done, bs - off)
                for (c in 0 until channels) {
                    val r = bytes(dataStart + block * bs * channels + c.toLong() * bs + off, chunk)
                    if (lsbFirst) for (i in 0 until chunk) dst[c][done + i] = REVERSE[r[i].toInt() and 0xFF]
                    else System.arraycopy(r, 0, dst[c], done, chunk)
                }
                done += chunk
            }
        }
        return avail
    }

    companion object {
        val REVERSE = ByteArray(256) { i -> (Integer.reverse(i) ushr 24).toByte() }
    }
}
