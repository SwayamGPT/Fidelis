package com.fidelis.stream

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** Crash safety of the cache (C4), on the fault-injecting file system and on a real one. */
class DurabilityTest {
    private val iterations = (System.getProperty("fidelis.stress.iterations") ?: "300").toInt()
    private val size = 15L * 4096 + 1234 // 16 blocks, the last one short
    private val policy = testPolicy().copy(checkpointBytes = 8 * 1024, compactionNanos = Long.MAX_VALUE, checkpointNanos = Long.MAX_VALUE)

    /** Every block marked present after recovery holds exactly the source's bytes. */
    private fun checkRecovered(fs: FaultyFs, p: ManualProvider, ref: String, mustHave: Set<Int>, label: String) {
        val c = StreamController(fs, "/r", policy, listOf(p))
        try {
            c.checkInvariants()
            val e = c.entry(SourceKey(p.name, ref))
            if (e == null) { if (mustHave.isNotEmpty()) fail("$label: entry lost but blocks $mustHave were durable"); return }
            val bits = e.bitmap()
            for (b in mustHave) assertTrue(bits[b], "$label: durable block $b lost")
            var i = bits.nextSetBit(0)
            val src = EntrySource(e)
            while (i >= 0) {
                val exp = p.block(ref, i, 4096)
                val got = ByteArray(exp.size)
                assertEquals(exp.size, src.read(i * 4096L, got, 0, got.size))
                assertTrue(exp.contentEquals(got), "$label: block $i has wrong bytes")
                i = bits.nextSetBit(i + 1)
            }
            if (e.complete) assertEquals(e.blockCount, bits.cardinality(), "$label: complete but blocks are missing")
        } finally { c.close() }
    }

    @Test fun random_crashes_at_every_step_never_corrupt_and_never_lose_durable_blocks() {
        repeat(iterations) { iter ->
            val rng = Random(1000L + iter)
            val fs = FaultyFs(iter.toLong())
            val p = ManualProvider().apply { sizes["a"] = size }
            val c = StreamController(fs, "/r", policy, listOf(p))
            val durable = HashSet<Int>()
            val committed = HashSet<Int>()
            fs.crashAfterOps = rng.nextInt(1, 120)
            try {
                val h = c.open("manual", "a")
                val w = p.writer!!
                val order = (0 until w.blockCount).shuffled(rng)
                val e = c.entry(SourceKey("manual", "a"))!!
                fun snap() { durable.clear(); val d = e.durableBlocks(); var i = d.nextSetBit(0); while (i >= 0) { durable += i; i = d.nextSetBit(i + 1) } }
                for (b in order) {
                    if (w.commit(b, p.block("a", b, 4096))) committed += b
                    snap() // after each successful step: what a completed checkpoint covers
                    if (rng.nextInt(5) == 0) { e.flush(); snap(); assertEquals(committed, durable, "a completed flush makes every committed block durable") }
                }
                h.close(CloseMode.CANCEL_TRANSFER); durable.clear(); durable += committed
            } catch (_: FaultyFs.SimulatedCrash) {}
            for (mode in 0..2) checkRecovered(fs.crash(Random(iter * 7L + mode), mode), p, "a", durable, "iter $iter mode $mode")
        }
    }

    @Test fun concurrent_appends_checkpoints_and_compactions_with_crashes_lose_nothing() {
        repeat(maxOf(20, iterations / 5)) { iter ->
            val rng = Random(5000L + iter)
            val fs = FaultyFs(iter.toLong())
            val p = ManualProvider().apply { sizes["a"] = size }
            val pol = policy.copy(checkpointBytes = 4096, compactionNanos = 0)
            val c = StreamController(fs, "/r", pol, listOf(p))
            val durable = java.util.Collections.synchronizedSet(HashSet<Int>())
            fs.crashAfterOps = rng.nextInt(20, 400)
            val h = runCatching { c.open("manual", "a") }.getOrNull() ?: return@repeat
            val w = p.writer!!
            val e = c.entry(SourceKey("manual", "a"))!!
            val stop = java.util.concurrent.atomic.AtomicBoolean(false)
            fun snap() { if (fs.crashed) return; val d = e.durableBlocks(); if (fs.crashed) return; synchronized(durable) { var i = d.nextSetBit(0); while (i >= 0) { durable += i; i = d.nextSetBit(i + 1) } } }
            val compactor = Thread {
                while (!stop.get()) try { e.flush(); snap() } catch (_: FaultyFs.SimulatedCrash) { return@Thread }
            }.apply { start() }
            try { for (b in (0 until w.blockCount).shuffled(rng)) { w.commit(b, p.block("a", b, 4096)); snap() } } catch (_: FaultyFs.SimulatedCrash) {}
            stop.set(true); compactor.join()
            runCatching { h.close(CloseMode.CANCEL_TRANSFER) }
            // flush() swallows write errors as "cache full", so only blocks proven by a completed flush count.
            val must = if (fs.crashed) synchronized(durable) { durable.toSet() } else synchronized(durable) { durable.toSet() }
            for (mode in 0..2) checkRecovered(fs.crash(Random(iter * 11L + mode), mode), p, "a", must, "concurrent iter $iter mode $mode")
        }
    }

