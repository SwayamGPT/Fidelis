package com.fidelis.playback

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.audio.api.PcmEncoding
import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.Md5Status
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "Plays" at [speed]x real time into a recording; holds at most [capacityFrames] unplayed. */
open class FakeSink(private val speed: Double = 50.0, private val capacityFrames: Int = 8192) : PcmSink, com.fidelis.playback.pipeline.TransportTap {
    protected val digest = com.fidelis.playback.pipeline.SubmittedDigest()
    override fun grant() = fmt?.let { com.fidelis.audio.api.pipeline.OutputGrant(com.fidelis.audio.api.pipeline.OutputBackend.TEST, "fake", sampleRate = it.sampleRate, layout = com.fidelis.audio.api.pipeline.PcmLayout.of(it)) }
    override fun submitted() = digest.digest()
    /** What the sink passes on; a test can override to simulate a transport that alters bytes. */
    protected open fun pass(data: ByteArray, off: Int, n: Int) = digest.update(data, off, n)
    val opens = Collections.synchronizedList(mutableListOf<FormatSpec>())
    /** One recording per open(). */
    val played = Collections.synchronizedList(mutableListOf<ByteArrayOutputStream>())
    private var fmt: FormatSpec? = null
    private var bpf = 1
    private val buf = java.util.ArrayDeque<Byte>()
    private var playing = false
    private var playedFrames = 0L
    private var last = System.nanoTime()

    @Synchronized private fun advance() {
        val now = System.nanoTime()
        val f = fmt ?: return
        if (playing) {
            val frames = ((now - last) / 1e9 * f.sampleRate * speed).toLong()
            val n = minOf(frames, (buf.size / bpf).toLong()).toInt()
            if (n > 0) {
                val rec = played.last()
                repeat(n * bpf) { rec.write(buf.removeFirst().toInt()) }
                playedFrames += n
            }
        }
        last = now
    }

    @Synchronized override fun open(format: FormatSpec) {
        fmt = format; bpf = format.channels * format.encoding.containerBits / 8
        buf.clear(); playedFrames = 0; playing = false; opens += format; played += ByteArrayOutputStream(); digest.reset()
    }
    override open fun write(data: ByteArray, off: Int, len: Int): Int {
        advance()
        synchronized(this) {
            val room = (capacityFrames - buf.size / bpf) * bpf
            val n = minOf(room, len) / bpf * bpf
            for (i in off until off + n) buf.addLast(data[i])
            pass(data, off, n)
            return n
        }
    }
    @Synchronized override fun play() { advance(); playing = true }
    @Synchronized override fun pause() { advance(); playing = false }
    @Synchronized override fun flush() { buf.clear(); playedFrames = 0; digest.reset() }
    override fun playedFrames(): Long { advance(); return synchronized(this) { playedFrames } }
    override fun pendingFrames(): Long { advance(); return synchronized(this) { (buf.size / bpf).toLong() } }
    @Volatile var closes = 0
    override fun close() { closes++ }
}

class PlaybackEngineTest {
    private val tmp = createTempDirectory("fidelis-pb").toFile()
    @AfterTest fun cleanup() { tmp.deleteRecursively() }

    private fun hasFlac() = runCatching { ProcessBuilder("flac", "--version").start().waitFor() == 0 }.getOrDefault(false)

    private class Track(val raw: ByteArray, val flac: ByteArray, val bits: Int, val rate: Int)

    private fun track(seconds: Double, bits: Int, rate: Int, seed: Int): Track {
        val frames = (rate * seconds).toInt(); val bytes = bits / 8
        val raw = ByteArray(frames * 2 * bytes)
        val rnd = Random(seed); var p = 0
        val amp = (1 shl (bits - 1)) * 0.5
        for (i in 0 until frames) {
            val v = (sin(2 * PI * (200 + seed * 50) * i / rate) * amp).toInt() + rnd.nextInt(-20, 20)
            repeat(2) { for (b in 0 until bytes) raw[p++] = (v shr (8 * b)).toByte() }
        }
        val rf = File(tmp, "t$seed.raw").apply { writeBytes(raw) }
        val ff = File(tmp, "t$seed.flac")
        check(ProcessBuilder("flac", "-s", "-f", "--force-raw-format", "--endian=little", "--sign=signed", "--channels=2",
            "--bps=$bits", "--sample-rate=$rate", "-o", ff.path, rf.path).start().waitFor() == 0)
        return Track(raw, ff.readBytes(), bits, rate)
    }

    private fun item(i: Int, t: Track) = QueueItem("id$i", "Track $i") { ByteArraySource(t.flac) }

