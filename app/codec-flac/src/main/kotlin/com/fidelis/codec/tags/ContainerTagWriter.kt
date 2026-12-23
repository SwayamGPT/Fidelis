package com.fidelis.codec.tags

import com.fidelis.codec.aiff.AiffParser
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.flac.FlacFormatException
import com.fidelis.codec.pcm.PcmVerify
import com.fidelis.codec.wav.WavParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Callbacks at each durable step of a rewrite. Library edits record them in `tag_rewrites`;
 * acquisition staging uses [NONE] (its own `import_steps` journal owns the file).
 */
interface RewriteJournal {
    fun prepared(part: File) {}
    fun tempVerified(part: File, pcmSha256: String) {}
    fun replaced(file: File) {}

    companion object { val NONE = object : RewriteJournal {} }
}

class TagRewriteException(message: String) : Exception(message)

/**
 * Rewrites the metadata chunks of a WAV (RIFF/RF64/BW64) or AIFF/AIFC file. Every other chunk,
 * unknown ones included, is copied unchanged and in order; the sound data is copied byte for
 * byte. The result is written to `.part`, decoded completely, and replaces the original only if
 * its canonical `pcm_sha256` equals the original's and its tags read back as intended.
 *
 * Callers serialise rewrites (one `.part` at a time, the coordinator's tag permit).
 */
object ContainerTagWriter {
    /**
     * Sizes at or above this need RF64 (0xFFFFFFFF itself is reserved). Injectable only so tests can
     * exercise the switch on small files; the marker written is always [WavParser.SENTINEL].
     */
    internal var sentinel = WavParser.SENTINEL
    private const val MARKER = WavParser.SENTINEL

    fun partFile(file: File) = File(file.parentFile, ".${file.name}.fidelis-part")

