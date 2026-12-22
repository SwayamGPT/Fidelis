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

    private fun playAll(items: List<ByteArray>, sink: FakeSink, negotiator: OutputNegotiator, crossfadeMs: Int = 0): PlaybackReport {
        val states = java.util.Collections.synchronizedList(mutableListOf<PlayState>())
        PlaybackEngine(sink, negotiator, object : PlaybackListener { override fun onState(state: PlayState) { states += state } }, crossfadeMs = { crossfadeMs }).use { e ->
            e.setQueue(items.mapIndexed { i, b -> QueueItem("t$i", "T$i") { ByteArraySource(b) } })
            val until = System.currentTimeMillis() + 30_000
            while (PlayState.ENDED !in states && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue(PlayState.ENDED in states, "played to the end")
            return e.report()!!
        }
    }

    @Test fun gaplessBoundaryIsSampleExactWithoutATransportRestart() {
        val (a, fa) = fixture(16); val (b0, _) = fixture(16)
        val b = b0.map { -it.coerceAtLeast(-32767) }.toIntArray()            // a different second track
        val fb = ByteArrayOutputStream().also { FlacWriter.write(it, b, 44100, 2, 16) }.toByteArray()
        val sink = FakeSink(speed = 200.0)
        val r = playAll(listOf(fa, fb), sink, Fixed(PcmEncoding.PCM_16))
        assertEquals(1, sink.opens.size, "one stream across the gapless boundary")
        assertTrue(r.transport["transport opens"]!!.startsWith("1 "), r.transport.toString())
        val bytes = sink.played.single().toByteArray()
        val got = IntArray(bytes.size / 2) { (bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8) }
        assertEquals(sha(canonical(a + b)), sha(canonical(got)), "the last sample of A is followed by the first of B")
    }

    @Test fun crossfadeOverlapsAndIsReportedAsProcessing() {
        val (a, fa) = fixture(16); val (b0, _) = fixture(16)
        val b = b0.map { -it.coerceAtLeast(-32767) }.toIntArray()
        val fb = ByteArrayOutputStream().also { FlacWriter.write(it, b, 44100, 2, 16) }.toByteArray()
        val sink = FakeSink(speed = 200.0)
        val r = playAll(listOf(fa, fb), sink, Fixed(PcmEncoding.PCM_16), crossfadeMs = 100)
        val bytes = sink.played.single().toByteArray()
        val got = IntArray(bytes.size / 2) { (bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8) }
        val overlap = 4410 * 2
        assertEquals(a.size + b.size - overlap, got.size, "the tracks overlap by 100 ms")
        val head = a.size - overlap
        assertTrue((0 until head).all { got[it] == a[it] }, "before the overlap: track A unchanged")
        assertTrue((0 until b.size - overlap).all { got[head + overlap + it] == b[overlap + it] }, "after the overlap: track B unchanged")
        assertTrue(r.processing.any { "crossfade" in it.description })
        assertEquals(com.fidelis.audio.api.pipeline.EvidenceState.UNSUPPORTED, r.assessment.bitPerfect)
    }

    @Test fun seeksUnderStressKeepTheStreamExact() {
        val (src, flac) = fixture(24)
        val rnd = Random(7)
        repeat(3) {
            val sink = FakeSink(speed = 100.0, capacityFrames = 512 + rnd.nextInt(8192))
            val states = java.util.Collections.synchronizedList(mutableListOf<PlayState>())
            val positions = java.util.Collections.synchronizedList(mutableListOf<Long>())
            PlaybackEngine(sink, Fixed(PcmEncoding.PCM_24_PACKED), object : PlaybackListener {
                override fun onState(state: PlayState) { states += state }
                override fun onPosition(index: Int, positionMs: Long, durationMs: Long) { positions += positionMs }
            }, positionIntervalMs = 5).use { e ->
                e.setQueue(listOf(QueueItem("t", "T") { ByteArraySource(flac) }))
                repeat(5) { Thread.sleep(rnd.nextLong(5, 30)); e.seekTo(rnd.nextLong(0, 900)) }
                e.seekTo(500)
                e.play()
                // Wait until the final seek has taken effect, then for the end of that segment.
                var until = System.currentTimeMillis() + 10_000
                while (positions.none { it in 500..520 } && System.currentTimeMillis() < until) Thread.sleep(2)
                states.clear()
                until = System.currentTimeMillis() + 20_000
                while (PlayState.ENDED !in states && System.currentTimeMillis() < until) Thread.sleep(10)
                assertTrue(PlayState.ENDED in states)
            }
            // After the last seek (500 ms = frame 22050) the stream is exactly the source from there on.
            val bytes = sink.played.last().toByteArray().let { all -> all.copyOfRange(all.size - (44100 - 22050) * 6, all.size) }
            val back = IntArray((44100 - 22050) * 2); PcmLayout.of(FormatSpec(44100, PcmEncoding.PCM_24_PACKED, 2, 24)).unpack(bytes, 0, 44100 - 22050, back)
            val want = src.copyOfRange(22050 * 2, src.size)
            val firstDiff = want.indices.firstOrNull { want[it] != back[it] }
            val all = sink.played.last().toByteArray(); val allS = IntArray(all.size / 3); PcmLayout.of(FormatSpec(44100, PcmEncoding.PCM_24_PACKED, 2, 24)).unpack(all, 0, allS.size / 2, allS)
            val at = (0..src.size - 4).firstOrNull { k -> (0 until 4).all { src[k + it] == back[it] } }
            val lastSeg = (0..allS.size - 4 step 2).lastOrNull { k -> (0 until 4).all { allS[k + it] == src[22050 * 2 + it] } }
            assertEquals(null, firstDiff, "tail found at src sample $at; src[22050] found in recording at $lastSeg of ${allS.size}; first differing sample ${firstDiff} of ${want.size}; total recorded ${sink.played.last().size() / 6} frames, opens ${sink.opens.size}; " +
                "got ${firstDiff?.let { back.copyOfRange(it, minOf(it + 4, back.size)).toList() }} want ${firstDiff?.let { want.copyOfRange(it, minOf(it + 4, want.size)).toList() }}")
        }
    }

    @Test fun watchdogAttributesCausesAndActsOnce() {
        val w = com.fidelis.playback.pipeline.Watchdog()
        assertTrue(w.evaluate(starved = false, 0.1, 0.1, 0, false).isEmpty())
        assertEquals(listOf("prefetch"), w.evaluate(true, 0.1, 0.1, emptyPolls = 50, adaptiveAllowed = false))
        assertEquals(com.fidelis.playback.pipeline.Watchdog.Cause.SOURCE, w.cause)
        assertTrue(w.evaluate(true, 0.1, 0.1, 50, false).isEmpty(), "each action once")
        assertTrue(w.evaluate(true, 0.1, 0.95, 0, adaptiveAllowed = false).isEmpty(), "DSP quality only if allowed")
        assertEquals(listOf("lower-quality"), w.evaluate(true, 0.1, 0.95, 0, adaptiveAllowed = true))
        assertEquals(listOf("raise-priority"), w.evaluate(true, 0.1, 0.1, 0, false))
        assertEquals(com.fidelis.playback.pipeline.Watchdog.Cause.SCHEDULING, w.cause)
        assertTrue(w.evaluate(true, 0.1, 0.1, 0, false).isEmpty(), "priority raised at most once")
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
