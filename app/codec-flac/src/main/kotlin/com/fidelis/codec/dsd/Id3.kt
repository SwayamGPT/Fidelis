package com.fidelis.codec.dsd

import com.fidelis.codec.flac.Picture
import java.nio.charset.Charset

/** Minimal ID3v2.2/2.3/2.4 reader for DSF/DFF tags: text frames mapped to Vorbis keys, and APIC. */
object Id3 {
    data class Tags(val tags: Map<String, List<String>>, val pictures: List<Picture>)

    private val MAP = mapOf(
        "TIT2" to "TITLE", "TT2" to "TITLE", "TPE1" to "ARTIST", "TP1" to "ARTIST", "TALB" to "ALBUM", "TAL" to "ALBUM",
        "TPE2" to "ALBUMARTIST", "TP2" to "ALBUMARTIST", "TRCK" to "TRACKNUMBER", "TRK" to "TRACKNUMBER",
        "TPOS" to "DISCNUMBER", "TPA" to "DISCNUMBER", "TDRC" to "DATE", "TYER" to "DATE", "TYE" to "DATE",
        "TCON" to "GENRE", "TCO" to "GENRE", "TCOM" to "COMPOSER", "TCM" to "COMPOSER",
    )

    private fun syncsafe(b: ByteArray, o: Int) = ((b[o].toInt() and 0x7F) shl 21) or ((b[o + 1].toInt() and 0x7F) shl 14) or ((b[o + 2].toInt() and 0x7F) shl 7) or (b[o + 3].toInt() and 0x7F)
    private fun be(b: ByteArray, o: Int, n: Int): Int { var v = 0; for (i in 0 until n) v = (v shl 8) or (b[o + i].toInt() and 0xFF); return v }

    private fun text(b: ByteArray, from: Int, to: Int): String {
        if (from >= to) return ""
        val cs: Charset = when (b[from].toInt()) { 1 -> Charsets.UTF_16; 2 -> Charsets.UTF_16BE; 3 -> Charsets.UTF_8; else -> Charsets.ISO_8859_1 }
        return String(b, from + 1, to - from - 1, cs).trimEnd('\u0000').trim()
    }

    /** Parses a tag starting at [b] offset 0 ("ID3"). Malformed tags yield what was read so far. */
    fun parse(b: ByteArray): Tags? {
        if (b.size < 10 || b[0] != 'I'.code.toByte() || b[1] != 'D'.code.toByte() || b[2] != '3'.code.toByte()) return null
        val ver = b[3].toInt()
        val size = syncsafe(b, 6)
        val end = minOf(b.size, 10 + size)
        val out = linkedMapOf<String, MutableList<String>>()
        val pics = mutableListOf<Picture>()
        var p = 10
        if (b[5].toInt() and 0x40 != 0 && ver >= 3) p += if (ver == 4) syncsafe(b, 10) else be(b, 10, 4) + 4   // extended header
        val idLen = if (ver == 2) 3 else 4
        val hdr = if (ver == 2) 6 else 10
        while (p + hdr <= end) {
            val id = String(b, p, idLen, Charsets.ISO_8859_1)
            if (id[0] == '\u0000') break
            val len = when (ver) { 2 -> be(b, p + 3, 3); 4 -> syncsafe(b, p + 4); else -> be(b, p + 4, 4) }
            val from = p + hdr
            val to = from + len
            if (len < 0 || to > end) break
            when {
                id == "APIC" && len > 4 -> runCatching {
                    val enc = b[from].toInt()
                    var q = from + 1
                    val mimeEnd = (q until to).first { b[it].toInt() == 0 }
                    val mime = String(b, q, mimeEnd - q, Charsets.ISO_8859_1); q = mimeEnd + 1
                    val type = b[q].toInt() and 0xFF; q++
                    // description: terminated by 0 (or 00 00 for UTF-16)
                    q = if (enc == 1 || enc == 2) { var i = q; while (i + 1 < to && !(b[i].toInt() == 0 && b[i + 1].toInt() == 0)) i += 2; i + 2 } else (q until to).first { b[it].toInt() == 0 } + 1
                    pics += Picture(type, mime.ifBlank { "image/jpeg" }, "", 0, 0, b.copyOfRange(q, to))
                }
                id == "TXXX" -> {
                    val t = text(b, from, to)
                    val parts = t.split('\u0000').filter { it.isNotEmpty() }
                    if (parts.size >= 2) out.getOrPut(parts[0].uppercase()) { mutableListOf() } += parts[1]
                }
                else -> MAP[id]?.let { key ->
                    var v = text(b, from, to).replace('\u0000', '/')
                    if (key == "TRACKNUMBER" || key == "DISCNUMBER") v = v.substringBefore('/')
                    if (v.isNotEmpty()) out.getOrPut(key) { mutableListOf() } += v
                }
            }
            p = to
        }
        return Tags(out, pics)
    }
}