    fun rewrite(file: File, tags: Map<String, List<String>>, frontCover: Pair<ByteArray, String>? = null, journal: RewriteJournal = RewriteJournal.NONE) {
        val original = verifyFile(file) ?: throw TagRewriteException("${file.name} is not intact; its tags are not rewritten")
        val part = partFile(file)
        part.delete()
        journal.prepared(part)
        try {
            val kind = ChannelSource.open(file).use { Decoders.sniff(it) }
            when (kind) {
                Decoders.Kind.WAV -> writeWav(file, part, tags, frontCover)
                Decoders.Kind.AIFF -> writeAiff(file, part, tags, frontCover)
                else -> throw TagRewriteException("${file.name} is not WAV or AIFF")
            }
            val rewritten = verifyFile(part) ?: throw TagRewriteException("the rewritten file does not verify")
            if (rewritten.first != original.first) throw TagRewriteException("the rewritten audio differs from the original")
            val readBack = ChannelSource.open(part).use { s -> Decoders.open(s).use { it.comments?.tags ?: emptyMap() } }
            if (!tagsMatch(normalize(tags), readBack)) throw TagRewriteException("the rewritten tags do not read back as intended")
            journal.tempVerified(part, original.first)
            Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            journal.replaced(file)
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }

    /** True when [f]'s tags already read back as [tags] (used to recognise a completed rewrite after a crash). */
    fun tagsApplied(f: File, tags: Map<String, List<String>>): Boolean = try {
        val got = ChannelSource.open(f).use { s -> Decoders.open(s).use { it.comments?.tags ?: emptyMap() } }
        tagsMatch(normalize(tags), got)
    } catch (e: Exception) { false }

    /** The canonical `pcm_sha256` of a complete, clean file, or null. */
    fun pcmSha256(f: File): String? = verifyFile(f)?.first

    /** (pcm_sha256, verified) for a complete, clean file; null otherwise. */
    private fun verifyFile(f: File): Pair<String, Boolean>? = try {
        ChannelSource.open(f).use { s -> Decoders.open(s).use { d -> PcmVerify.verify(d).pcmIdentity?.let { it.sha256Hex to true } } }
    } catch (e: FlacFormatException) { null }

    internal fun normalize(tags: Map<String, List<String>>): Map<String, List<String>> {
        val m = linkedMapOf<String, MutableList<String>>()
        tags.forEach { (k, vs) -> vs.filter { it.isNotBlank() }.forEach { m.getOrPut(k.uppercase()) { mutableListOf() } += it.trim() } }
        return m
    }

    /** Every intended tag the formats can carry must read back exactly. */
    private fun tagsMatch(intended: Map<String, List<String>>, got: Map<String, List<String>>) =
        intended.filterKeys { it in Id3Writer.SUPPORTED }.all { (k, v) ->
            val want = v.joinToString("/").let { if (k == "TRACKNUMBER" || k == "DISCNUMBER") it.substringBefore('/') else it }
            got[k]?.joinToString("/") == want
        }

    // ---- WAV --------------------------------------------------------------------------------
    private class Out(val id: String, val body: Body)
    private sealed interface Body { val size: Long }
    private class Bytes(val b: ByteArray) : Body { override val size get() = b.size.toLong() }
    private class Copy(val from: Long, override val size: Long) : Body

    private fun writeWav(file: File, part: File, tags: Map<String, List<String>>, cover: Pair<ByteArray, String>?) {
        val st = ChannelSource.open(file).use { WavParser.parse(it) }
        if (st.spec.problems.isNotEmpty()) throw TagRewriteException("damaged WAV: ${st.spec.problems.first()}")
        val info = InfoWriter.list(tags)
        val id3 = Id3Writer.tag(tags, cover)
        val out = mutableListOf<Out>()
        var infoPlaced = false; var id3Placed = false
        for (c in st.chunks) {
            when {
                c.id == "ds64" -> {}
                c.id == "LIST" && c.listType == "INFO" -> { if (!infoPlaced && info != null) out += Out("LIST", Bytes(info)); infoPlaced = true }
                c.id == "id3 " || c.id == "ID3 " -> { if (!id3Placed && id3 != null) out += Out("id3 ", Bytes(id3)); id3Placed = true }
                else -> out += Out(c.id, Copy(c.dataOffset, c.size))
            }
        }
        if (!infoPlaced && info != null) out += Out("LIST", Bytes(info))
        if (!id3Placed && id3 != null) out += Out("id3 ", Bytes(id3))

        val large = st.form != "RIFF" || out.any { it.body.size >= sentinel } || riffSize(out, null) >= sentinel
        val form = if (st.form == "RIFF" && large) "RF64" else st.form
        if (large) {
            val bigOthers = out.withIndex().filter { (i, o) -> o.body.size >= sentinel && !(o.id == "data" && i == out.indexOfFirst { it.id == "data" }) }
            if (bigOthers.groupBy { it.value.id }.any { it.value.size > 1 }) throw TagRewriteException("two large '${bigOthers.first().value.id}' chunks cannot be described")
        }
        RandomAccessFile(file, "r").use { raf ->
            part.outputStream().buffered(1 shl 16).use { o ->
                val dataIdx = out.indexOfFirst { it.id == "data" }
                val ds64 = if (large) ds64Body(out, dataIdx, st.spec.declaredFrames) else null
                val riff = riffSize(out, ds64)
                o.write(form.toByteArray()); o.write(le32(if (large) MARKER else riff)); o.write("WAVE".toByteArray())
                if (ds64 != null) { o.write("ds64".toByteArray()); o.write(le32(ds64.size.toLong())); o.write(ds64) }
                out.forEachIndexed { i, c ->
                    val field = if (large && c.body.size >= sentinel) MARKER else c.body.size
                    o.write(c.id.toByteArray(Charsets.ISO_8859_1)); o.write(le32(field))
                    writeBody(o, raf, c.body)
                    if (c.body.size % 2 == 1L) o.write(0)
                }
            }
        }
    }

    private fun riffSize(out: List<Out>, ds64: ByteArray?): Long =
        4 + (ds64?.let { 8L + it.size } ?: 0) + out.sumOf { 8 + it.body.size + (it.body.size and 1) }

    private fun ds64Body(out: List<Out>, dataIdx: Int, frames: Long): ByteArray {
        val table = out.withIndex().filter { (i, o) -> i != dataIdx && o.body.size >= sentinel }.map { it.value }
        // riffSize depends on the ds64 length, which depends only on the table size
        val ds64Len = 28 + 12 * table.size
        val riff = 4 + 8L + ds64Len + out.sumOf { 8 + it.body.size + (it.body.size and 1) }
        val b = ByteBuffer.allocate(ds64Len).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(riff).putLong(out[dataIdx].body.size).putLong(frames).putInt(table.size)
        table.forEach { b.put(it.id.toByteArray(Charsets.ISO_8859_1)).putLong(it.body.size) }
        return b.array()
    }

    // ---- AIFF -------------------------------------------------------------------------------
    private val AIFF_META = setOf("NAME", "AUTH", "(c) ", "ANNO", "COMT", "ID3 ", "id3 ")

    private fun writeAiff(file: File, part: File, tags: Map<String, List<String>>, cover: Pair<ByteArray, String>?) {
        val st = ChannelSource.open(file).use { AiffParser.parse(it) }
        if (st.spec.problems.isNotEmpty()) throw TagRewriteException("damaged AIFF: ${st.spec.problems.first()}")
        val n = normalize(tags)
        val meta = mutableListOf<Out>()
        n["TITLE"]?.firstOrNull()?.let { meta += Out("NAME", Bytes(it.toByteArray(Charsets.ISO_8859_1))) }
        n["ARTIST"]?.firstOrNull()?.let { meta += Out("AUTH", Bytes(it.toByteArray(Charsets.ISO_8859_1))) }
        n["COPYRIGHT"]?.firstOrNull()?.let { meta += Out("(c) ", Bytes(it.toByteArray(Charsets.ISO_8859_1))) }
        n["COMMENT"]?.forEach { meta += Out("ANNO", Bytes(it.toByteArray(Charsets.ISO_8859_1))) }
        Id3Writer.tag(tags, cover)?.let { meta += Out("ID3 ", Bytes(it)) }
        val out = mutableListOf<Out>()
        var placed = false
        for (c in st.chunks) {
            if (c.id in AIFF_META) { if (!placed) { out += meta; placed = true } }
            else out += Out(c.id, Copy(c.dataOffset, c.size))
        }
        if (!placed) out += meta
        val form = 4 + out.sumOf { 8 + it.body.size + (it.body.size and 1) }
        if (form > 0xFFFFFFFFL || out.any { it.body.size > 0xFFFFFFFFL }) throw TagRewriteException("AIFF cannot hold more than 4 GiB; the file is left unchanged")
        RandomAccessFile(file, "r").use { raf ->
            part.outputStream().buffered(1 shl 16).use { o ->
                o.write("FORM".toByteArray()); o.write(be32(form)); o.write(st.form.toByteArray())
                for (c in out) {
                    o.write(c.id.toByteArray(Charsets.ISO_8859_1)); o.write(be32(c.body.size))
                    writeBody(o, raf, c.body)
                    if (c.body.size % 2 == 1L) o.write(0)
                }
            }
        }
    }

    // ---- shared -----------------------------------------------------------------------------
    private fun writeBody(o: OutputStream, raf: RandomAccessFile, b: Body) {
        when (b) {
            is Bytes -> o.write(b.b)
            is Copy -> {
                val buf = ByteArray(1 shl 16)
                var left = b.size
                raf.seek(b.from)
                while (left > 0) {
                    val r = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (r <= 0) throw TagRewriteException("the source changed while it was being copied")
                    o.write(buf, 0, r); left -= r
                }
            }
        }
    }
    private fun le32(v: Long) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()
    private fun be32(v: Long) = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v.toInt()).array()
}

