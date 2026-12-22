package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.audio.api.pipeline.EvidenceState
import com.fidelis.audio.api.pipeline.PcmLayout
import com.fidelis.audio.api.pipeline.PlaybackReport
import com.fidelis.audio.api.pipeline.VerificationScope
import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.FlacWriter
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Fidelis Core Pipeline v1: FLAC → decoder → (optional processing) → format negotiation →
 * formatter → sink, with the playback report and its checks, against golden fixtures.
 */
class CorePipelineTest {
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** Deterministic fixture: 1 s of seeded noise, stereo, at [bits]/44.1 kHz. */
    private fun fixture(bits: Int): Pair<IntArray, ByteArray> {
        val r = Random(20261222 + bits); val lim = 1 shl (bits - 1)
        val s = IntArray(44100 * 2) { r.nextInt(-lim, lim) }
        return s to ByteArrayOutputStream().also { FlacWriter.write(it, s, 44100, 2, bits) }.toByteArray()
    }

    /** Samples as canonical int32 LE, the form golden hashes are taken in. */
    private fun canonical(s: IntArray) = ByteArray(s.size * 4).also { b -> for (i in s.indices) { val v = s[i]; b[4 * i] = v.toByte(); b[4 * i + 1] = (v shr 8).toByte(); b[4 * i + 2] = (v shr 16).toByte(); b[4 * i + 3] = (v shr 24).toByte() } }

    private class Fixed(val encoding: PcmEncoding, val mode: OutputMode = OutputMode.BIT_PERFECT) : OutputNegotiator {
        override fun plan(source: FormatSpec) = OutputPlan(mode, source, FormatSpec(source.sampleRate, encoding, source.channels, source.sourceBits), MixerSelection.None("t"), "test")
    }

