package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.audio.api.pipeline.EvidenceState
import com.fidelis.audio.api.pipeline.VerificationScope
import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.FlacWriter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Step 5: WAV and AIFF through the real engine, bit-exact, with FLAC and each other. */
class FormatsPlaybackTest {
    /** Hands the source format through unchanged (container from the source's bits). */
    private object Passthrough : OutputNegotiator {
        override fun plan(source: FormatSpec) = OutputPlan(OutputMode.BIT_PERFECT, source, source, MixerSelection.None("t"), "test")
    }

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun be(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN)
    private fun chunk(id: String, b: ByteArray, big: Boolean) =
        id.toByteArray() + (if (big) be(4) else le(4)).putInt(b.size).array() + b + (if (b.size % 2 == 1) byteArrayOf(0) else byteArrayOf())

    /** 16-bit stereo WAV (or 8-bit unsigned when [bits] = 8). */
    private fun wav(s: IntArray, bits: Int = 16, rate: Int = 44100): ByteArray {
        val bps = bits / 8
        val data = ByteArray(s.size * bps).also { d -> s.forEachIndexed { i, v -> if (bits == 8) d[i] = (v + 128).toByte() else { d[2 * i] = v.toByte(); d[2 * i + 1] = (v shr 8).toByte() } } }
        val fmt = le(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 2 * bps).putShort((2 * bps).toShort()).putShort(bits.toShort()).array()
        val body = "WAVE".toByteArray() + chunk("fmt ", fmt, false) + chunk("data", data, false)
        return "RIFF".toByteArray() + le(4).putInt(body.size).array() + body
    }

    /** 16-bit stereo AIFF. */
    private fun aiff(s: IntArray, rate: Int = 44100): ByteArray {
        val data = be(s.size * 2).apply { s.forEach { putShort(it.toShort()) } }.array()
        val e = 31 - Integer.numberOfLeadingZeros(rate)
        val comm = be(18).putShort(2).putInt(s.size / 2).putShort(16).putShort((16383 + e).toShort()).putLong(rate.toLong() shl (63 - e)).array()
        val body = "AIFF".toByteArray() + chunk("COMM", comm, true) + chunk("SSND", be(8).array() + data, true)
        return "FORM".toByteArray() + be(4).putInt(body.size).array() + body
    }

    private fun flac(s: IntArray) = ByteArrayOutputStream().also { FlacWriter.write(it, s, 44100, 2, 16) }.toByteArray()
    private fun noise(seed: Int, frames: Int = 22050) = Random(seed).let { r -> IntArray(frames * 2) { r.nextInt(-32768, 32768) } }

    private fun playAll(items: List<ByteArray>, sink: FakeSink): com.fidelis.audio.api.pipeline.PlaybackReport {
        val states = java.util.Collections.synchronizedList(mutableListOf<PlayState>())
        PlaybackEngine(sink, Passthrough, object : PlaybackListener { override fun onState(state: PlayState) { states += state } }).use { e ->
            e.setQueue(items.mapIndexed { i, b -> QueueItem("t$i", "T$i") { ByteArraySource(b) } })
            val until = System.currentTimeMillis() + 30_000
            while (PlayState.ENDED !in states && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue(PlayState.ENDED in states, "played to the end")
            return e.report()!!
        }
    }

    private fun s16(bytes: ByteArray) = IntArray(bytes.size / 2) { (bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8) }

    @Test fun flacThenWavThenAiffIsGaplessAndBitExact() {
        val a = noise(1); val b = noise(2); val c = noise(3)
        val sink = FakeSink(speed = 200.0)
        val r = playAll(listOf(flac(a), wav(b), aiff(c)), sink)
        assertEquals(1, sink.opens.size, "one stream across both container changes")
        assertTrue((a + b + c).contentEquals(s16(sink.played.single().toByteArray())), "every sample, in order, across FLAC → WAV → AIFF")
        assertEquals(EvidenceState.VERIFIED, r.checks.first { it.scope == VerificationScope.HOST_SUBMISSION }.state)
    }

    @Test fun eightBitIsCarriedLosslesslyInSixteen() {
        val s = Random(4).let { r -> IntArray(8000 * 2) { r.nextInt(-128, 128) } }
        val sink = FakeSink(speed = 200.0)
        playAll(listOf(wav(s, bits = 8)), sink)
        assertEquals(PcmEncoding.PCM_16, sink.opens.single().encoding)
        assertEquals(8, sink.opens.single().sourceBits)
        val got = s16(sink.played.single().toByteArray())
        assertTrue(s.map { it shl 8 }.toIntArray().contentEquals(got), "8-bit samples MSB-aligned in 16 bits, low byte zero")
    }

    @Test fun thirtyTwoBitGetsAThirtyTwoBitContainer() {
        val info = com.fidelis.codec.flac.StreamInfo(4096, 4096, 0, 0, 96000, 2, 32, 1, ByteArray(16))
        assertEquals(PcmEncoding.PCM_32, info.toFormatSpec().encoding)
        assertEquals(PcmEncoding.PCM_24_PACKED, info.copy(bitsPerSample = 20).toFormatSpec().encoding)
    }

    @Test fun wavSeekIsSampleExactThroughTheEngine() {
        val s = noise(5, frames = 44100)
        val d = com.fidelis.codec.flac.Decoders.open(ByteArraySource(wav(s)))
        d.use {
            val at = it.seek(12_345)
            assertEquals(12_345, at)
            val f = it.decodeFrame()!!
            assertEquals(s[2 * 12_345], f.samples[0][0]); assertEquals(s[2 * 12_345 + 1], f.samples[1][0])
        }
    }
}
