package com.fidelis.stream

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Pools, leases, eviction, rings, close modes and save actions (C1, C5). */
class CacheAccountingTest {
    // quota 1 MB: reserved 256 KB, unreserved 768 KB; each source charges 49 blocks (200 704 bytes).
    private val size = 200_000L

    private fun setup(n: Int, supportsRing: Boolean = true, behavior: FakeBehavior = FakeBehavior(bytesPerSecond = 50_000)): Pair<StreamController, FakeStreamProvider> {
        val p = FakeStreamProvider(supportsRing = supportsRing)
        repeat(n) { p.add("s$it", size, behavior) }
        return StreamController(RealFileOps(), tempRoot(), testPolicy(), listOf(p)) to p
    }

    @Test fun reserved_area_is_only_for_current_and_next_streams_then_rings_then_refusal() {
        val (c, _) = setup(9)
        val hs = (0 until 3).map { c.open("fake", "s$it") }
        (0 until 3).forEach { assertEquals(Pool.UNRESERVED, c.poolOf(SourceKey("fake", "s$it"))) }
        val h3 = c.open("fake", "s3")
        assertEquals(Pool.RESERVED, c.poolOf(SourceKey("fake", "s3")), "unreserved is full and leased: the current stream takes the reserved area")
        assertFailsWith<StreamRefusedException> { c.open("fake", "s4", Role.OTHER) }.also { assertTrue("Cache full" in it.message!!) }
        val r1 = c.open("fake", "s5")
        assertEquals(Pool.RING, c.poolOf(SourceKey("fake", "s5")))
        val win = r1.status().ringWindowSeconds
        assertNotNull(win)
        assertTrue(win.first < 60 && win.first > 0, "a capped ring reports its actual window, not 60 s: $win")
        assertEquals(win.first, win.second * 2, 1e-9)
        val r2 = c.open("fake", "s6")
        assertFailsWith<StreamRefusedException> { c.open("fake", "s7") }
        c.checkInvariants()
        (hs + h3 + r1 + r2).forEach { it.close(CloseMode.CANCEL_TRANSFER) }
        c.checkInvariants()
        c.close()
    }

    @Test fun a_stream_that_cannot_ring_is_refused_cleanly_when_full() {
        val (c, _) = setup(6, supportsRing = false)
        val hs = (0 until 4).map { c.open("fake", "s$it") }
        val e = assertFailsWith<StreamRefusedException> { c.open("fake", "s4") }
        assertTrue("free space or increase the cache" in e.message!!)
        hs.forEach { it.close(CloseMode.CANCEL_TRANSFER) }
        c.close()
    }

    @Test fun leaving_the_reserved_area_moves_or_marks_for_first_eviction() {
        val (c, _) = setup(6)
        val hs = (0 until 3).map { c.open("fake", "s$it") }
        val h3 = c.open("fake", "s3")
        assertEquals(Pool.RESERVED, c.poolOf(SourceKey("fake", "s3")))
        h3.close(CloseMode.CANCEL_TRANSFER) // unreserved is all leased: it can't move, so it is evicted first later
        assertEquals(Pool.RESERVED, c.poolOf(SourceKey("fake", "s3")))
        hs[0].close(CloseMode.CANCEL_TRANSFER)
        val h4 = c.open("fake", "s4") // fits in unreserved once the unleased s0 goes
        assertEquals(Pool.UNRESERVED, c.poolOf(SourceKey("fake", "s4")))
        assertEquals(Pool.RESERVED, c.poolOf(SourceKey("fake", "s3")))
        val h5 = c.open("fake", "s5") // unreserved is full and leased: the reserved area is needed
        assertEquals(Pool.RESERVED, c.poolOf(SourceKey("fake", "s5")))
        assertEquals(null, c.poolOf(SourceKey("fake", "s3")), "the marked entry was evicted first")
        c.checkInvariants()
        h5.close(CloseMode.CANCEL_TRANSFER)
        (hs.drop(1) + h4).forEach { it.close(CloseMode.CANCEL_TRANSFER) }
        c.close()
    }