    /** Bit-perfect exact negotiator (what a cooperative DAC offers). */
    private val exact = OutputNegotiator { src -> OutputPlan(OutputMode.BIT_PERFECT, src, src, MixerSelection.None("test"), "test") }

    private class Recorder : PlaybackListener {
        val states = Collections.synchronizedList(mutableListOf<PlayState>())
        val changes = Collections.synchronizedList(mutableListOf<Int>())
        val decoded = Collections.synchronizedList(mutableListOf<Pair<Int, Md5Status>>())
        val errors = Collections.synchronizedList(mutableListOf<Int>())
        @Volatile var lastPos = 0L
        override fun onState(state: PlayState) { states += state }
        override fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) { changes += index }
        override fun onTrackDecoded(index: Int, item: QueueItem, md5: Md5Status) { decoded += index to md5 }
        override fun onError(index: Int, item: QueueItem?, error: Throwable) { errors += index }
        override fun onPosition(index: Int, positionMs: Long, durationMs: Long) { lastPos = positionMs }
    }

    private fun waitFor(timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) { check(System.currentTimeMillis() < end) { "timed out" }; Thread.sleep(10) }
    }

    @Test fun gaplessSameFormatIsOneBitExactStream() {
        assumeTrue(hasFlac())
        val a = track(1.0, 24, 96_000, 1); val b = track(0.7, 24, 96_000, 2)
        val sink = FakeSink(); val rec = Recorder()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf(item(0, a), item(1, b)))
            waitFor { PlayState.ENDED in rec.states }
        }
        assertEquals(1, sink.opens.size, "same format: no reopen between tracks")
        assertContentEquals(a.raw + b.raw, sink.played.single().toByteArray(), "gapless, bit-exact")
        assertEquals(listOf(0 to Md5Status.VERIFIED, 1 to Md5Status.VERIFIED), rec.decoded)
        assertEquals(listOf(0, 1), rec.changes)
    }

    @Test fun releaseOutputWhilePausedFreesTheDeviceAndPlayReopensIt() {
        assumeTrue(hasFlac())
        val a = track(2.0, 24, 96_000, 1)
        val sink = FakeSink(speed = 2.0); val rec = Recorder()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf(item(0, a)))
            waitFor { rec.lastPos > 200 }
            e.pause(); waitFor { PlayState.PAUSED in rec.states }
            val before = rec.lastPos
            e.releaseOutput()
            // What runs after the release (the app clears the bit-perfect preference there) sees the output closed.
            val closesSeen = java.util.concurrent.LinkedBlockingQueue<Int>()
            e.afterCommands { closesSeen.put(sink.closes) }
            assertEquals(1, closesSeen.poll(5, java.util.concurrent.TimeUnit.SECONDS), "the output is closed before the next step runs")
            waitFor { sink.closes >= 1 }
            Thread.sleep(150)
            assertEquals(1, sink.opens.size, "released, not reopened while paused")
            e.play()
            waitFor { sink.opens.size == 2 && rec.lastPos > before + 100 }
            assertTrue(rec.lastPos >= before, "resumes from where it paused")
            waitFor { PlayState.ENDED in rec.states }
        }
        assertTrue(rec.errors.isEmpty())
    }

    @Test fun formatChangeReopensAtTheNewRate() {
        assumeTrue(hasFlac())
        val a = track(0.5, 16, 44_100, 3); val b = track(0.5, 24, 192_000, 4)
        val sink = FakeSink(); val rec = Recorder()
        PlaybackEngine(sink, exact, rec).use { e ->
            e.setQueue(listOf(item(0, a), item(1, b)))
            waitFor { PlayState.ENDED in rec.states }
        }
        assertEquals(listOf(44_100, 192_000), sink.opens.map { it.sampleRate })
        assertEquals(listOf(PcmEncoding.PCM_16, PcmEncoding.PCM_24_PACKED), sink.opens.map { it.encoding })
        assertContentEquals(a.raw, sink.played[0].toByteArray())
        assertContentEquals(b.raw, sink.played[1].toByteArray())
    }

    @Test fun paddedContainerShiftsLosslessly() {
        assumeTrue(hasFlac())
        val a = track(0.2, 16, 48_000, 5)
        val padded = OutputNegotiator { src ->
            OutputPlan(OutputMode.BIT_PERFECT_PADDED, src, src.copy(encoding = PcmEncoding.PCM_32), MixerSelection.None("t"), "t")
        }
        val sink = FakeSink(); val rec = Recorder()
        PlaybackEngine(sink, padded, rec).use { e -> e.setQueue(listOf(item(0, a))); waitFor { PlayState.ENDED in rec.states } }
        val out = sink.played.single().toByteArray()
        assertEquals(a.raw.size * 2, out.size)
        for (i in 0 until a.raw.size / 2) {
            // 16-bit sample s becomes s << 16: two zero bytes, then the original two bytes.
            assertEquals(0, out[4 * i].toInt()); assertEquals(0, out[4 * i + 1].toInt())
            assertEquals(a.raw[2 * i], out[4 * i + 2]); assertEquals(a.raw[2 * i + 1], out[4 * i + 3])
        }
    }

    @Test fun dspPathIsProcessedLabelledAndResampled() {
        assumeTrue(hasFlac())
        val a = track(0.5, 16, 44_100, 9); val b = track(0.5, 16, 44_100, 10)
        val settings = com.fidelis.dsp.DspSettings(enabled = true, preset = com.fidelis.dsp.EqPreset("cut", preampDb = -6.0), outputRate = 48_000)
        val dspPlan = OutputNegotiator { src ->
            OutputPlan(OutputMode.DSP, src, FormatSpec(48_000, PcmEncoding.FLOAT, src.channels, 32), MixerSelection.None("dsp"), "dsp")
        }
        val sink = FakeSink(); val rec = Recorder()
        PlaybackEngine(sink, dspPlan, rec, positionIntervalMs = 20, dsp = DspRenderer.factory { settings }).use { e ->
            e.setQueue(listOf(item(0, a), item(1, b)))
            waitFor { PlayState.ENDED in rec.states }
            assertTrue(e.dspDescription!!.contains("resampled 44100 → 48000 Hz"))
            assertEquals(0, e.dspReport()!!.clippedSamples)
        }
        assertEquals(1, sink.opens.size, "same plan: gapless through the DSP path")
        val out = java.nio.ByteBuffer.wrap(sink.played.single().toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val frames = out.remaining() / 8
        // ~1 s of 44.1 kHz becomes ~1 s of 48 kHz.
        assertTrue(kotlin.math.abs(frames - 48_000) < 200, "frames=$frames")
        // −6 dB preamp: the 0.5 FS sine peaks near 0.25 FS.
        var peak = 0f
        while (out.remaining() >= 4) peak = maxOf(peak, kotlin.math.abs(out.float))
        assertTrue(peak in 0.22f..0.28f, "peak=$peak")
        assertEquals(listOf(0, 1), rec.changes)
        assertTrue(rec.lastPos in 400L..520L, "position follows the sink rate: ${rec.lastPos}")
    }

    @Test fun dspIntegerOutputIsDitheredInTheContainer() {
        assumeTrue(hasFlac())
        val a = track(0.2, 24, 48_000, 11)
        val settings = com.fidelis.dsp.DspSettings(enabled = true, preset = com.fidelis.dsp.EqPreset("cut", preampDb = -3.0))
        val plan24in32 = OutputNegotiator { src ->
            OutputPlan(OutputMode.DSP, src, FormatSpec(48_000, PcmEncoding.PCM_32, src.channels, 24), MixerSelection.None("dsp"), "dsp")
        }
        val sink = FakeSink(); val rec = Recorder()
        PlaybackEngine(sink, plan24in32, rec, dsp = DspRenderer.factory { settings }).use { e ->
            e.setQueue(listOf(item(0, a))); waitFor { PlayState.ENDED in rec.states }
        }
        val out = sink.played.single().toByteArray()
        assertEquals(a.raw.size / 3 * 4, out.size)
        // 24 valid bits MSB-aligned: the low byte is always zero.
        for (i in 0 until out.size / 4) assertEquals(0, out[4 * i].toInt())
    }

    @Test fun seekFlushesAndContinuesFromTheTarget() {
        assumeTrue(hasFlac())
        val a = track(3.0, 24, 48_000, 6)
        val sink = FakeSink(speed = 2.0); val rec = Recorder()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf(item(0, a)))
            waitFor { rec.lastPos > 100 }
            val before = sink.played.single().size()
            e.seekTo(2000)
            waitFor { PlayState.ENDED in rec.states }
            val all = sink.played.single().toByteArray()
            // After the seek the stream continues exactly at 2.000 s.
            val bpf = 6
            val tail = all.copyOfRange(all.size - (a.raw.size - 2 * 48_000 * bpf), all.size)
            assertContentEquals(a.raw.copyOfRange(2 * 48_000 * bpf, a.raw.size), tail)
            assertTrue(before > 0)
        }
        assertEquals(Md5Status.INCOMPLETE, rec.decoded.single().second, "a seeked decode is never claimed verified")
    }

    @Test fun pauseStopsAndResumeContinues() {
        assumeTrue(hasFlac())
        val a = track(2.0, 16, 44_100, 7)
        val sink = FakeSink(speed = 4.0); val rec = Recorder()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf(item(0, a)))
            waitFor { rec.lastPos > 50 }
            e.pause()
            waitFor { PlayState.PAUSED in rec.states }
            val p1 = sink.playedFrames(); Thread.sleep(150)
            assertEquals(p1, sink.playedFrames(), "nothing plays while paused")
            e.play()
            waitFor { PlayState.ENDED in rec.states }
        }
        assertContentEquals(a.raw, sink.played.single().toByteArray())
    }

    @Test fun brokenFileIsSkipped() {
        assumeTrue(hasFlac())
        val good = track(0.3, 16, 44_100, 8)
        val bad = QueueItem("bad", "Broken") { ByteArraySource("not a flac file".toByteArray()) }
        val sink = FakeSink(); val rec = Recorder()
        PlaybackEngine(sink, exact, rec).use { e -> e.setQueue(listOf(bad, item(1, good))); waitFor { PlayState.ENDED in rec.states } }
        assertEquals(listOf(0), rec.errors)
        assertContentEquals(good.raw, sink.played.single().toByteArray())
    }

    @Test fun nextAndRepeatOne() {
        assumeTrue(hasFlac())
        val a = track(2.0, 16, 44_100, 9); val b = track(0.3, 16, 44_100, 10)
        val sink = FakeSink(speed = 2.0); val rec = Recorder()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf(item(0, a), item(1, b)))
            waitFor { 0 in rec.changes }
            e.next()
            waitFor { 1 in rec.changes }
            e.setRepeat(RepeatMode.ONE)
            waitFor { rec.decoded.count { it.first == 1 } >= 2 } // track 1 decoded again
            e.stop()
            waitFor { PlayState.IDLE in rec.states }
        }
    }
}

