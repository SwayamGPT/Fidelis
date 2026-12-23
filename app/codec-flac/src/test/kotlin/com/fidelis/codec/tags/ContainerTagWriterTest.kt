package com.fidelis.codec.tags

import com.fidelis.codec.aiff.AiffParser
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.pcm.PcmVerify
import com.fidelis.codec.wav.WavParser
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContainerTagWriterTest {
    private val dir = kotlin.io.path.createTempDirectory("tagw").toFile()
    @AfterTest fun cleanup() { dir.deleteRecursively(); ContainerTagWriter.sentinel = WavParser.SENTINEL }

    private fun golden(name: String) = File(dir, name).also { it.writeBytes(javaClass.getResource("/golden/$name")!!.readBytes()) }
    private fun pcm(f: File) = ChannelSource.open(f).use { s -> Decoders.open(s).use { PcmVerify.verify(it).pcmIdentity!!.sha256Hex } }
    private fun tags(f: File) = ChannelSource.open(f).use { s -> Decoders.open(s).use { it.comments!!.tags } }
    private val wanted = mapOf("TITLE" to listOf("Ünïcode Title"), "ARTIST" to listOf("Artist"), "ALBUM" to listOf("Album"),
        "TRACKNUMBER" to listOf("3"), "DATE" to listOf("2024"), "COMMENT" to listOf("hello"))

    @Test fun wavRewriteKeepsAudioAndUnknownChunks() {
        val f = golden("s24.wav")
        val before = pcm(f)
        val beforeIds = ChannelSource.open(f).use { WavParser.parse(it).chunks.map { it.id } }
        ContainerTagWriter.rewrite(f, wanted, frontCover = byteArrayOf(1, 2, 3) to "image/png")
        assertEquals(before, pcm(f))
        val t = tags(f)
        assertEquals("Ünïcode Title", t["TITLE"]!!.first()); assertEquals("3", t["TRACKNUMBER"]!!.first())
        val afterIds = ChannelSource.open(f).use { WavParser.parse(it).chunks.map { it.id } }
        assertEquals(beforeIds.filter { it != "LIST" && it != "id3 " }, afterIds.filter { it != "LIST" && it != "id3 " })
        assertEquals(1, ChannelSource.open(f).use { s -> Decoders.open(s).use { it.pictures.size } })
        assertFalse(ContainerTagWriter.partFile(f).exists())
        // rewriting twice is stable and shrinking works
        ContainerTagWriter.rewrite(f, mapOf("TITLE" to listOf("T")))
        assertEquals(before, pcm(f)); assertEquals("T", tags(f)["TITLE"]!!.first())
    }

    @Test fun aiffAndSowtRewrite() {
        for (name in listOf("s24.aiff", "s16_sowt.aifc", "s20.aiff")) {
            val f = golden(name)
            val before = pcm(f)
            val unknownBefore = ChannelSource.open(f).use { AiffParser.parse(it).chunks.map { it.id }.filter { it !in setOf("NAME", "AUTH", "(c) ", "ANNO", "COMT", "ID3 ", "id3 ") } }
            ContainerTagWriter.rewrite(f, wanted)
            assertEquals(before, pcm(f), name)
            val st = ChannelSource.open(f).use { AiffParser.parse(it) }
            assertEquals(unknownBefore, st.chunks.map { it.id }.filter { it !in setOf("NAME", "AUTH", "(c) ", "ANNO", "COMT", "ID3 ", "id3 ") })
            assertEquals("Ünïcode Title", tags(f)["TITLE"]!!.first(), name)
            assertTrue(st.spec.warnings.none { "FORM size" in it }, "FORM size must be exact")
        }
    }

    @Test fun damagedFilesAreNotRewritten() {
        val f = golden("s16.wav")
        f.writeBytes(f.readBytes().copyOf(f.length().toInt() - 3))
        val before = f.readBytes()
        assertFailsWith<TagRewriteException> { ContainerTagWriter.rewrite(f, wanted) }
        assertTrue(before.contentEquals(f.readBytes()))
        assertFalse(ContainerTagWriter.partFile(f).exists())
    }

    @Test fun journalStepsInOrder() {
        val f = golden("s16.wav")
        val log = mutableListOf<String>()
        ContainerTagWriter.rewrite(f, wanted, journal = object : RewriteJournal {
            override fun prepared(part: File) { log += "prepared" }
            override fun tempVerified(part: File, pcmSha256: String) { assertTrue(part.exists()); log += "verified" }
            override fun replaced(file: File) { log += "replaced" }
        })
        assertEquals(listOf("prepared", "verified", "replaced"), log)
    }

    @Test fun failureBeforeReplaceLeavesOriginalIntact() {
        val f = golden("s16.wav")
        val before = f.readBytes()
        assertFailsWith<IllegalStateException> {
            ContainerTagWriter.rewrite(f, wanted, journal = object : RewriteJournal {
                override fun tempVerified(part: File, pcmSha256: String) = throw IllegalStateException("crash")
            })
        }
        assertTrue(before.contentEquals(f.readBytes()))
        assertFalse(ContainerTagWriter.partFile(f).exists())
    }

    /** RF64 switch at exactly the sentinel, with a small injected sentinel (real 4 GiB files are too large here). */
    @Test fun rf64SwitchAtSentinelAndRebuild() {
        val f = golden("s16.wav")
        val before = pcm(f)
        val dataSize = ChannelSource.open(f).use { WavParser.parse(it).chunks.first { it.id == "data" }.size }
        // just below: stays RIFF
        ContainerTagWriter.sentinel = dataSize + 1 + 100_000
        ContainerTagWriter.rewrite(f, wanted)
        assertEquals("RIFF", ChannelSource.open(f).use { WavParser.parse(it).form })
        // the data chunk reaches the sentinel exactly: becomes RF64 with ds64 first, data in ds64.dataSize only
        ContainerTagWriter.sentinel = dataSize
        ContainerTagWriter.rewrite(f, wanted)
        val bytes = f.readBytes()
        assertEquals("RF64", String(bytes, 0, 4)); assertEquals(0xFFFFFFFFL, ByteBuffer.wrap(bytes, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL)
        assertEquals("ds64", String(bytes, 12, 4))
        val ds64TableLen = ByteBuffer.wrap(bytes, 20 + 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(0, ds64TableLen, "the first data chunk never appears in the table")
        // parse with the real sentinel: the data field is small here, so it must equal ds64.dataSize
        ContainerTagWriter.sentinel = WavParser.SENTINEL
        assertEquals(before, pcm(f))
        // shrinking keeps RF64
        ContainerTagWriter.rewrite(f, mapOf("TITLE" to listOf("x")))
        assertEquals("RF64", String(f.readBytes(), 0, 4))
        assertEquals(before, pcm(f))
    }
}