    @Test fun leased_entries_are_never_evicted() {
        val (c, _) = setup(12)
        val held = c.open("fake", "s0")
        for (i in 1 until 12) runCatching { c.open("fake", "s$i").close(CloseMode.CANCEL_TRANSFER) }
        assertNotNull(c.poolOf(SourceKey("fake", "s0")))
        assertTrue(c.isLeased(SourceKey("fake", "s0")))
        c.checkInvariants()
        held.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun ring_reads_are_exact_and_seeking_back_beyond_the_ring_re_aims() {
        val (c, p) = setup(6, behavior = FakeBehavior())
        val hs = (0 until 4).map { c.open("fake", "s$it") }
        val r = c.open("fake", "s5")
        assertEquals(Pool.RING, c.poolOf(SourceKey("fake", "s5")))
        assertContentEquals(expected(p, "s5", size), readAll(r), "every byte through a 16-slot ring")
        // Seek back to the start: those blocks left the ring long ago.
        r.newReadGeneration(); r.aim(0, 1); r.playhead(0)
        val b = ByteArray(5000)
        var got = 0
        val end = System.currentTimeMillis() + 10_000
        while (got < b.size && System.currentTimeMillis() < end) {
            when (val x = r.source().read(got.toLong(), b, got, b.size - got, r.readContext())) { is ReadResult.Bytes -> got += x.n; else -> {} }
        }
        assertContentEquals(expected(p, "s5", size).copyOf(5000), b)
        (hs + r).forEach { it.close(CloseMode.CANCEL_TRANSFER) }
        c.checkInvariants(); c.close()
    }

    @Test fun same_audio_from_two_sources_keeps_both_sources_bytes() {
        // Two providers serving identical bytes under different source keys: never merged (spec §3).
        val a = FakeStreamProvider(name = "one"); val b = FakeStreamProvider(name = "two")
        a.add("x", size, FakeBehavior()); b.add("x", size, FakeBehavior())
        val c = StreamController(RealFileOps(), tempRoot(), testPolicy(), listOf(a, b))
        val h1 = c.open("one", "x"); val h2 = c.open("two", "x")
        assertContentEquals(readAll(h1), readAll(h2))
        assertNotNull(c.entry(SourceKey("one", "x"))); assertNotNull(c.entry(SourceKey("two", "x")))
        h1.close(CloseMode.CANCEL_TRANSFER); h2.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun keep_transfer_hands_the_writer_over_with_no_lease_gap() {
        val (c, p) = setup(8, behavior = FakeBehavior(bytesPerSecond = 150_000))
        val key = SourceKey("fake", "s0")
        val h = c.open("fake", "s0")
        assertEquals(SaveAction.KeepTransfer, c.saveAction(h))
        h.close(CloseMode.KEEP_TRANSFER)
        assertTrue(c.isLeased(key) && key in c.backgroundKeys())
        // Pressure the cache during the hand-over: the background entry must survive.
        for (i in 1 until 8) runCatching { c.open("fake", "s$i").close(CloseMode.CANCEL_TRANSFER) }
        waitUntil(what = "background completion") { c.entry(key)?.complete == true && key !in c.backgroundKeys() }
        val (src, lease) = c.openCompleted(key)!!
        val all = ByteArray(size.toInt()); var pos = 0
        while (pos < all.size) pos += src.read(pos.toLong(), all, pos, all.size - pos)
        assertContentEquals(expected(p, "s0", size), all)
        lease.close()
        c.checkInvariants(); c.close()
    }

    @Test fun save_actions_follow_the_entry_kind() {
        val (c, _) = setup(7, behavior = FakeBehavior())
        val h = c.open("fake", "s0")
        waitUntil { c.entry(SourceKey("fake", "s0"))!!.complete }
        assertEquals(SaveAction.ImportNow, c.saveAction(h))
        val others = (1 until 4).map { c.open("fake", "s$it") }
        val ring = c.open("fake", "s5")
        assertEquals(SaveAction.SeparateDownload, c.saveAction(ring))
        (others + h + ring).forEach { it.close(CloseMode.CANCEL_TRANSFER) }
        c.close()
    }

    @Test fun a_cancelled_and_interrupted_writer_never_breaks_the_cache_file() {
        val (c, p) = setup(1, behavior = FakeBehavior(bytesPerSecond = 400_000))
        repeat(5) { c.open("fake", "s0").close(CloseMode.CANCEL_TRANSFER) } // interrupts mid-write
        val h = c.open("fake", "s0")
        assertContentEquals(expected(p, "s0", size), readAll(h))
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_ring_block_written_while_the_window_moved_is_never_marked_present() {
        val fake = FakeStreamProvider(); repeat(4) { fake.add("f$it", size, FakeBehavior(bytesPerSecond = 10_000)) }
        val m = ManualProvider().apply { sizes["m"] = size }
        val c = StreamController(RealFileOps(), tempRoot(), testPolicy(), listOf(fake, m))
        val fillers = (0 until 4).map { c.open("fake", "f$it") }
        val r = c.open("manual", "m")
        assertEquals(Pool.RING, c.poolOf(SourceKey("manual", "m")))
        val e = c.entry(SourceKey("manual", "m"))!!
        val w = m.writer!!
        // Block 0 is written while the reader jumps ahead: the window becomes [31, 47).
        e.testHookAfterRingWrite = { r.playhead(150_000) }
        w.commit(0, m.block("m", 0, 4096))
        e.testHookAfterRingWrite = null
        assertTrue(!e.bitmap()[0], "a block outside the window must not be marked present")
        w.commit(32, m.block("m", 32, 4096)) // the same slot as block 0
        val b = ByteArray(4096)
        val got = r.source().read(32L * 4096, b, 0, 4096, r.readContext())
        assertEquals(ReadResult.Bytes(4096), got)
        assertContentEquals(m.block("m", 32, 4096), b)
        assertTrue(!e.bitmap()[0])
        (fillers + r).forEach { it.close(CloseMode.CANCEL_TRANSFER) }
        c.close()
    }

    @Test fun a_changed_block_invalidates_the_source_which_never_completes_and_is_refetched() {
        val m = ManualProvider().apply { sizes["m"] = 3L * 4096 }
        val c = StreamController(RealFileOps(), tempRoot(), testPolicy(), listOf(m))
        val h = c.open("manual", "m")
        val w = m.writer!!
        val e = c.entry(SourceKey("manual", "m"))!!
        assertTrue(w.commit(0, m.block("m", 0, 4096)))
        assertTrue(w.commit(0, m.block("m", 0, 4096)), "the same bytes again are fine")
        val other = m.block("m", 0, 4096).also { it[10] = (it[10] + 1).toByte() }
        assertTrue(!w.commit(0, other), "different bytes for a cached block are refused")
        assertTrue(e.invalid)
        assertTrue(!w.commit(1, m.block("m", 1, 4096)) && !w.commit(2, m.block("m", 2, 4096)), "nothing more is accepted")
        assertTrue(!e.complete)
        assertEquals(SourceState.SOURCE_UNAVAILABLE, h.status().state)
        h.close(CloseMode.CANCEL_TRANSFER)
        val h2 = c.open("manual", "m") // fetched again from scratch
        assertTrue(c.entry(SourceKey("manual", "m"))!!.let { !it.invalid && it.bitmap().isEmpty })
        h2.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    /**
     * Found on the Android emulator: a background transfer that finished on its own thread joined itself,
     * stalling that thread for writerJoinMs (5 s) and crashing the Android app if interrupted meanwhile.
     */
    @Test fun a_background_transfer_that_completes_does_not_join_itself() {
        val (c, p) = setup(2, behavior = FakeBehavior(bytesPerSecond = 400_000))
        val key = SourceKey("fake", "s0")
        val h = c.open("fake", "s0")
        val writer = p.transfers.single().thread // finished transfers leave the list: take it now
        val t0 = System.nanoTime()
        h.close(CloseMode.KEEP_TRANSFER)
        assertTrue(key in c.backgroundKeys(), "a background owner took the transfer")
        // 200 KB at 400 KB/s is about 0.5 s; the background owner is released only after its join returns.
        waitUntil(10_000, "background completion") { c.entry(key)?.complete == true && key !in c.backgroundKeys() }
        writer.join(10_000)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(!writer.isAlive && ms < 3_000, "background transfer done and its thread ended ${ms} ms after the hand-over (a self-join adds 5000 ms)")
        c.close()
    }
}
