package com.fidelis.stream

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The `ProgressiveSource` contract: C1 (reads, generations, cancellation) and C2 (waiting). */
class ProgressiveSourceTest {
    private fun setup(vararg sources: Pair<String, FakeBehavior>, size: Long = 100_000, policy: CachePolicy = testPolicy()): Pair<StreamController, FakeStreamProvider> {
        val p = FakeStreamProvider()
        for ((ref, b) in sources) p.add(ref, size, b)
        return StreamController(RealFileOps(), tempRoot(), policy, listOf(p)) to p
    }

    @Test fun streams_every_byte_and_reaches_eof_only_at_the_final_size() {
        val (c, p) = setup("a" to FakeBehavior(outOfOrderWindow = 4, missingProbability = 0.2, jitterMs = 1))
        val h = c.open("fake", "a")
        assertContentEquals(expected(p, "a", 100_000), readAll(h))
        assertEquals(ReadResult.Eof, h.source().read(100_000, ByteArray(10), 0, 10, h.readContext()))
        assertEquals(ReadResult.Bytes(0), h.source().read(5, ByteArray(10), 0, 0, h.readContext()))
        h.close(CloseMode.CANCEL_TRANSFER)
        c.close()
    }

    @Test fun a_short_read_on_an_incomplete_file_is_never_eof() {
        val (c, _) = setup("a" to FakeBehavior(bytesPerSecond = 20_000), policy = testPolicy().copy(progressTimeoutNanos = 50_000_000, readDeadlineNanos = 100_000_000))
        val h = c.open("fake", "a")
        // The end of the file is not here yet: Stalled (never Eof), however long the read is.
        val r = h.source().read(99_000, ByteArray(1000), 0, 1000, h.readContext())
        assertEquals(ReadResult.Stalled, r)
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun cancelling_wakes_a_blocked_read_at_once_and_copies_nothing() {
        val (c, _) = setup("a" to FakeBehavior(bytesPerSecond = 2_000))
        val h = c.open("fake", "a")
        val buf = ByteArray(1000) { 7 }
        val result = AtomicReference<ReadResult>()
        val started = CountDownLatch(1)
        val ctx = h.readContext()
        val t = Thread { started.countDown(); result.set(h.source().read(90_000, buf, 0, 1000, ctx)) }.apply { start() }
        started.await(); Thread.sleep(50)
        val t0 = System.nanoTime()
        h.newReadGeneration()
        t.join(1000)
        assertFalse(t.isAlive)
        assertTrue(System.nanoTime() - t0 < 200_000_000, "woke within 200 ms")
        assertEquals(ReadResult.Cancelled, result.get())
        assertTrue(buf.all { it == 7.toByte() }, "nothing copied")
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun an_old_generation_never_delivers_and_its_blocks_are_still_committed() {
        val (c, p) = setup("a" to FakeBehavior(bytesPerSecond = 400_000))
        val h = c.open("fake", "a")
        val old = h.readContext()
        h.newReadGeneration() // a seek: reads are abandoned, the transfer continues
        assertEquals(ReadResult.Cancelled, h.source().read(0, ByteArray(10), 0, 10, old))
        val e = c.entry(SourceKey("fake", "a"))!!
        waitUntil(what = "transfer to finish") { e.complete }
        assertContentEquals(expected(p, "a", 100_000), readAll(h))
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_closed_handle_or_old_source_generation_never_delivers() {
        val (c, _) = setup("a" to FakeBehavior())
        val h1 = c.open("fake", "a")
        waitUntil { c.entry(SourceKey("fake", "a"))!!.complete }
        val ctx1 = h1.readContext()
        h1.close(CloseMode.CANCEL_TRANSFER)
        assertEquals(ReadResult.Cancelled, h1.source().read(0, ByteArray(10), 0, 10, ctx1))
        val h2 = c.open("fake", "a")
        assertTrue(h2.sourceGeneration > h1.sourceGeneration)
        // A context from the old source generation is refused on the new handle.
        assertEquals(ReadResult.Cancelled, h2.source().read(0, ByteArray(10), 0, 10, ReadContext(h1.sourceGeneration, 0, CancellationToken.root())))
        h2.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_slow_but_progressing_source_does_not_stall() {
        // 4 KB blocks every ~200 ms: reaching byte 24 000 takes ~1.2 s, longer than the 1 s progress timeout,
        // but each block resets the timer (C2): the read waits and then delivers. (1 s rather than 300 ms, so a
        // loaded CI runner's scheduling gaps don't count as a lack of progress.)
        val (c, _) = setup("a" to FakeBehavior(bytesPerSecond = 20_000), policy = testPolicy().copy(progressTimeoutNanos = 1_000_000_000, readDeadlineNanos = 10_000_000_000))
        val h = c.open("fake", "a")
        val r = h.source().read(24_000, ByteArray(100), 0, 100, h.readContext())
        assertIs<ReadResult.Bytes>(r)
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun no_progress_stalls_three_stalls_mean_retry_required_not_unavailable() {
        val (c, _) = setup("a" to FakeBehavior(disconnectAfterBlocks = 2, disconnectPermanent = false, stallMs = 60_000))
        val h = c.open("fake", "a")
        // The two blocks before the stall must be in first: a late one is progress and resets the count (C2).
        waitUntil(what = "the blocks before the stall") { (c.entry(SourceKey("fake", "a"))?.bitmap()?.cardinality() ?: 0) >= 2 }
        Thread.sleep(100)
        repeat(3) { assertEquals(ReadResult.Stalled, h.source().read(50_000, ByteArray(10), 0, 10, h.readContext())) }
        assertEquals(SourceState.RETRY_REQUIRED, h.status().state)
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_known_lost_source_is_unavailable_at_once() {
        val (c, _) = setup("a" to FakeBehavior(disconnectAfterBlocks = 2, disconnectPermanent = true))
        val h = c.open("fake", "a")
        val t0 = System.nanoTime()
        assertIs<ReadResult.Unavailable>(h.source().read(50_000, ByteArray(10), 0, 10, h.readContext()))
        // "At once": answered without waiting out the read deadline (2 s here). A busy Windows runner once took
        // over 250 ms to answer, so the bound is the deadline's margin, not a fixed short time.
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 1_000, "unavailable in $ms ms, without waiting for the 2000 ms read deadline")
        assertEquals(SourceState.SOURCE_UNAVAILABLE, h.status().state)
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun the_deadline_is_per_read_not_per_song() {
        // A long, steady stream: total time far exceeds the per-read deadline, and nothing fails.
        val (c, p) = setup("a" to FakeBehavior(bytesPerSecond = 40_000), policy = testPolicy().copy(readDeadlineNanos = 500_000_000))
        val h = c.open("fake", "a")
        val t0 = System.nanoTime()
        assertContentEquals(expected(p, "a", 100_000), readAll(h))
        assertTrue(System.nanoTime() - t0 > 1_000_000_000, "the stream took longer than the deadline")
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun an_older_seek_never_overrides_a_newer_one() {
        val (c, _) = setup("a" to FakeBehavior(bytesPerSecond = 50_000))
        val h = c.open("fake", "a")
        h.aim(80_000, seekEpoch = 2)
        h.aim(0, seekEpoch = 1) // late, older
        val t = (c.entry(SourceKey("fake", "a"))!!)
        val p = c // keep
        waitUntil(what = "blocks near the newer aim") { t.bitmap()[80_000 / 4096] }
        h.close(CloseMode.CANCEL_TRANSFER); p.close()
    }

    @Test fun a_complete_entry_replays_from_the_cache_without_the_network() {
        val (c, p) = setup("a" to FakeBehavior())
        val h = c.open("fake", "a"); readAll(h); h.close(CloseMode.CANCEL_TRANSFER)
        waitUntil { c.entry(SourceKey("fake", "a"))!!.complete }
        val starts = p.starts.get()
        val h2 = c.open("fake", "a")
        assertContentEquals(expected(p, "a", 100_000), readAll(h2))
        assertEquals(starts, p.starts.get(), "no transfer started for a replay")
        h2.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_changed_source_is_never_reused_or_mixed() {
        val (c, p) = setup("a" to FakeBehavior(changeAfterBlocks = 5))
        val h = c.open("fake", "a")
        waitUntil { h.status().state == SourceState.SOURCE_UNAVAILABLE }
        h.close(CloseMode.CANCEL_TRANSFER)
        assertEquals(1, p.version("a"))
        p.sources["a"] = p.sources["a"]!!.copy(behavior = FakeBehavior())
        val h2 = c.open("fake", "a") // new metadata: the old partial entry is dropped, not resumed
        assertContentEquals(expected(p, "a", 100_000, version = 1), readAll(h2))
        h2.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun integrity_checked_sources_refuse_corrupt_blocks_and_refetch() {
        val (c, p) = setup("a" to FakeBehavior(integrity = true, corruptProbability = 0.3, seed = 9))
        val h = c.open("fake", "a")
        assertContentEquals(expected(p, "a", 100_000), readAll(h))
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun the_decoder_adapter_maps_results_to_exceptions() {
        val (c, p) = setup("a" to FakeBehavior())
        val h = c.open("fake", "a")
        waitUntil { c.entry(SourceKey("fake", "a"))!!.complete }
        val src = ProgressiveByteSource(h)
        val b = ByteArray(10)
        assertEquals(10, src.read(0, b, 0, 10)); assertEquals(p.byteAt("a", 0), b[0])
        assertEquals(-1, src.read(100_000, b, 0, 10))
        h.newReadGeneration()
        assertEquals(10, src.read(0, b, 0, 10), "the adapter always uses the current context")
        h.close(CloseMode.CANCEL_TRANSFER)
        kotlin.test.assertFailsWith<ReadCancelledException> { src.read(0, b, 0, 10) }
        c.close()
        @Suppress("UNUSED_VARIABLE") val unused = TimeUnit.SECONDS
    }

    @Test fun a_cancel_in_the_race_window_wins_and_nothing_is_copied() {
        val (c, _) = setup("a" to FakeBehavior())
        val h = c.open("fake", "a")
        val e = c.entry(SourceKey("fake", "a"))!!
        waitUntil { e.complete }
        val ctx = h.readContext()
        e.testHookBeforeCopy = { ctx.cancellation.cancel() } // after the bytes were read from disk, before the copy
        val buf = ByteArray(100) { 1 }
        assertEquals(ReadResult.Cancelled, h.source().read(0, buf, 0, 100, ctx))
        assertTrue(buf.all { it == 1.toByte() }, "nothing copied")
        e.testHookBeforeCopy = { h.newReadGeneration() }
        assertEquals(ReadResult.Cancelled, h.source().read(0, buf, 0, 100, h.readContext()))
        e.testHookBeforeCopy = null
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_ring_slot_reused_in_the_race_window_is_never_delivered() {
        val p = FakeStreamProvider()
        repeat(6) { p.add("s$it", 200_000, FakeBehavior()) }
        val c = StreamController(RealFileOps(), tempRoot(), testPolicy(), listOf(p))
        val hs = (0 until 4).map { c.open("fake", "s$it") }
        val r = c.open("fake", "s5")
        val e = c.entry(SourceKey("fake", "s5"))!!
        waitUntil { e.bitmap()[0] && e.bitmap()[1] }
        var moved = false
        e.testHookBeforeRead = {
            if (!moved) {
                moved = true
                r.playhead(150_000) // the window moves on; slot 0 (16 slots) is refilled with block 32
                val end = System.currentTimeMillis() + 5_000
                while (!e.bitmap()[32] && System.currentTimeMillis() < end) Thread.sleep(2)
                check(e.bitmap()[32]) { "block 32 never arrived" }
            }
        }
        val buf = ByteArray(100)
        val res = r.source().read(0, buf, 0, 100, r.readContext())
        e.testHookBeforeRead = null
        assertTrue(moved)
        if (res is ReadResult.Bytes) assertContentEquals(expected(p, "s5", 200_000).copyOf(100), buf, "a reused slot never delivers another block's bytes")
        (hs + r).forEach { it.close(CloseMode.CANCEL_TRANSFER) }
        c.close()
    }
}
