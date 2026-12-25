package com.fidelis.stream

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.playback.OutputNegotiator
import com.fidelis.playback.PcmSink
import com.fidelis.playback.PlayState
import com.fidelis.playback.PlaybackEngine
import com.fidelis.playback.PlaybackListener
import com.fidelis.playback.QueueItem
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Gate 2: the engine over real streams (C7): BUFFERING, seeks, loss and retry, next-track pre-buffering. */
class StreamingPlaybackTest {
    /** 16-bit stereo 44.1 kHz WAV whose samples encode their own frame index (L = low 15 bits, R = high). */
    private fun wav(frames: Int, offset: Int = 0): Pair<ByteArray, ByteArray> {
        val pcm = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) { val v = i + offset; pcm.putShort((v and 0x7FFF).toShort()); pcm.putShort(((v ushr 15) and 0x7FFF).toShort()) }
        val data = pcm.array()
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(44100).putInt(44100 * 4).putShort(4).putShort(16)
        h.put("data".toByteArray()).putInt(data.size)
        return (h.array() + data) to data
    }

    private fun indices(pcm: ByteArray): IntArray {
        val b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        return IntArray(pcm.size / 4) { val l = b.short.toInt() and 0x7FFF; val r = b.short.toInt() and 0x7FFF; l or (r shl 15) }
    }

    /** Plays at [speed]× real time into one recording per open. */
    private class Sink(private val speed: Double = 4.0, private val capacityFrames: Int = 8192) : PcmSink {
        val opens = Collections.synchronizedList(mutableListOf<FormatSpec>())
        val played = Collections.synchronizedList(mutableListOf<ByteArrayOutputStream>())
        private var bpf = 4; private var rate = 44100
        private val buf = java.util.ArrayDeque<Byte>()
        private var playing = false; private var playedFrames = 0L; private var last = System.nanoTime()
        @Synchronized private fun advance() {
            val now = System.nanoTime()
            if (playing && played.isNotEmpty()) {
                val n = minOf(((now - last) / 1e9 * rate * speed).toLong(), (buf.size / bpf).toLong()).toInt()
                val rec = played.last(); repeat(n * bpf) { rec.write(buf.removeFirst().toInt()) }; playedFrames += n
            }
            last = now
        }
        @Synchronized override fun open(format: FormatSpec) { rate = format.sampleRate; bpf = format.channels * format.encoding.containerBits / 8; buf.clear(); playedFrames = 0; playing = false; opens += format; played += ByteArrayOutputStream() }
        override fun write(data: ByteArray, off: Int, len: Int): Int { advance(); synchronized(this) { val room = (capacityFrames - buf.size / bpf) * bpf; val n = minOf(room, len) / bpf * bpf; for (i in off until off + n) buf.addLast(data[i]); return n } }
        @Synchronized override fun play() { advance(); playing = true }
        @Synchronized override fun pause() { advance(); playing = false }
        @Synchronized override fun flush() { buf.clear(); playedFrames = 0 }
        override fun playedFrames(): Long { advance(); return synchronized(this) { playedFrames } }
        override fun pendingFrames(): Long { advance(); return synchronized(this) { (buf.size / bpf).toLong() } }
        override fun close() {}
        fun all(): ByteArray = synchronized(played) { played.fold(ByteArray(0)) { a, b -> a + b.toByteArray() } }
    }

    private class Rec : PlaybackListener {
        val states = Collections.synchronizedList(mutableListOf<PlayState>())
        val changes = Collections.synchronizedList(mutableListOf<Int>())
        val errors = Collections.synchronizedList(mutableListOf<Int>())
        val messages = Collections.synchronizedList(mutableListOf<String>())
        @Volatile var state = PlayState.IDLE
        override fun onState(state: PlayState) { states += state; this.state = state }
        override fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) { changes += index }
        override fun onError(index: Int, item: QueueItem?, error: Throwable) { errors += index; messages += if (error is RuntimeException && error !is StreamUnavailableException) error.stackTraceToString().take(1500) else error.toString() }
    }

    /** Where a stream is, for a timeout message: still opening, or its status (state, ranges, ahead, note). */
    private fun where(q: QueueItem): String {
        val s = q.stream as? StreamItem ?: return "not a stream"
        val h = s.handleOrNull() ?: return "still opening (no handle yet)"
        val st = h.status()
        return "open: ${st.state}, ranges ${st.bufferedRanges}, ahead ${st.bufferedAheadBytes} B / ${st.bufferedAheadSeconds} s, note ${st.note}"
    }

    private val exact = OutputNegotiator { src -> OutputPlan(OutputMode.BIT_PERFECT, src, src, MixerSelection.None("test"), "test") }

    private fun controller(p: FakeStreamProvider) = StreamController(RealFileOps(), tempRoot(), testPolicy(quota = 64L shl 20, reservedMin = 8L shl 20).copy(progressTimeoutNanos = 2_000_000_000, readDeadlineNanos = 10_000_000_000), listOf(p))

    @Test fun a_slow_stream_buffers_and_plays_every_sample_exactly() {
        val (file, pcm) = wav(44100 * 3)
        val p = FakeStreamProvider().apply { addContent("a", file, FakeBehavior(bytesPerSecond = 300_000, jitterMs = 2), bitrateBps = 1_411_200) }
        val c = controller(p)
        val sink = Sink(speed = 4.0); val rec = Rec()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf(StreamItem(c, "fake", "a").queueItem("a", "A")))
            waitUntil(30_000, "end") { rec.state == PlayState.ENDED }
        }
        assertTrue(PlayState.BUFFERING in rec.states, "the stream was slower than playback: ${rec.states}")
        assertEquals(1, sink.opens.size)
        assertContentEquals(pcm, sink.all(), "every sample, in order, no gap, no garbage")
        assertTrue(rec.errors.isEmpty())
        c.close()
    }

    @Test fun repeated_seeks_never_play_stale_audio() {
        val frames = 44100 * 8
        val (file, _) = wav(frames)
        val p = FakeStreamProvider().apply { addContent("a", file, FakeBehavior(bytesPerSecond = 2_000_000, outOfOrderWindow = 3)) }
        val c = controller(p)
        val sink = Sink(speed = 1.0); val rec = Rec()
        val targets = mutableListOf(0)
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            val qa = StreamItem(c, "fake", "a").queueItem("a", "A")
            e.setQueue(listOf(qa))
            runCatching { waitUntil(20_000, "playing") { rec.state == PlayState.PLAYING } }
                .onFailure { throw AssertionError("never started: states ${rec.states}, errors ${rec.messages}; stream a: ${where(qa)}", it) }
            val rnd = kotlin.random.Random(7)
            repeat(12) {
                Thread.sleep(rnd.nextLong(20, 120))
                val ms = rnd.nextLong(0, 7000)
                targets += (ms * 44100 / 1000).toInt()
                e.seekTo(ms)
            }
            // The last seek plays before the pause (a slow runner may still be buffering after a fixed delay).
            Thread.sleep(100)
            // Playing, or already played to the end (the last target can be 1 s before the end of this 8 s track).
            runCatching { waitUntil(20_000, "playing after the last seek") { rec.state == PlayState.PLAYING || rec.state == PlayState.ENDED } }.onFailure {
                val st = c.entry(SourceKey("fake", "a"))?.let { en -> "complete=${en.complete} blocks=${en.bitmap().cardinality()}" }
                throw AssertionError("stuck after the last seek: state ${rec.state}, last states ${rec.states.takeLast(12)}, entry $st, errors ${rec.messages}, targets $targets", it)
            }
            Thread.sleep(500)
            e.pause()
        }
        // The output is a series of contiguous runs; every run starts at a requested position.
        val idx = indices(sink.all())
        assertTrue(idx.isNotEmpty())
        var runs = 0
        for (i in idx.indices) {
            if (i == 0 || idx[i] != idx[i - 1] + 1) {
                runs++
                assertTrue(idx[i] in targets, "a run starts at frame ${idx[i]}, not a seek target: stale audio (targets $targets)")
            }
        }
        assertTrue(runs >= 2)
        c.close()
    }

    @Test fun a_source_lost_mid_track_waits_for_retry_and_never_skips() {
        val (file, pcm) = wav(44100 * 10) // 1.76 MB: playback starts (5 s buffered) before the loss at 1.2 MB
        val (file2, _) = wav(44100, offset = 1_000_000)
        val p = FakeStreamProvider().apply {
            addContent("a", file, FakeBehavior(bytesPerSecond = 600_000, disconnectAfterBlocks = 300, disconnectPermanent = true))
            addContent("b", file2, FakeBehavior())
        }
        val c = controller(p)
        val sink = Sink(speed = 2.0); val rec = Rec()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            val qa = StreamItem(c, "fake", "a").queueItem("a", "A")
            e.setQueue(listOf(qa, StreamItem(c, "fake", "b").queueItem("b", "B")))
            runCatching { waitUntil(20_000, "source unavailable") { rec.state == PlayState.SOURCE_UNAVAILABLE } }
                .onFailure { throw AssertionError("states ${rec.states}, errors ${rec.errors} ${rec.messages}, changes ${rec.changes}; stream a: ${where(qa)}", it) }
            Thread.sleep(300)
            assertFalse(1 in rec.changes, "never skipped to the next track")
            p.sources["a"] = p.sources["a"]!!.copy(behavior = FakeBehavior(bytesPerSecond = 2_000_000))
            e.retry()
            runCatching { waitUntil(30_000, "track b") { 1 in rec.changes } }
                .onFailure { throw AssertionError("after retry: states ${rec.states}, errors ${rec.messages}, changes ${rec.changes}, frames ${sink.all().size / 4}", it) }
            assertTrue(rec.messages.none { "cancelled" in it }, "a cancelled read is never reported: ${rec.messages}")
        }
        // Track a's audio: contiguous apart from the retry point, which resumes within a few ms of where it stopped.
        val all = indices(sink.all())
        val idx = all.filter { it < 1_000_000 }
        check(idx.isNotEmpty()) { "no frames of a: states ${rec.states} errors ${rec.messages} changes ${rec.changes} opens ${sink.opens.size} frames ${all.size} first ${all.take(3)}" }
        var jumps = 0
        for (i in 1 until idx.size) if (idx[i] != idx[i - 1] + 1) { jumps++; assertTrue(kotlin.math.abs(idx[i] - idx[i - 1]) < 4410, "resumed near the stop: ${idx[i - 1]} → ${idx[i]}") }
        assertTrue(jumps <= 1)
        assertEquals(pcm.size / 4 - 1, idx.last(), "track a played to its end")
        c.close()
    }

    @Test fun the_next_track_prebuffers_and_follows_gaplessly() {
        val (fa, pa) = wav(44100 * 2)
        val (fb, pb) = wav(44100, offset = 1_000_000)
        val p = FakeStreamProvider().apply { addContent("a", fa, FakeBehavior(bytesPerSecond = 3_000_000)); addContent("b", fb, FakeBehavior(bytesPerSecond = 3_000_000)) }
        val c = controller(p)
        val sink = Sink(speed = 2.0); val rec = Rec()
        var startsDuringA = -1
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf(StreamItem(c, "fake", "a").queueItem("a", "A"), StreamItem(c, "fake", "b").queueItem("b", "B")))
            waitUntil(20_000, "b's transfer") { p.starts.get() >= 2 }
            startsDuringA = if (1 in rec.changes) -1 else p.starts.get()
            waitUntil(20_000, "end") { rec.state == PlayState.ENDED }
        }
        assertEquals(2, startsDuringA, "b started transferring while a was still playing")
        assertEquals(1, sink.opens.size, "same format: one open")
        assertContentEquals(pa + pb, sink.all(), "gapless and exact across the transition")
        c.close()
    }

    @Test fun an_unavailable_next_track_is_skipped_with_a_notice() {
        val (fa, pa) = wav(44100)
        val (fc, pc) = wav(44100, offset = 2_000_000)
        val p = FakeStreamProvider().apply { addContent("a", fa); addContent("c", fc) } // "b" does not exist
        val c = controller(p)
        val sink = Sink(speed = 3.0); val rec = Rec()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf("a", "b", "c").map { StreamItem(c, "fake", it).queueItem(it, it) })
            waitUntil(20_000, "end") { rec.state == PlayState.ENDED }
        }
        assertTrue(1 in rec.errors, "a notice for the skipped track")
        assertEquals(listOf(0, 2), rec.changes.distinct())
        assertContentEquals(pa + pc, sink.all())
        c.close()
    }

    @Test fun commands_stay_responsive_while_waiting_for_a_header() {
        val (fa, _) = wav(44100 * 2)
        val p = FakeStreamProvider().apply { addContent("a", fa, FakeBehavior(bytesPerSecond = 5_000)) }
        val c = controller(p)
        val sink = Sink(); val rec = Rec()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf(StreamItem(c, "fake", "a").queueItem("a", "A")))
            waitUntil(2_000, "buffering") { rec.state == PlayState.BUFFERING }
            val t0 = System.nanoTime()
            e.pause()
            waitUntil(1_000, "paused") { rec.state == PlayState.PAUSED }
            assertTrue(System.nanoTime() - t0 < 300_000_000, "pause answered within 300 ms while the header is missing")
            e.play()
            waitUntil(1_000, "buffering again") { rec.state == PlayState.BUFFERING }
            e.stop()
            waitUntil(1_000, "idle") { rec.state == PlayState.IDLE }
        }
        c.close()
    }

    @Test fun pause_and_seek_while_paused_follow_the_c7_table() {
        val (fa, _) = wav(44100 * 6)
        val p = FakeStreamProvider().apply { addContent("a", fa, FakeBehavior(bytesPerSecond = 3_000_000)) }
        val c = controller(p)
        val sink = Sink(speed = 1.0); val rec = Rec()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            val q = StreamItem(c, "fake", "a").queueItem("a", "A")
            e.setQueue(listOf(q))
            waitUntil(10_000, "playing", { "(state ${rec.state}, sink ${sink.all().size} bytes, ${where(q)})" }) { rec.state == PlayState.PLAYING }
            e.pause(); waitUntil(1_000, "paused") { rec.state == PlayState.PAUSED }
            e.seekTo(4000); Thread.sleep(200)
            assertEquals(PlayState.PAUSED, rec.state, "a seek while paused stays paused")
            e.play(); waitUntil(5_000, "playing") { rec.state == PlayState.PLAYING }
            Thread.sleep(400)
        }
        val idx = indices(sink.all())
        assertTrue(idx.any { it >= 4000 * 441 / 10 }, "resumed at the new position")
        c.close()
    }

    @Test fun a_stalled_peer_shows_retry_required_then_resumes_by_itself() {
        val (file, pcm) = wav(44100 * 8)
        val p = FakeStreamProvider().apply { addContent("a", file, FakeBehavior(bytesPerSecond = 1_500_000, disconnectAfterBlocks = 250, disconnectPermanent = false, stallMs = 4_000)) }
        val c = StreamController(RealFileOps(), tempRoot(), testPolicy(quota = 64L shl 20, reservedMin = 8L shl 20).copy(progressTimeoutNanos = 300_000_000), listOf(p))
        val sink = Sink(speed = 2.0); val rec = Rec()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20).use { e ->
            e.setQueue(listOf(StreamItem(c, "fake", "a").queueItem("a", "A")))
            waitUntil(30_000, "end") { rec.state == PlayState.ENDED }
        }
        assertTrue(PlayState.RETRY_REQUIRED in rec.states, "the stall was shown: ${rec.states}")
        assertTrue(rec.errors.isEmpty(), "a stall is not an error: ${rec.messages}")
        assertContentEquals(pcm, sink.all(), "the late data resumed playback with every sample in place")
        c.close()
    }

    /**
     * C7 with crossfade on: the incoming track is not ready when the fade starts, so the fade is abandoned. Its
     * mixed part still plays and the incoming track loses nothing, so the output is exactly A + B − fade. (The
     * old engine discarded the half-mixed buffer: short by up to a whole fade, as Windows CI caught.)
     */
    @Test fun an_abandoned_crossfade_loses_no_audio() {
        val (fa, _) = wav(44100 * 2)
        val (fb, _) = wav(44100 * 2, offset = 1_000_000)
        val p = FakeStreamProvider().apply { addContent("a", fa, FakeBehavior(bytesPerSecond = 4_000_000)); addContent("b", fb, FakeBehavior(bytesPerSecond = 90_000)) }
        val c = controller(p)
        val sink = Sink(speed = 4.0); val rec = Rec()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20, crossfadeMs = { 300 }).use { e ->
            e.setQueue(listOf(StreamItem(c, "fake", "a").queueItem("a", "A"), StreamItem(c, "fake", "b").queueItem("b", "B")))
            waitUntil(60_000, "end") { rec.state == PlayState.ENDED }
        }
        assertTrue(PlayState.BUFFERING in rec.states, "track b was not ready at the transition: ${rec.states}")
        val frames = sink.all().size / 4
        val expected = 44100 * 4 - 44100 * 3 / 10
        assertTrue(frames in expected - 2048..expected + 2048, "frames $frames, expected about $expected (A + B − fade)")
        c.close()
    }

    @Test fun crossfade_works_between_two_streams() {
        val (fa, _) = wav(44100 * 2)
        val (fb, _) = wav(44100 * 2, offset = 1_000_000)
        val p = FakeStreamProvider().apply { addContent("a", fa, FakeBehavior(bytesPerSecond = 2_000_000)); addContent("b", fb, FakeBehavior(bytesPerSecond = 2_000_000)) }
        val c = controller(p)
        val sink = Sink(speed = 3.0); val rec = Rec()
        PlaybackEngine(sink, exact, rec, positionIntervalMs = 20, crossfadeMs = { 300 }).use { e ->
            e.setQueue(listOf(StreamItem(c, "fake", "a").queueItem("a", "A"), StreamItem(c, "fake", "b").queueItem("b", "B")))
            waitUntil(30_000, "end") { rec.state == PlayState.ENDED }
        }
        assertEquals(listOf(0, 1), rec.changes.distinct())
        assertTrue(rec.errors.isEmpty(), "${rec.messages}")
        // A crossfade overlaps the tracks: the output is shorter than both together by the fade length.
        val frames = sink.all().size / 4
        assertTrue(frames in (44100 * 4 - 44100 * 3 / 10 - 2048)..(44100 * 4), "frames $frames")
        c.close()
    }
}
