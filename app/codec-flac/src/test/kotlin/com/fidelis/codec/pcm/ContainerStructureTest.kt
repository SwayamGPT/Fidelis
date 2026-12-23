package com.fidelis.codec.pcm

import com.fidelis.codec.aiff.AiffParser
import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.flac.FlacFormatException
import com.fidelis.codec.wav.WavParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Builders for hand-made containers, and the structural rules they must obey. */
class ContainerStructureTest {
    // ---- builders -------------------------------------------------------------------------
    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun be(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN)
    private fun chunk(id: String, body: ByteArray, bigEndian: Boolean = false, sizeField: Long = body.size.toLong()): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(id.toByteArray(Charsets.ISO_8859_1))
        o.write((if (bigEndian) be(4) else le(4)).putInt(sizeField.toInt()).array())
        o.write(body); if (body.size % 2 == 1) o.write(0)
        return o.toByteArray()
    }
    private fun fmtPcm(ch: Int, rate: Int, bits: Int, blockAlign: Int = ch * ((bits + 7) / 8), byteRate: Int = rate * blockAlign, tag: Int = 1) =
        le(16).putShort(tag.toShort()).putShort(ch.toShort()).putInt(rate).putInt(byteRate).putShort(blockAlign.toShort()).putShort(bits.toShort()).array()
    private val pcmGuidTail = byteArrayOf(0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), 0x71)
    private fun fmtExt(ch: Int, rate: Int, container: Int, valid: Int, mask: Int, sub: Int = 1, cb: Int = 22): ByteArray {
        val ba = ch * container / 8
        return le(40).putShort(0xFFFE.toShort()).putShort(ch.toShort()).putInt(rate).putInt(rate * ba).putShort(ba.toShort())
            .putShort(container.toShort()).putShort(cb.toShort()).putShort(valid.toShort()).putInt(mask).putShort(sub.toShort()).put(pcmGuidTail).array()
    }
    private fun riff(vararg chunks: ByteArray, form: String = "RIFF", sizeField: Long? = null): ByteArray {
        val body = ByteArrayOutputStream().apply { write("WAVE".toByteArray()); chunks.forEach { write(it) } }.toByteArray()
        return ByteArrayOutputStream().apply {
            write(form.toByteArray()); write(le(4).putInt((sizeField ?: body.size.toLong()).toInt()).array()); write(body)
        }.toByteArray()
    }
    private fun s16(vararg v: Int) = le(v.size * 2).apply { v.forEach { putShort(it.toShort()) } }.array()
    private fun ds64(riff: Long, data: Long, count: Long, table: List<Pair<String, Long>> = emptyList()): ByteArray {
        val b = le(28 + 12 * table.size).putLong(riff).putLong(data).putLong(count).putInt(table.size)
        table.forEach { (id, s) -> b.put(id.toByteArray()).putLong(s) }
        return b.array()
    }
    private fun ext80(rate: Long): ByteArray {
        val e = 63 - java.lang.Long.numberOfLeadingZeros(rate)
        return be(10).putShort((16383 + e).toShort()).putLong(rate shl (63 - e)).array()
    }
    private fun comm(ch: Int, frames: Int, bits: Int, rate: Long = 44100, aifc: String? = null): ByteArray {
        val b = be(if (aifc != null) 24 else 18).putShort(ch.toShort()).putInt(frames).putShort(bits.toShort()).put(ext80(rate))
        if (aifc != null) b.put(aifc.toByteArray()).put(0).put(0)
        return b.array()
    }
    private fun ssnd(data: ByteArray, offset: Int = 0, block: Int = 0) = be(8 + offset + data.size).putInt(offset).putInt(block).position(8 + offset).let { (it as ByteBuffer).put(data).array() }
    private fun aiff(vararg chunks: ByteArray, form: String = "AIFF"): ByteArray {
        val body = ByteArrayOutputStream().apply { write(form.toByteArray()); chunks.forEach { write(it) } }.toByteArray()
        return ByteArrayOutputStream().apply { write("FORM".toByteArray()); write(be(4).putInt(body.size).array()); write(body) }.toByteArray()
    }
    private fun chan(tag: Long, bitmap: Long, descs: List<IntArray> = emptyList(), n: Int = descs.size): ByteArray {
        val b = be(12 + 20 * descs.size).putInt(tag.toInt()).putInt(bitmap.toInt()).putInt(n)
        descs.forEach { d -> d.forEach { b.putInt(it) } }
        return b.array()
    }
    private fun s16be(vararg v: Int) = be(v.size * 2).apply { v.forEach { putShort(it.toShort()) } }.array()

    private fun verify(bytes: ByteArray): VerificationResult = Decoders.open(ByteArraySource(bytes)).use { PcmVerify.verify(it) }
    private fun rejects(bytes: ByteArray, contains: String) {
        val e = assertFailsWith<FlacFormatException> { Decoders.open(ByteArraySource(bytes)).close() }
        assertTrue(e.message!!.contains(contains, ignoreCase = true), "expected '$contains' in '${e.message}'")
    }

    // ---- WAV ------------------------------------------------------------------------------
    @Test fun plainWavVerifies() {
        val r = verify(riff(chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("data", s16(1, -1, 2, -2))))
        assertTrue(r.verified); assertEquals(VerificationState.VERIFIED, r.state)
    }

    @Test fun wavRejections() {
        val data = chunk("data", s16(1, -1))
        rejects(riff(chunk("fmt ", fmtPcm(2, 44100, 16)), data, form = "RIFX"), "RIFX")
        rejects(riff(chunk("fmt ", fmtPcm(2, 44100, 16).copyOf(14)), data), "too short")
        rejects(riff(chunk("fmt ", fmtPcm(2, 44100, 16, blockAlign = 6)), data), "blockAlign")
        rejects(riff(chunk("fmt ", fmtPcm(2, 44100, 16, byteRate = 1)), data), "byteRate")
        rejects(riff(chunk("fmt ", fmtPcm(0, 44100, 16, blockAlign = 0, byteRate = 0)), data), "zero channels")
        rejects(riff(chunk("fmt ", fmtPcm(2, 44100, 32, tag = 3)), data), "floating-point")
        rejects(riff(chunk("fmt ", fmtExt(2, 44100, 16, 16, 0x7)), data), "speakers")          // more bits
        rejects(riff(chunk("fmt ", fmtExt(2, 44100, 16, 16, 0x1)), data), "speakers")          // fewer bits
        rejects(riff(chunk("fmt ", fmtExt(2, 44100, 16, 16, 0x40003)), data), "undefined")     // bit 18
        rejects(riff(chunk("fmt ", fmtExt(2, 44100, 16, 0, 0x3)), data), "valid bits")
        rejects(riff(chunk("fmt ", fmtExt(2, 44100, 16, 17, 0x3)), data), "valid bits")
        rejects(riff(chunk("fmt ", fmtExt(2, 44100, 16, 16, 0x3, sub = 3)), data), "floating-point")
        rejects(riff(chunk("fmt ", fmtExt(2, 44100, 16, 16, 0x3, sub = 7)), data), "subformat")
        rejects(riff(chunk("fmt ", fmtExt(2, 44100, 16, 16, 0x3, cb = 10)), data), "cbSize")
        rejects(riff(chunk("fmt ", fmtPcm(2, 44100, 16)), data, data), "duplicate")
        rejects(riff(chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("fmt ", fmtPcm(2, 44100, 16)), data), "duplicate")
        rejects(riff(chunk("fmt ", fmtPcm(33, 44100, 16)), data), "channels")
    }

    @Test fun truncatedAndPartialFramesAreDamagedButPlayable() {
        val full = riff(chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("data", s16(1, -1, 2, -2, 3, -3)))
        val cut = full.copyOf(full.size - 4)
        val r = verify(cut)
        assertEquals(VerificationState.DAMAGED, r.state); assertNull(r.pcmIdentity)
        assertEquals(PlaybackStatus.PARTIAL, r.playback)
        Decoders.open(ByteArraySource(cut)).use { assertEquals(2, it.info.totalSamples) }
        val partial = riff(chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("data", s16(1, -1, 2)))
        assertEquals(VerificationState.DAMAGED, verify(partial).state)
    }

    @Test fun nonzeroPaddingIsMalformed() {
        // 20-in-24 extensible with a low padding bit set
        val bad = le(6).put(byteArrayOf(0x11, 0, 0, 0x10, 0, 0)).array()
        val r = verify(riff(chunk("fmt ", fmtExt(2, 48000, 24, 20, 3)), chunk("data", bad)))
        assertEquals(VerificationState.DAMAGED, r.state)
        assertTrue(r.problems.any { "padding" in it })
    }

    @Test fun rf64Rules() {
        val pcm = s16(1, -1, 2, -2)
        val good = riff(chunk("ds64", ds64(0, pcm.size.toLong(), 2)), chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("data", pcm, sizeField = 0xFFFFFFFFL), form = "RF64", sizeField = 0xFFFFFFFFL)
        val gs = WavParser.parse(ByteArraySource(good))
        assertEquals("RF64", gs.form); assertEquals(2, gs.spec.declaredFrames)
        // small data field must agree with ds64.dataSize
        val disagree = riff(chunk("ds64", ds64(0, 8, 2)), chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("data", pcm, sizeField = 6), form = "RF64", sizeField = 0xFFFFFFFFL)
        rejects(disagree, "ds64.dataSize")
        val agree = riff(chunk("ds64", ds64(0, 8, 2)), chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("data", pcm), form = "BW64", sizeField = 0xFFFFFFFFL)
        assertTrue(verify(agree).verified)
        rejects(riff(chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("ds64", ds64(0, 8, 2)), chunk("data", pcm), form = "RF64", sizeField = 0xFFFFFFFFL), "ds64")
        rejects(riff(chunk("ds64", ds64(0, 8, 2)), chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("data", pcm)), "plain RIFF")
        rejects(riff(chunk("ds64", ds64(0, 8, 2, listOf("JUNK" to 4L, "JUNK" to 4L))), chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("data", pcm), form = "RF64", sizeField = 0xFFFFFFFFL), "duplicate ds64")
        val junk = ByteArray(4)
        rejects(riff(chunk("ds64", ds64(0, 8, 2)), chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("JUNK", junk, sizeField = 0xFFFFFFFFL), chunk("data", pcm), form = "RF64", sizeField = 0xFFFFFFFFL), "no ds64 table entry")
        rejects(riff(chunk("ds64", ds64(0, 8, 2, listOf("JUNK" to 4L))), chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("JUNK", junk, sizeField = 0xFFFFFFFFL), chunk("JUNK", junk, sizeField = 0xFFFFFFFFL), chunk("data", pcm), form = "RF64", sizeField = 0xFFFFFFFFL), "sentinel")
        val table = riff(chunk("ds64", ds64(0, 8, 2, listOf("JUNK" to 4L))), chunk("fmt ", fmtPcm(2, 44100, 16)), chunk("JUNK", junk, sizeField = 0xFFFFFFFFL), chunk("data", pcm), form = "RF64", sizeField = 0xFFFFFFFFL)
        assertTrue(verify(table).verified)
    }

    @Test fun wavTagsIdThreeWins() {
        val info = ByteArrayOutputStream().apply { write("INFO".toByteArray()); write(chunk("INAM", "Info Title\u0000".toByteArray())); write(chunk("IART", "Info Artist\u0000".toByteArray())) }.toByteArray()
        val id3 = id3v23("TIT2" to "ID3 Title")
        val f = riff(chunk("fmt ", fmtPcm(1, 44100, 16)), chunk("LIST", info), chunk("id3 ", id3), chunk("data", s16(5)))
        Decoders.open(ByteArraySource(f)).use {
            assertEquals("ID3 Title", it.comments!!.first("TITLE"))
            assertEquals("Info Artist", it.comments!!.first("ARTIST"))
        }
    }

    private fun id3v23(vararg frames: Pair<String, String>): ByteArray {
        val body = ByteArrayOutputStream()
        for ((id, text) in frames) {
            val t = byteArrayOf(3) + text.toByteArray(Charsets.UTF_8)
            body.write(id.toByteArray()); body.write(be(4).putInt(t.size).array()); body.write(byteArrayOf(0, 0)); body.write(t)
        }
        val n = body.size()
        return byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            (n shr 21 and 0x7F).toByte(), (n shr 14 and 0x7F).toByte(), (n shr 7 and 0x7F).toByte(), (n and 0x7F).toByte()) + body.toByteArray()
    }

    // ---- AIFF -----------------------------------------------------------------------------
    @Test fun aiffBasicsAndRejections() {
        assertTrue(verify(aiff(chunk("COMM", comm(2, 2, 16), true), chunk("SSND", ssnd(s16be(1, -1, 2, -2)), true))).verified)
        rejects(aiff(chunk("COMM", comm(2, 2, 16), true), chunk("SSND", ssnd(s16be(1, -1, 2, -2), block = 4), true)), "block size")
        rejects(aiff(chunk("COMM", comm(2, 2, 16, aifc = "ulaw"), true), chunk("SSND", ssnd(s16be(1, -1, 2, -2)), true), form = "AIFC"), "compression")
        rejects(aiff(chunk("COMM", comm(2, 2, 16), true), chunk("COMM", comm(2, 2, 16), true), chunk("SSND", ssnd(s16be(1, -1, 2, -2)), true)), "duplicate")
        // fewer, more, partial
        assertEquals(VerificationState.DAMAGED, verify(aiff(chunk("COMM", comm(2, 3, 16), true), chunk("SSND", ssnd(s16be(1, -1, 2, -2)), true))).state)
        assertEquals(VerificationState.DAMAGED, verify(aiff(chunk("COMM", comm(2, 1, 16), true), chunk("SSND", ssnd(s16be(1, -1, 2, -2)), true))).state)
        assertEquals(VerificationState.DAMAGED, verify(aiff(chunk("COMM", comm(2, 2, 16), true), chunk("SSND", ssnd(s16be(1, -1, 2, -2, 9)), true))).state)
        // SSND offset honoured
        assertTrue(verify(aiff(chunk("COMM", comm(1, 2, 16), true), chunk("SSND", ssnd(s16be(7, 8), offset = 4), true))).verified)
    }

    @Test fun extendedRateMustBeAnExactInteger() {
        assertEquals(44100, AiffParser.extendedRate(ext80(44100), 0))
        assertEquals(352800, AiffParser.extendedRate(ext80(352800), 0))
        val half = be(10).putShort((16383 + 0).toShort()).putLong(0xC000000000000000UL.toLong()).array()     // 1.5
        assertFailsWith<PcmFormatException> { AiffParser.extendedRate(half, 0) }
        assertFailsWith<PcmFormatException> { AiffParser.extendedRate(be(10).putShort(0x7FFF).putLong(0).array(), 0) }
        assertFailsWith<PcmFormatException> { AiffParser.extendedRate(be(10).putShort((0x8000 or 16383 + 15).toShort()).putLong(1L shl 63).array(), 0) }
        assertFailsWith<PcmFormatException> { AiffParser.extendedRate(ext80(10_000_000), 0) }
    }

    @Test fun chanLayouts() {
        val stereo = s16be(1, -1)
        fun id(c: ByteArray, ch: Int = 2, pcm: ByteArray = stereo) = verify(aiff(chunk("COMM", comm(ch, pcm.size / 2 / ch, 16), true), c, chunk("SSND", ssnd(pcm), true))).pcmIdentity
        val conventional = verify(aiff(chunk("COMM", comm(2, 1, 16), true), chunk("SSND", ssnd(stereo), true))).pcmIdentity!!
        assertEquals(conventional, id(chunk("CHAN", chan(0x650002, 0), true)))            // Stereo tag
        assertEquals(conventional, id(chunk("CHAN", chan(0x10000, 3), true)))             // bitmap FL|FR
        rejects(aiff(chunk("COMM", comm(2, 1, 16), true), chunk("CHAN", chan(0x10000, 0x40001), true), chunk("SSND", ssnd(stereo), true)), "undefined")
        rejects(aiff(chunk("COMM", comm(2, 1, 16), true), chunk("CHAN", chan(0x650002, 0, n = 1), true), chunk("SSND", ssnd(stereo), true)), "size")
        rejects(aiff(chunk("COMM", comm(2, 1, 16), true), chunk("CHAN", chan(0x640001, 0), true), chunk("SSND", ssnd(stereo), true)), "channels")
        // descriptions: different labels → different identity; never equal to the conventional one
        val d1 = id(chunk("CHAN", chan(0, 0, listOf(intArrayOf(1, 0, 0, 0, 0), intArrayOf(2, 0, 0, 0, 0))), true))!!
        val d2 = id(chunk("CHAN", chan(0, 0, listOf(intArrayOf(2, 0, 0, 0, 0), intArrayOf(1, 0, 0, 0, 0))), true))!!
        assertNotEquals(d1, d2); assertNotEquals(conventional, d1)
        assertEquals(64, d1.header.size)
        // permuted 5.1: MPEG_5_1_C (L C R Ls Rs LFE) is kept as an unmapped tag, never equal to the WAV order
        val six = s16be(1, 2, 3, 4, 5, 6)
        val a = id(chunk("CHAN", chan(0x790006, 0), true), 6, six)!!                       // 5.1 A = WAV order
        val c = id(chunk("CHAN", chan(0x7B0006, 0), true), 6, six)!!                       // 5.1 C
        assertNotEquals(a, c)
        val wav51 = verify(riff(chunk("fmt ", fmtExt(6, 44100, 16, 16, 0x3F)), chunk("data", s16(1, 2, 3, 4, 5, 6)))).pcmIdentity!!
        assertEquals(a, wav51)
    }

    // ---- seeking and fuzzing --------------------------------------------------------------
    @Test fun seekIsSampleExact() {
        val n = 10_000
        val pcm = s16(*IntArray(n) { (it % 30000) - 15000 })
        Decoders.open(ByteArraySource(riff(chunk("fmt ", fmtPcm(1, 44100, 16)), chunk("data", pcm)))).use { d ->
            assertEquals(7777, d.seek(7777))
            val f = d.decodeFrame()!!
            assertEquals(7777, f.firstSample); assertEquals((7777 % 30000) - 15000, f.samples[0][0])
        }
    }

    /** Random corruption must never crash, hang or read out of bounds: only clean refusals or damage. */
    @Test fun fuzzedContainersFailCleanly() {
        val seeds = listOf("s16.wav", "s24.aiff", "s16_sowt.aifc", "s20_ext.wav", "s8.wav").map { javaClass.getResource("/golden/$it")!!.readBytes() }
        val rnd = Random(1234)
        val deadline = System.nanoTime() + 20_000_000_000L
        repeat(1500) { i ->
            val b = seeds[i % seeds.size].copyOf()
            repeat(1 + rnd.nextInt(6)) {
                val p = if (rnd.nextBoolean()) rnd.nextInt(minOf(80, b.size)) else rnd.nextInt(b.size)
                b[p] = rnd.nextInt(256).toByte()
            }
            val cut = if (rnd.nextInt(5) == 0) b.copyOf(rnd.nextInt(b.size)) else b
            try {
                Decoders.open(ByteArraySource(cut)).use { PcmVerify.verify(it) }
            } catch (e: FlacFormatException) {
                // a clean refusal
            }
            assertTrue(System.nanoTime() < deadline, "fuzzing took too long")
        }
    }
}
