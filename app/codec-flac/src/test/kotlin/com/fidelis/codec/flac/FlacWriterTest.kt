package com.fidelis.codec.flac

import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class FlacWriterTest {
    private fun samples(frames: Int, ch: Int, bits: Int, seed: Int = 1): IntArray {
        val r = Random(seed); val lim = 1 shl (bits - 1)
        return IntArray(frames * ch) { r.nextInt(-lim, lim) }
    }

    private fun decodeAll(bytes: ByteArray): Pair<FlacDecoder, IntArray> {
        val d = FlacDecoder(ByteArraySource(bytes))
        val out = ArrayList<Int>()
        while (true) {
            val f = d.decodeFrame() ?: break
            for (i in 0 until f.blockSize) for (c in 0 until f.channels) out += f.samples[c][i]
        }
        return d to out.toIntArray()
    }

    @Test fun roundTripsFormatsAndLongStreams() {
        for ((bits, ch, rate) in listOf(Triple(16, 2, 44100), Triple(24, 2, 192000), Triple(8, 1, 8000), Triple(20, 6, 96000))) {
            // > 2048 frames at block 16 exercises 2- and 3-byte frame numbers.
            val s = samples(40_000, ch, bits)
            val bo = ByteArrayOutputStream()
            FlacWriter.write(bo, s, rate, ch, bits, mapOf("TITLE" to listOf("Tést"), "ARTIST" to listOf("A", "B")), blockSize = 16)
            val (d, decoded) = decodeAll(bo.toByteArray())
            assertEquals(rate, d.info.sampleRate); assertEquals(bits, d.info.bitsPerSample); assertEquals(ch, d.info.channels)
            assertEquals(40_000L, d.info.totalSamples)
            assertContentEquals(s, decoded)
            assertEquals(Md5Status.VERIFIED, d.md5Status)
            assertEquals("Tést", d.comments?.first("title")); assertEquals(listOf("A", "B"), d.comments?.tags?.get("ARTIST"))
        }
    }

    @Test fun tagRewriteKeepsAudioAndIsAtomic() {
        val dir = createTempDirectory("fidelis-tags").toFile()
        val f = File(dir, "t.flac")
        val s = samples(10_000, 2, 16, seed = 7)
        FlacWriter.write(f, s, 44100, 2, 16, mapOf("TITLE" to listOf("old")))
        FlacTagWriter.rewrite(f, mapOf("title" to listOf("new"), "MUSICBRAINZ_TRACKID" to listOf("abc")))
        val (d, decoded) = decodeAll(f.readBytes())
        assertEquals("new", d.comments?.first("TITLE")); assertEquals("abc", d.comments?.first("musicbrainz_trackid"))
        assertContentEquals(s, decoded); assertEquals(Md5Status.VERIFIED, d.md5Status)
        assertEquals(listOf("t.flac"), dir.list()!!.toList()) // no temp file left behind
    }
}