    private fun play(flac: ByteArray, sink: FakeSink, negotiator: OutputNegotiator, dsp: DspRendererFactory? = null): PlaybackReport {
        val states = java.util.Collections.synchronizedList(mutableListOf<PlayState>())
        PlaybackEngine(sink, negotiator, object : PlaybackListener { override fun onState(state: PlayState) { states += state } }, dsp = dsp).use { e ->
            e.setQueue(listOf(QueueItem("t", "Golden") { ByteArraySource(flac) }))
            val until = System.currentTimeMillis() + 20_000
            while (PlayState.ENDED !in states && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue(PlayState.ENDED in states, "played to the end")
            return e.report()!!
        }
    }

    @Test fun goldenPcmDecodesBitExactly() {
        // Golden hashes of the generated source PCM: they pin the fixture generator itself.
        val (s16, _) = fixture(16); val (s24, _) = fixture(24)
        assertEquals(GOLDEN_16, sha(canonical(s16)), "16-bit fixture")
        assertEquals(GOLDEN_24, sha(canonical(s24)), "24-bit fixture")
    }

    @Test fun bitPerfectPathEveryLayout() {
        for ((bits, enc) in listOf(16 to PcmEncoding.PCM_16, 16 to PcmEncoding.PCM_32, 24 to PcmEncoding.PCM_24_PACKED, 24 to PcmEncoding.PCM_32)) {
            val (src, flac) = fixture(bits)
            val sink = FakeSink(speed = 200.0)
            val r = play(flac, sink, Fixed(enc))
            fun state(s: VerificationScope) = r.checks.first { it.scope == s }.state
            assertEquals(EvidenceState.VERIFIED, state(VerificationScope.BACKEND_INPUT), "$bits→$enc: ${r.toText()}")
            assertEquals(EvidenceState.VERIFIED, state(VerificationScope.HOST_SUBMISSION), "$bits→$enc")
            assertEquals(EvidenceState.VERIFIED, state(VerificationScope.FILE_INTEGRITY), "MD5 after a complete decode")
            assertEquals(EvidenceState.UNKNOWN, state(VerificationScope.DAC_RECEPTION))
            assertEquals(EvidenceState.VERIFIED, r.assessment.bitPerfect, r.assessment.summary)
            // Sample equivalence, end to end: reverse the sink's packing and compare with the golden source.
            val layout = PcmLayout.of(FormatSpec(44100, enc, 2, bits))
            val bytes = sink.played.single().toByteArray()
            val back = IntArray(bytes.size / layout.bytesPerSample)
            layout.unpack(bytes, 0, back.size / 2, back)
            assertEquals(sha(canonical(src)), sha(canonical(back)), "$bits→$enc delivered samples")
            assertTrue(r.toJson().contains("\"bit_perfect\":\"VERIFIED\""))
        }
    }

    @Test fun aProcessingStageIsReportedAndRulesOutTheClaim() {
        val (_, flac) = fixture(24)
        val gain = com.fidelis.dsp.DspSettings(enabled = true, preset = com.fidelis.dsp.EqPreset("Test gain", preampDb = -6.0))
        val r = play(flac, FakeSink(speed = 200.0), Fixed(PcmEncoding.PCM_24_PACKED, OutputMode.DSP), DspRenderer.factory { gain })
        assertEquals(EvidenceState.UNSUPPORTED, r.assessment.bitPerfect)
        assertTrue(r.assessment.summary.startsWith("Processed"), r.assessment.summary)
        assertEquals(EvidenceState.UNKNOWN, r.checks.first { it.scope == VerificationScope.BACKEND_INPUT }.state)
        assertTrue(r.processing.isNotEmpty())
    }

    @Test fun aTransportThatAltersBytesIsCaught() {
        val (_, flac) = fixture(16)
        val corrupting = object : FakeSink(speed = 200.0) {
            override fun pass(data: ByteArray, off: Int, n: Int) {
                val copy = data.copyOfRange(off, off + n); if (n > 0) copy[0] = (copy[0].toInt() xor 1).toByte()
                digest.update(copy, 0, n)
            }
        }
        val r = play(flac, corrupting, Fixed(PcmEncoding.PCM_16))
        assertEquals(EvidenceState.FAILED, r.checks.first { it.scope == VerificationScope.HOST_SUBMISSION }.state)
        assertEquals(EvidenceState.FAILED, r.assessment.bitPerfect)
    }

    @Test fun aVanishedOutputPausesAndPlayReopens() {
        val (_, flac) = fixture(16)
        val failOnce = java.util.concurrent.atomic.AtomicInteger(0)
        val sink = object : FakeSink(speed = 1.5) {
            override fun write(data: ByteArray, off: Int, len: Int): Int {
                if (failOnce.get() == 1) { failOnce.set(2); throw OutputUnavailableException("route changed") }
                return super.write(data, off, len)
            }
        }
        val states = java.util.Collections.synchronizedList(mutableListOf<PlayState>())
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        PlaybackEngine(sink, Fixed(PcmEncoding.PCM_16), object : PlaybackListener {
            override fun onState(state: PlayState) { states += state }
            override fun onError(index: Int, item: QueueItem?, error: Throwable) { errors += error }
        }).use { e ->
            e.setQueue(listOf(QueueItem("t", "T") { ByteArraySource(flac) }))
            Thread.sleep(150)
            failOnce.set(1)
            val until = System.currentTimeMillis() + 5000
            while (PlayState.PAUSED !in states && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue(PlayState.PAUSED in states, "paused after the fault: $states")
            assertTrue(PlayState.ERROR !in states, "no error state")
            assertTrue(errors.single() is OutputUnavailableException)
            val opensBefore = sink.opens.size
            e.play()
            val until2 = System.currentTimeMillis() + 20_000
            while (PlayState.ENDED !in states && System.currentTimeMillis() < until2) Thread.sleep(10)
            assertTrue(PlayState.ENDED in states, "played to the end after reopening: $states")
            assertTrue(sink.opens.size > opensBefore, "the output was reopened")
        }
    }

    companion object {
        const val GOLDEN_16 = "e98038f2864c0506bc8c8077351e4e570be1f5aebd4848397af88ea0ceac517d"
        const val GOLDEN_24 = "86ccef2564bff2a4ad7e7be3863fe7ec9f1e5bf0c431f6ce114b12e6ef65fc48"
    }
}
