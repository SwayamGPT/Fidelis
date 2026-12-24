package com.fidelis.stream

/**
 * How many bytes from the start a decoder needs before it can open the file (spec C9: only what
 * decoding needs; trailing metadata never delays playback). Walks the container's own structure:
 * - FLAC: metadata blocks up to the last one, plus the first frame header;
 * - WAV/RF64/BW64 (RIFF): chunks up to the `data` chunk header (`ds64` comes before it);
 * - AIFF/AIFC (FORM): chunks up to `SSND` and its offset/blockSize fields;
 * - DSF: the `DSD `, `fmt ` and `data` chunk headers; DFF (FRM8): chunks up to `DSD `.
 *
 * [read] returns the bytes at an offset (only bytes already present are asked for). Returns the bytes
 * needed, or null when more of the prefix must arrive first. An unknown format needs [fallback] bytes.
 */
private typealias Get = (Long, Int) -> ByteArray?

object HeaderProbe {
    const val FRAME_MARGIN = 64L

    /**
     * The bytes needed before decoding can start, or null while more must arrive. Hostile structure
     * (a chunk or block that points before the start or past the end of the file) never waits for bytes
     * that cannot exist: it needs the whole file, and the decoder then reports the damage.
     */
    fun needed(available: Long, size: Long, fallback: Long, read: (offset: Long, len: Int) -> ByteArray): Long? {
        fun get(off: Long, len: Int): ByteArray? {
            if (off < 0 || off > size - len) throw Beyond
            return if (off + len <= available) read(off, len) else null
        }
        val magic = try { get(0, 4) } catch (_: Beyond) { return size.coerceAtLeast(0) } ?: return null
        val tag = String(magic, Charsets.ISO_8859_1)
        val result = try { when (tag) {
            "fLaC" -> flac(::get)
            "RIFF", "RF64", "BW64" -> riff(::get)
            "FORM" -> aiff(::get)
            "DSD " -> dsf(::get)
            "FRM8" -> dff(::get)
            else -> Need.Bytes(fallback)
        } } catch (_: Beyond) { Need.Bytes(size) }
        return when (result) {
            is Need.More -> null
            is Need.Bytes -> minOf(result.n, size)
        }
    }

    private object Beyond : RuntimeException() { private fun readResolve(): Any = Beyond; override fun fillInStackTrace() = this }

    private sealed interface Need { data object More : Need; data class Bytes(val n: Long) : Need }

    private fun u32le(b: ByteArray, i: Int = 0) = (b[i].toLong() and 0xff) or ((b[i + 1].toLong() and 0xff) shl 8) or ((b[i + 2].toLong() and 0xff) shl 16) or ((b[i + 3].toLong() and 0xff) shl 24)
    private fun u32be(b: ByteArray, i: Int = 0) = ((b[i].toLong() and 0xff) shl 24) or ((b[i + 1].toLong() and 0xff) shl 16) or ((b[i + 2].toLong() and 0xff) shl 8) or (b[i + 3].toLong() and 0xff)
    private fun u64le(b: ByteArray, i: Int = 0) = u32le(b, i) or (u32le(b, i + 4) shl 32)
    private fun u64be(b: ByteArray, i: Int = 0) = (u32be(b, i) shl 32) or u32be(b, i + 4)
    private fun id(b: ByteArray, i: Int = 0) = String(b, i, 4, Charsets.ISO_8859_1)

    private fun flac(get: Get): Need {
        var off = 4L
        repeat(1024) {
            val h = get(off, 4) ?: return Need.More
            val last = (h[0].toInt() and 0x80) != 0
            val len = ((h[1].toLong() and 0xff) shl 16) or ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
            off += 4 + len
            if (last) return Need.Bytes(off + FRAME_MARGIN)
        }
        return Need.Bytes(off)
    }

    private fun riff(get: Get): Need {
        var off = 12L
        repeat(4096) {
            val h = get(off, 8) ?: return Need.More
            if (id(h) == "data") return Need.Bytes(off + 8)
            val size = u32le(h, 4)
            off += 8 + size + (size and 1)
        }
        return Need.Bytes(off)
    }

    private fun aiff(get: Get): Need {
        var off = 12L
        repeat(4096) {
            val h = get(off, 8) ?: return Need.More
            if (id(h) == "SSND") return Need.Bytes(off + 16)
            val size = u32be(h, 4)
            off += 8 + size + (size and 1)
        }
        return Need.Bytes(off)
    }

    private fun dsf(get: Get): Need {
        // "DSD " chunk (28 bytes), "fmt " chunk (size at +4), then the "data" chunk header (12 bytes).
        val d = get(0, 12) ?: return Need.More
        var off = u64le(d, 4)
        val f = get(off, 12) ?: return Need.More
        if (id(f) != "fmt ") return Need.Bytes(off)
        off += u64le(f, 4)
        get(off, 12) ?: return Need.More
        return Need.Bytes(off + 12)
    }

    private fun dff(get: Get): Need {
        var off = 16L // FRM8 header (12) + form type "DSD " (4)
        repeat(4096) {
            val h = get(off, 12) ?: return Need.More
            if (id(h) == "DSD ") return Need.Bytes(off + 12)
            val size = u64be(h, 4)
            off += 12 + size + (size and 1)
        }
        return Need.Bytes(off)
    }
}