    @Test fun fsyncs_scale_with_checkpoints_not_blocks() {
        val fs = FaultyFs()
        val big = 64L * 4096
        val p = ManualProvider().apply { sizes["a"] = big }
        val c = StreamController(fs, "/r", policy.copy(checkpointBytes = 16 * 1024), listOf(p))
        val h = c.open("manual", "a")
        val before = fs.syncs
        for (b in 0 until 64) p.writer!!.commit(b, p.block("a", b, 4096))
        val syncs = fs.syncs - before
        println("fsyncs: $syncs for 64 blocks")
        // 64 blocks, a checkpoint every 4 blocks = 16 checkpoints × 2 fsyncs, plus completion's index write.
        assertTrue(syncs <= 16 * 2 + 8, "fsyncs: $syncs for 64 blocks")
        assertTrue(syncs < 64, "fewer fsyncs than blocks")
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_full_disk_leaves_a_partial_entry_that_is_never_complete() {
        val fs = FaultyFs()
        val p = ManualProvider().apply { sizes["a"] = size }
        val c = StreamController(fs, "/r", policy, listOf(p))
        val h = c.open("manual", "a")
        val w = p.writer!!
        for (b in 0 until 5) w.commit(b, p.block("a", b, 4096))
        fs.failWritesAfter = 0
        for (b in 5 until w.blockCount) assertFalse(w.commit(b, p.block("a", b, 4096)))
        val st = h.status()
        assertEquals(SourceState.SOURCE_UNAVAILABLE, st.state)
        assertFalse(c.entry(SourceKey("manual", "a"))!!.complete)
        val r = h.source().read(10 * 4096L, ByteArray(10), 0, 10, h.readContext())
        assertTrue(r is ReadResult.Unavailable && "Cache full" in r.why, "$r")
        for (mode in 0..2) checkRecovered(fs.crash(Random(mode.toLong()), mode), p, "a", emptySet(), "disk full mode $mode")
    }

    @Test fun a_cache_format_change_invalidates_old_entries_and_offers_them_first() {
        val fs = FaultyFs()
        val p = ManualProvider().apply { sizes["a"] = size }
        val c = StreamController(fs, "/r", policy, listOf(p))
        val h = c.open("manual", "a")
        for (b in 0 until 3) p.writer!!.commit(b, p.block("a", b, 4096))
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
        fs.open("/r/FORMAT").use { it.write(0, "stream-cache-0\n".toByteArray(), 0, 15); it.sync() }
        val offered = ArrayList<SourceDescription>()
        val c2 = StreamController(fs, "/r", policy, listOf(p)) { _, d -> offered += d }
        assertEquals(listOf(SourceKey("manual", "a")), offered.map { it.key })
        assertEquals(null, c2.entry(SourceKey("manual", "a")))
        c2.close()
    }

    /**
     * Real file system, real process death: a child JVM streams into the cache and is killed with
     * SIGKILL at a random moment; the parent recovers. (Linux evidence only, C15.)
     */
    @Test fun a_killed_process_on_a_real_file_system_recovers_consistently() {
        // Android runs its own kill test with a real app process (CacheProcessKillTest); no child JVM there.
        org.junit.Assume.assumeFalse(System.getProperty("java.vm.vendor").orEmpty().contains("Android"))
        val runs = maxOf(5, iterations / 30)
        repeat(runs) { run ->
            val dir = tempRoot()
            val java = File(System.getProperty("java.home"), "bin/java").path
            val pb = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "com.fidelis.stream.CrashChild", dir, run.toString()).redirectErrorStream(true)
            val proc = pb.start()
            val flushed = HashSet<Int>()
            val reader = Thread {
                proc.inputStream.bufferedReader().forEachLine { l ->
                    if (l.startsWith("flushed ")) synchronized(flushed) { flushed.clear(); flushed += l.removePrefix("flushed ").split(',').filter { it.isNotBlank() }.map { it.toInt() } }
                }
            }.apply { start() }
            Thread.sleep(300L + Random(run).nextLong(700))
            proc.destroyForcibly(); proc.waitFor(10, TimeUnit.SECONDS); reader.join(2000)
            val p = ManualProvider().apply { sizes["a"] = CrashChild.SIZE }
            val c = StreamController(RealFileOps(), dir, CrashChild.POLICY, listOf(p))
            val e = c.entry(SourceKey("manual", "a"))
            val must = synchronized(flushed) { flushed.toSet() }
            if (e == null) { assertTrue(must.isEmpty(), "run $run: entry lost after flushes"); c.close(); return@repeat }
            val bits = e.bitmap()
            for (b in must) assertTrue(bits[b], "run $run: flushed block $b lost")
            val src = EntrySource(e)
            var i = bits.nextSetBit(0)
            while (i >= 0) {
                val exp = p.block("a", i, CrashChild.POLICY.blockSize); val got = ByteArray(exp.size)
                src.read(i.toLong() * CrashChild.POLICY.blockSize, got, 0, got.size)
                assertTrue(exp.contentEquals(got), "run $run: block $i wrong after kill")
                i = bits.nextSetBit(i + 1)
            }
            c.close()
        }
    }
}

/** The child process of [DurabilityTest.a_killed_process_on_a_real_file_system_recovers_consistently]. */
object CrashChild {
    const val SIZE = 4000L * 4096
    val POLICY = testPolicy(quota = 64L shl 20, reservedMin = 1L shl 20).copy(checkpointBytes = 64 * 1024, compactionNanos = Long.MAX_VALUE)

    @JvmStatic fun main(args: Array<String>) {
        val p = ManualProvider().apply { sizes["a"] = SIZE }
        val c = StreamController(RealFileOps(), args[0], POLICY, listOf(p))
        c.open("manual", "a")
        val w = p.writer!!
        val e = c.entry(SourceKey("manual", "a"))!!
        val rng = Random(args[1].toLong())
        val done = ArrayList<Int>()
        for ((n, b) in (0 until w.blockCount).shuffled(rng).withIndex()) {
            w.commit(b, p.block("a", b, POLICY.blockSize)); done += b
            if (n % 50 == 49) { e.flush(); println("flushed " + done.joinToString(",")); System.out.flush() }
        }
        Thread.sleep(60_000)
    }
}
