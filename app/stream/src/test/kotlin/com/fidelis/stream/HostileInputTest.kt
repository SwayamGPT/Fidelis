package com.fidelis.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Gate 6: hostile inputs and exhaustion. Nothing waits forever, crashes, or delivers wrong bytes. */
class HostileInputTest {
    private fun probe(f: ByteArray, available: Long = f.size.toLong()) =
        HeaderProbe.needed(available, f.size.toLong(), 999_999) { o, l -> f.copyOfRange(o.toInt(), o.toInt() + l) }
    private fun le(n: Int = 16) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun be(n: Int = 16) = ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN)

    @Test fun a_wav_chunk_size_past_the_end_needs_the_whole_file_instead_of_waiting_forever() {
        val huge = "LIST".toByteArray() + le().putInt(-1).array().copyOf(4) // 0xFFFFFFFF
        val f = "RIFF".toByteArray() + ByteArray(4) + "WAVE".toByteArray() + huge + ByteArray(10_000)
        assertEquals(f.size.toLong(), probe(f, available = 100), "decided from the first 100 bytes")
        for (tag in listOf("RF64", "BW64")) {
            val g = tag.toByteArray() + f.copyOfRange(4, f.size)
            assertEquals(g.size.toLong(), probe(g, available = 100))
        }
    }

    @Test fun flac_metadata_lengths_past_the_end_are_bounded() {
        val block = byteArrayOf(4, 0xff.toByte(), 0xff.toByte(), 0xff.toByte()) // not last, 16 MiB
        val f = "fLaC".toByteArray() + block + ByteArray(50_000)
        assertEquals(f.size.toLong(), probe(f, available = 64))
    }

    @Test fun aiff_and_dff_sizes_past_the_end_are_bounded() {
        val aiff = "FORM".toByteArray() + ByteArray(4) + "AIFF".toByteArray() + "COMT".toByteArray() + be().putInt(Int.MAX_VALUE).array().copyOf(4) + ByteArray(1000)
        assertEquals(aiff.size.toLong(), probe(aiff, available = 40))
        val dff = "FRM8".toByteArray() + ByteArray(8) + "DSD ".toByteArray() + "PROP".toByteArray() + be().putLong(Long.MAX_VALUE).array().copyOf(8) + ByteArray(1000)
        assertEquals(dff.size.toLong(), probe(dff, available = 40))
    }

    @Test fun a_negative_dsf_offset_never_reads_before_the_file() {
        val dsf = "DSD ".toByteArray() + le().putLong(-28).array().copyOf(8) + ByteArray(2000)
        assertEquals(dsf.size.toLong(), probe(dsf))
        val tiny = "DSD ".toByteArray()
        assertEquals(tiny.size.toLong(), probe(tiny), "a 4-byte file is all there is")
    }

    @Test fun many_concurrent_readers_of_a_fragmented_file_all_get_exact_bytes() {
        val p = FakeStreamProvider()
        p.add("frag", 300_000, FakeBehavior(outOfOrderWindow = 32, missingProbability = 0.5, jitterMs = 1, seed = 9))
        val c = StreamController(RealFileOps(), tempRoot(), testPolicy(quota = 4L shl 20), listOf(p))
        val h = c.open("fake", "frag")
        val want = expected(p, "frag", 300_000)
        val pool = Executors.newFixedThreadPool(64)
        val failures = java.util.concurrent.atomic.AtomicInteger()
        repeat(256) { i ->
            pool.execute {
                val r = Random(i)
                val off = r.nextInt(0, 299_000).toLong(); val len = r.nextInt(1, 1000)
                val b = ByteArray(len); var got = 0
                while (got < len) when (val x = h.source().read(off + got, b, got, len - got, h.readContext())) {
                    is ReadResult.Bytes -> got += x.n
                    ReadResult.Stalled -> {}
                    else -> { failures.incrementAndGet(); return@execute }
                }
                if (!b.contentEquals(want.copyOfRange(off.toInt(), off.toInt() + len))) failures.incrementAndGet()
            }
        }
        pool.shutdown(); assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        assertEquals(0, failures.get())
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_dripping_source_stalls_per_read_but_never_fails_and_its_bytes_are_exact() {
        val p = FakeStreamProvider()
        p.add("drip", 24_000, FakeBehavior(bytesPerSecond = 8_000))
        val c = StreamController(RealFileOps(), tempRoot(), testPolicy().copy(progressTimeoutNanos = 400_000_000, readDeadlineNanos = 2_000_000_000), listOf(p))
        val h = c.open("fake", "drip")
        // Far ahead: the read gives up after its deadline as Stalled, never Unavailable, never an error.
        assertEquals(ReadResult.Stalled, h.source().read(23_000, ByteArray(100), 0, 100, h.readContext()).let { if (it is ReadResult.Bytes) ReadResult.Stalled else it })
        assertTrue(h.status().state == SourceState.ACTIVE || h.status().state == SourceState.COMPLETE, "still streaming: ${h.status().state}")
        val all = ByteArray(24_000); var got = 0
        val end = System.currentTimeMillis() + 30_000
        while (got < all.size && System.currentTimeMillis() < end) when (val r = h.source().read(got.toLong(), all, got, all.size - got, h.readContext())) {
            is ReadResult.Bytes -> got += r.n
            ReadResult.Stalled -> {}
            else -> error("unexpected $r")
        }
        assertContentEquals(expected(p, "drip", 24_000), all)
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_read_far_beyond_the_file_is_eof_or_refused_never_a_hang() {
        val p = FakeStreamProvider().apply { add("a", 10_000) }
        val c = StreamController(RealFileOps(), tempRoot(), testPolicy(), listOf(p))
        val h = c.open("fake", "a")
        val t0 = System.nanoTime()
        assertIs<ReadResult.Eof>(h.source().read(Long.MAX_VALUE / 2, ByteArray(10), 0, 10, h.readContext()))
        assertTrue(System.nanoTime() - t0 < 1_000_000_000)
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }
}