class ReopenTest {
    @Test fun reopenKeepsPositionAndStaysPaused() {
        assumeTrue(runCatching { ProcessBuilder("flac", "--version").start().waitFor() == 0 }.getOrDefault(false))
        val dir = createTempDirectory("fidelis-reopen").toFile()
        try {
            val rate = 44_100; val frames = rate * 3
            val raw = ByteArray(frames * 4).also { Random(3).nextBytes(it) }
            val rf = File(dir, "r.raw").apply { writeBytes(raw) }; val ff = File(dir, "r.flac")
            check(ProcessBuilder("flac", "-s", "--force-raw-format", "--endian=little", "--sign=signed", "--channels=2",
                "--bps=16", "--sample-rate=$rate", "-o", ff.path, rf.path).start().waitFor() == 0)
            val sink = FakeSink(speed = 2.0)
            val states = Collections.synchronizedList(mutableListOf<PlayState>())
            val posRef = java.util.concurrent.atomic.AtomicLong(0)
            val l = object : PlaybackListener {
                override fun onState(state: PlayState) { states += state }
                override fun onPosition(index: Int, positionMs: Long, durationMs: Long) { posRef.set(positionMs) }
            }
            val neg = OutputNegotiator { src -> OutputPlan(OutputMode.BIT_PERFECT, src, src, MixerSelection.None("t"), "t") }
            PlaybackEngine(sink, neg, l, positionIntervalMs = 20).use { e ->
                e.setQueue(listOf(QueueItem("a", "A") { ByteArraySource(ff.readBytes()) }))
                val end = System.currentTimeMillis() + 10_000
                while (posRef.get() < 800 && System.currentTimeMillis() < end) Thread.sleep(10)
                e.pause(); e.reopen()
                Thread.sleep(300)
                assertEquals(PlayState.PAUSED, states.last())
                assertEquals(2, sink.opens.size, "sink reopened for the new device")
                val p = posRef.get()
                assertTrue(p >= 700, "position kept: $p")
                Thread.sleep(200)
                assertEquals(0, sink.played.last().size(), "nothing plays after reopen until play()")
                e.play()
                while (states.last() != PlayState.ENDED && System.currentTimeMillis() < end + 10_000) Thread.sleep(10)
                val tail = sink.played.last().toByteArray()
                // Resumed exactly where the reopen left off, to the end.
                assertContentEquals(raw.copyOfRange(raw.size - tail.size, raw.size), tail)
                assertTrue(tail.size < raw.size)
            }
        } finally { dir.deleteRecursively() }
    }
}