/** RIFF LIST/INFO from Vorbis-style keys. */
internal object InfoWriter {
    private val MAP = linkedMapOf("TITLE" to "INAM", "ARTIST" to "IART", "ALBUM" to "IPRD", "COMMENT" to "ICMT", "DATE" to "ICRD",
        "GENRE" to "IGNR", "TRACKNUMBER" to "ITRK", "COPYRIGHT" to "ICOP")

    fun list(tags: Map<String, List<String>>): ByteArray? {
        val n = ContainerTagWriter.normalize(tags)
        val body = ByteArrayOutputStream()
        body.write("INFO".toByteArray())
        var any = false
        for ((key, id) in MAP) {
            val v = n[key]?.firstOrNull() ?: continue
            val b = v.toByteArray(Charsets.UTF_8) + 0
            body.write(id.toByteArray()); body.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(b.size).array())
            body.write(b); if (b.size % 2 == 1) body.write(0)
            any = true
        }
        return if (any) body.toByteArray() else null
    }
}

/** A minimal ID3v2.3 writer: UTF-16 text frames for the keys [Id3] reads, TXXX for the rest, and APIC. */
object Id3Writer {
    private val FRAMES = linkedMapOf("TITLE" to "TIT2", "ARTIST" to "TPE1", "ALBUM" to "TALB", "ALBUMARTIST" to "TPE2",
        "TRACKNUMBER" to "TRCK", "DISCNUMBER" to "TPOS", "DATE" to "TYER", "GENRE" to "TCON", "COMPOSER" to "TCOM")
    /** Keys that must read back exactly after a rewrite. */
    val SUPPORTED: Set<String> = FRAMES.keys

    fun tag(tags: Map<String, List<String>>, cover: Pair<ByteArray, String>?): ByteArray? {
        val n = ContainerTagWriter.normalize(tags)
        val frames = ByteArrayOutputStream()
        for ((key, id) in FRAMES) {
            val vs = n[key] ?: continue
            frame(frames, id, byteArrayOf(1) + utf16(vs.joinToString("/")))
        }
        // Every other key (MusicBrainz ids, the import id, ...) as a TXXX frame: description, then value.
        for ((key, vs) in n) {
            if (key in FRAMES.keys || key == "COMMENT" || key == "COPYRIGHT") continue
            for (v in vs) frame(frames, "TXXX", byteArrayOf(1) + utf16(key) + v.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0))
        }
        cover?.let { (img, mime) -> frame(frames, "APIC", byteArrayOf(0) + mime.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 3, 0) + img) }
        if (frames.size() == 0) return null
        val size = frames.size()
        val head = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            (size shr 21 and 0x7F).toByte(), (size shr 14 and 0x7F).toByte(), (size shr 7 and 0x7F).toByte(), (size and 0x7F).toByte())
        return head + frames.toByteArray()
    }

    private fun utf16(s: String) = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + s.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0)

    private fun frame(o: ByteArrayOutputStream, id: String, body: ByteArray) {
        o.write(id.toByteArray()); o.write(ByteBuffer.allocate(4).putInt(body.size).array()); o.write(byteArrayOf(0, 0)); o.write(body)
    }
}
