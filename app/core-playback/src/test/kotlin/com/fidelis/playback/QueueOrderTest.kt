package com.fidelis.playback

import com.fidelis.audio.api.PcmEncoding
import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.FlacWriter
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class QueueOrderTest {
    private fun items(n: Int) = List(n) { i -> QueueItem("id$i", "T$i") { error("not opened") } }

    @Test fun shuffleKeepsTheCurrentFirstAndUnshuffleRestores() {
        val q = items(20)
        val s = QueueOrder.shuffled(q, 7, Random(1))
        assertEquals("id7", s[0].id); assertEquals(q.map { it.id }.toSet(), s.map { it.id }.toSet())
        assertNotEquals(q.map { it.id }, s.map { it.id })
        val back = QueueOrder.unshuffled(q, s.drop(3) + QueueItem("new", "N") { error("") })
        assertEquals(q.map { it.id }.filter { id -> s.drop(3).any { it.id == id } } + "new", back.map { it.id })
        assertEquals(listOf("id0", "id2", "id1"), QueueOrder.move(items(3), 1, 2).map { it.id })
        assertEquals(listOf("id0", "x", "id1", "id2"), QueueOrder.playNext(items(3), 0, listOf(QueueItem("x", "X") { error("") })).map { it.id })
    }

    /** Reordering while playing: the playing track continues uninterrupted and the next one follows the new order. */
    @Test fun replaceQueueDoesNotInterruptAndFollowsTheNewOrder() {
        fun track(v: Int): ByteArray = ByteArrayOutputStream().also { FlacWriter.write(it, IntArray(44100 / 2 * 2) { v + it % 3 }, 44100, 2, 16) }.toByteArray()
        val files = List(4) { track(1000 * (it + 1)) }
        val q = List(4) { i -> QueueItem("t$i", "T$i") { ByteArraySource(files[i]) } }
        val sink = FakeSink(speed = 1.0)
        val changes = java.util.concurrent.CopyOnWriteArrayList<String>()
        val states = java.util.concurrent.CopyOnWriteArrayList<PlayState>()
        var lastQueue: List<QueueItem> = emptyList()
        val l = object : PlaybackListener {
            override fun onState(state: PlayState) { states += state }
            override fun onTrackChanged(index: Int, item: QueueItem, plan: com.fidelis.audio.api.OutputPlan) { changes += item.id }
            override fun onQueueChanged(items: List<QueueItem>, index: Int) { lastQueue = items }
        }
        PlaybackEngine(sink, object : OutputNegotiator {
            override fun plan(source: com.fidelis.audio.api.FormatSpec) = com.fidelis.audio.api.OutputPlan(com.fidelis.audio.api.OutputMode.BIT_PERFECT, source,
                com.fidelis.audio.api.FormatSpec(source.sampleRate, PcmEncoding.PCM_16, source.channels, 16), com.fidelis.audio.api.MixerSelection.None("t"), "t")
        }, l).use { e ->
            e.setQueue(q, 0)
            Thread.sleep(150)
            e.replaceQueue(listOf(q[0], q[3], q[2], q[1]))
            val until = System.currentTimeMillis() + 15_000
            while (PlayState.ENDED !in states && System.currentTimeMillis() < until) Thread.sleep(20)
        }
        assertTrue(PlayState.ENDED in states)
        assertEquals(listOf("t0", "t3", "t2", "t1"), changes.toList())
        assertEquals(listOf("t0", "t3", "t2", "t1"), lastQueue.map { it.id })
        assertEquals(1, sink.opens.size, "one stream: the reorder did not restart the output")
        // The samples arrive in the new order without a gap: levels 1000, 4000, 3000, 2000.
        val b = sink.played.single().toByteArray()
        val levels = (0 until 4).map { t -> val off = (t * 22050 + 1000) * 4; (b[off].toInt() and 0xFF) or (b[off + 1].toInt() shl 8) }
        assertEquals(listOf(1000, 4000, 3000, 2000), levels.map { it / 1000 * 1000 })
    }

    /** "Play next" and "Add to queue" are placed by the engine, after the track it is actually playing. */
    @Test fun insertNextAndAppendFollowThePlayingTrack() {
        fun track(v: Int, s: Double): ByteArray = ByteArrayOutputStream().also { FlacWriter.write(it, IntArray((44100 * s).toInt() * 2) { v + it % 3 }, 44100, 2, 16) }.toByteArray()
        val files = List(3) { track(1000 * (it + 1), 1.0) }
        val q = List(3) { i -> QueueItem("t$i", "T$i") { ByteArraySource(files[i]) } }
        val x = track(7000, 0.5).let { f -> QueueItem("x", "X") { ByteArraySource(f) } }
        val y = track(8000, 0.5).let { f -> QueueItem("y", "Y") { ByteArraySource(f) } }
        val changes = java.util.concurrent.CopyOnWriteArrayList<String>()
        val states = java.util.concurrent.CopyOnWriteArrayList<PlayState>()
        var lastQueue: List<QueueItem> = emptyList()
        val l = object : PlaybackListener {
            override fun onState(state: PlayState) { states += state }
            override fun onTrackChanged(index: Int, item: QueueItem, plan: com.fidelis.audio.api.OutputPlan) { changes += item.id }
            override fun onQueueChanged(items: List<QueueItem>, index: Int) { lastQueue = items }
        }
        PlaybackEngine(FakeSink(speed = 2.0), object : OutputNegotiator {
            override fun plan(source: com.fidelis.audio.api.FormatSpec) = com.fidelis.audio.api.OutputPlan(com.fidelis.audio.api.OutputMode.BIT_PERFECT, source,
                com.fidelis.audio.api.FormatSpec(source.sampleRate, PcmEncoding.PCM_16, source.channels, 16), com.fidelis.audio.api.MixerSelection.None("t"), "t")
        }, l).use { e ->
            e.setQueue(q, 1) // playing the second track
            Thread.sleep(100)
            e.insertNext(listOf(x))
            e.append(listOf(y))
            Thread.sleep(100)
            assertEquals(listOf("t0", "t1", "x", "t2", "y"), lastQueue.map { it.id })
            val until = System.currentTimeMillis() + 15_000
            while (PlayState.ENDED !in states && System.currentTimeMillis() < until) Thread.sleep(20)
        }
        assertEquals(listOf("t1", "x", "t2", "y"), changes.toList())
    }
}
