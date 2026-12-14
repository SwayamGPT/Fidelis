package com.fidelis.soulseek

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Soulseek wire types (doc/SLSKPROTOCOL.md, "Packing"): little-endian integers, strings and byte
 * arrays prefixed by a uint32 length. Strings are UTF-8; text from old clients that is not valid
 * UTF-8 is read as Latin-1, as Nicotine+ does.
 */
class Writer {
    private val out = ByteArrayOutputStream()
    private val b8 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)

    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun bool(v: Boolean) = u8(if (v) 1 else 0)
    fun u16(v: Int) = apply { b8.clear(); b8.putShort(v.toShort()); out.write(b8.array(), 0, 2) }
    fun u32(v: Int) = apply { b8.clear(); b8.putInt(v); out.write(b8.array(), 0, 4) }
    fun u32(v: Long) = u32(v.toInt())
    fun u64(v: Long) = apply { b8.clear(); b8.putLong(v); out.write(b8.array(), 0, 8) }
    fun str(s: String) = bytes(s.toByteArray(Charsets.UTF_8))
    fun bytes(b: ByteArray) = apply { u32(b.size); out.write(b) }
    fun raw(b: ByteArray) = apply { out.write(b) }
    fun toByteArray(): ByteArray = out.toByteArray()
    val size get() = out.size()
}

class ProtocolException(message: String) : RuntimeException(message)

class Reader(private val buf: ByteArray, private var pos: Int = 0, private val end: Int = buf.size) {
    val remaining get() = end - pos
    private fun need(n: Int) { if (n < 0 || pos + n > end) throw ProtocolException("message truncated (need $n, have ${end - pos})") }
    fun u8(): Int { need(1); return buf[pos++].toInt() and 0xFF }
    fun bool(): Boolean = u8() != 0
    fun u16(): Int { need(2); val v = (buf[pos].toInt() and 0xFF) or ((buf[pos + 1].toInt() and 0xFF) shl 8); pos += 2; return v }
    fun i32(): Int { need(4); val v = ByteBuffer.wrap(buf, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int; pos += 4; return v }
    /** uint32 as a non-negative Long. */
    fun u32(): Long = i32().toLong() and 0xFFFF_FFFFL
    fun u64(): Long { need(8); val v = ByteBuffer.wrap(buf, pos, 8).order(ByteOrder.LITTLE_ENDIAN).long; pos += 8; return v }
    fun bytes(): ByteArray { val n = u32(); if (n > Int.MAX_VALUE) throw ProtocolException("length $n"); need(n.toInt()); return buf.copyOfRange(pos, pos + n.toInt()).also { pos += n.toInt() } }
    fun str(): String = decodeText(bytes())
    fun rest(): ByteArray = buf.copyOfRange(pos, end).also { pos = end }

    companion object {
        fun decodeText(b: ByteArray): String = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b)).toString()
        } catch (_: CharacterCodingException) { String(b, Charsets.ISO_8859_1) }
    }
}

object Frames {
    /** Hard cap for one message (a large shared-file list is a few MB compressed). */
    const val MAX_FRAME = 64 * 1024 * 1024

    /** Reads one length-prefixed frame (the length is not included in the result). */
    fun read(input: InputStream): ByteArray {
        val len = readExactly(input, 4).let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFF_FFFFL }
        if (len > MAX_FRAME) throw ProtocolException("frame of $len bytes")
        return readExactly(input, len.toInt())
    }

    fun write(out: OutputStream, body: ByteArray) {
        val all = ByteBuffer.allocate(4 + body.size).order(ByteOrder.LITTLE_ENDIAN).putInt(body.size).put(body).array()
        out.write(all); out.flush()
    }

    fun readExactly(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = input.read(b, off, n - off); if (r < 0) throw EOFException("connection closed"); off += r }
        return b
    }
}

object Zlib {
    fun compress(b: ByteArray): ByteArray {
        val d = Deflater(); d.setInput(b); d.finish()
        val out = ByteArrayOutputStream(); val tmp = ByteArray(64 * 1024)
        while (!d.finished()) out.write(tmp, 0, d.deflate(tmp))
        d.end(); return out.toByteArray()
    }

    fun decompress(b: ByteArray, limit: Int = Frames.MAX_FRAME): ByteArray {
        val i = Inflater(); i.setInput(b)
        val out = ByteArrayOutputStream(); val tmp = ByteArray(64 * 1024)
        try {
            while (!i.finished()) {
                val n = i.inflate(tmp)
                if (n == 0 && (i.needsInput() || i.needsDictionary())) throw ProtocolException("truncated zlib data")
                out.write(tmp, 0, n)
                if (out.size() > limit) throw ProtocolException("zlib data too large")
            }
        } catch (e: java.util.zip.DataFormatException) { throw ProtocolException("bad zlib data: ${e.message}") } finally { i.end() }
        return out.toByteArray()
    }
}

/** IPv4 addresses travel as a uint32 whose most significant byte is the first octet. */
object Ip {
    fun toText(v: Long): String = "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"
    fun toU32(text: String): Long = text.split('.').map { it.toLong() }.let { (a, b, c, d) -> (a shl 24) or (b shl 16) or (c shl 8) or d }
}
