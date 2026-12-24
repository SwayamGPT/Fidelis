package com.fidelis.stream

import com.fidelis.audio.api.FormatSpec
import com.fidelis.audio.api.MixerSelection
import com.fidelis.audio.api.OutputMode
import com.fidelis.audio.api.OutputPlan
import com.fidelis.codec.flac.ByteSource
import com.fidelis.playback.OutputNegotiator
import com.fidelis.playback.PcmSink
import com.fidelis.playback.PlayState
import com.fidelis.playback.PlaybackEngine
import com.fidelis.playback.PlaybackListener
import com.fidelis.playback.QueueItem
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The release soak (spec "Verification"): mixed streamed (fake network) and local playback with seeks,
 * track changes, evictions and two streams at once, for `fidelis.soak.minutes` (CI: 120; a short smoke run
 * by default). It must show no deadlock, no stale audio, a bounded cache and steady memory.
 */
class SoakTest {
    private val minutes = (System.getProperty("fidelis.soak.minutes") ?: "0.25").toDouble()

    /** 16-bit stereo WAV whose samples encode their frame index plus [base] (so another track's audio is detectable). */
    private fun wav(frames: Int, base: Int): ByteArray {
        val pcm = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) { val v = i + base; pcm.putShort((v and 0x7FFF).toShort()); pcm.putShort(((v ushr 15) and 0x7FFF).toShort()) }
        val data = pcm.array()
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(44100).putInt(44100 * 4).putShort(4).putShort(16)
        h.put("data".toByteArray()).putInt(data.size)
        return h.array() + data
    }

    private class Mem(private val b: ByteArray) : ByteSource {
        override val length get() = b.size.toLong()
        override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
            if (position >= b.size) return -1
            val n = minOf(len.toLong(), b.size - position).toInt(); System.arraycopy(b, position.toInt(), dst, off, n); return n
        }
        override fun close() {}
    }

    /** Plays at [speed]× real time; keeps the frame indices it played. */
    private class Sink(private val speed: Double) : PcmSink {
        val played = Collections.synchronizedList(mutableListOf<IntArray>())
        private val cur = ByteArrayOutputStream()
        private val buf = java.util.ArrayDeque<Byte>()
        private var playing = false; private var playedFrames = 0L; private var last = System.nanoTime()
        @Synchronized private fun advance() {
            val now = System.nanoTime()
            if (playing) { val n = minOf(((now - last) / 1e9 * 44100 * speed).toLong(), (buf.size / 4).toLong()).toInt(); repeat(n * 4) { cur.write(buf.removeFirst().toInt()) }; playedFrames += n }
            last = now
        }
        @Synchronized fun drain(): IntArray {
            advance()
            val b = ByteBuffer.wrap(cur.toByteArray()).order(ByteOrder.LITTLE_ENDIAN); cur.reset()
            return IntArray(b.remaining() / 4) { val l = b.short.toInt() and 0x7FFF; val r = b.short.toInt() and 0x7FFF; l or (r shl 15) }
        }
        @Synchronized override fun open(format: FormatSpec) { buf.clear(); playedFrames = 0; playing = false; cur.write(byteArrayOf(-1, -1, -1, -1)) } // a marker frame: a new run starts
        override fun write(data: ByteArray, off: Int, len: Int): Int { advance(); synchronized(this) { val room = (8192 - buf.size / 4) * 4; val n = minOf(room, len) / 4 * 4; for (i in off until off + n) buf.addLast(data[i]); return n } }
        @Synchronized override fun play() { advance(); playing = true }
        @Synchronized override fun pause() { advance(); playing = false }
        @Synchronized override fun flush() { buf.clear(); playedFrames = 0; cur.write(byteArrayOf(-1, -1, -1, -1)) }
        override fun playedFrames(): Long { advance(); return synchronized(this) { playedFrames } }
        override fun pendingFrames(): Long { advance(); return synchronized(this) { (buf.size / 4).toLong() } }
        override fun close() {}
    }

    private class Rec : PlaybackListener {
        @Volatile var state = PlayState.IDLE
        override fun onState(state: PlayState) { this.state = state }
        override fun onTrackChanged(index: Int, item: QueueItem, plan: OutputPlan) {}
        override fun onError(index: Int, item: QueueItem?, error: Throwable) {}
    }

    @Test fun mixed_streaming_and_local_playback_stays_correct_bounded_and_steady() {
        val exact = OutputNegotiator { src -> OutputPlan(OutputMode.BIT_PERFECT, src, src, MixerSelection.None("soak"), "soak") }
        val frames = 44100 * 4
        val marker = (0x7FFF shl 15) or 0x7FFF
        val behaviors = listOf(FakeBehavior(bytesPerSecond = 1_500_000, jitterMs = 2), FakeBehavior(outOfOrderWindow = 4, missingProbability = 0.2),
            FakeBehavior(bytesPerSecond = 800_000, stallEveryBlocks = 20, stallMs = 300), FakeBehavior())
        val p = FakeStreamProvider()
        val dir = tempRoot()
        // A small cache: with 12 sources of ~700 KB, entries are evicted all the time.
        val quota = 4L shl 20
        val c = StreamController(RealFileOps(), dir, testPolicy(quota = quota, reservedMin = 1L shl 20).copy(progressTimeoutNanos = 2_000_000_000, readDeadlineNanos = 10_000_000_000), listOf(p))
        val tracks = (0 until 12).map { i -> wav(frames, base = i * 1_000_000).also { p.addContent("s$i", it, behaviors[i % behaviors.size], bitrateBps = 1_411_200) } }
        val locals = (0 until 4).map { i -> wav(frames, base = (20 + i) * 1_000_000) }
        val rng = Random(11)
        val end = System.currentTimeMillis() + (minutes * 60_000).toLong()
        val heap = mutableListOf<Long>()
        var rounds = 0; var seeks = 0; var nexts = 0; var framesChecked = 0L
        val mx = ManagementFactory.getMemoryMXBean()
        while (System.currentTimeMillis() < end || rounds < 2) {
            rounds++
            val sink = Sink(speed = 8.0); val rec = Rec()
            // Queue: streamed and local items mixed; each item's frames carry its own base.
            val picks = (0 until 5).map { if (rng.nextInt(4) == 0) -1 - rng.nextInt(locals.size) else rng.nextInt(tracks.size) }
            val bases = picks.map { if (it >= 0) it * 1_000_000 else (20 + (-1 - it)) * 1_000_000 }.toSet()
            val items = picks.mapIndexed { k, i ->
                if (i >= 0) StreamItem(c, "fake", "s$i").queueItem("q$rounds-$k", "S$i")
                else QueueItem("l$rounds-$k", "L", "", "", open = { Mem(locals[-1 - i]) })
            }
            val starts = mutableSetOf<Int>()
            bases.forEach { starts += it }
            val engine = PlaybackEngine(sink, exact, rec, positionIntervalMs = 20)
            val t = Thread {
                engine.setQueue(items)
                repeat(rng.nextInt(8, 20)) {
                    Thread.sleep(rng.nextLong(30, 250))
                    when (rng.nextInt(10)) {
                        in 0..4 -> { val ms = rng.nextLong(0, 3900); synchronized(starts) { bases.forEach { b -> starts += b + (ms * 44100 / 1000).toInt() } }; engine.seekTo(ms); seeks++ }
                        in 5..6 -> { engine.next(); nexts++ }
                        7 -> { engine.pause(); Thread.sleep(rng.nextLong(10, 100)); engine.play() }
                        else -> {}
                    }
                }
                Thread.sleep(300)
                engine.close()
            }.apply { start() }
            t.join(120_000)
            if (t.isAlive) fail("deadlock in round $rounds:\n" + ManagementFactory.getThreadMXBean().dumpAllThreads(true, true).joinToString("\n"))
            items.forEach { it.stream?.release() }
            // No stale audio: every run of consecutive frames starts at a track start or a seek target, and
            // every frame belongs to a track of this queue.
            val idx = sink.drain()
            for (i in idx.indices) {
                val v = idx[i]
                if (v == marker) continue
                val base = v / 1_000_000 * 1_000_000
                if (base !in bases || v - base >= frames) fail("round $rounds: frame $v belongs to no track of this queue")
                val runStart = i == 0 || idx[i - 1] == marker || idx[i - 1] + 1 != v
                // A seek lands within one frame block of its target (the engine aligns to a decodable frame).
                if (runStart && synchronized(starts) { starts.none { s -> v >= s && v - s < 4096 } }) fail("round $rounds: a run starts at $v, not at a track start or a seek")
                framesChecked++
            }
            c.checkInvariants()
            val disk = File(dir).walkTopDown().filter { it.isFile }.sumOf { it.length() }
            assertTrue(disk <= quota + (128L shl 20) + (1L shl 20), "the cache stays bounded: $disk bytes on disk")
            System.gc(); Thread.sleep(20)
            heap += mx.heapMemoryUsage.used
        }
        c.close()
        val q = maxOf(1, heap.size / 4)
        val first = heap.take(q).average(); val last = heap.takeLast(q).average()
        val summary = "soak: %.2f min, %d rounds, %d seeks, %d track changes, %d frames checked, heap first-quarter %.1f MB, last-quarter %.1f MB"
            .format(java.util.Locale.ROOT, minutes, rounds, seeks, nexts, framesChecked, first / 1e6, last / 1e6)
        println(summary)
        assertTrue(framesChecked > 0)
        assertTrue(last <= first * 1.5 + 32e6, "memory is steady: $summary")
    }
}
