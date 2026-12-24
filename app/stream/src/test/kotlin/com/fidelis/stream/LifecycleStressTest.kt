package com.fidelis.stream

import java.lang.management.ManagementFactory
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The gate-1 lifecycle stress test (spec "Lifecycle stress test"): random open, read, seek, cancel_read,
 * receive/commit (provider threads), verify (completed reads), save_to_library (KEEP_TRANSFER), evict
 * (cache pressure), close and remove (source lost) from several threads at once.
 */
class LifecycleStressTest {
    private val ops = (System.getProperty("fidelis.stress.iterations") ?: "300").toInt() * 10
    private val size = 120_000L

    private class Failure(val what: String) : RuntimeException(what)

    @Test fun random_lifecycles_keep_every_invariant() {
        val p = FakeStreamProvider()
        val behaviors = listOf(
            FakeBehavior(), FakeBehavior(bytesPerSecond = 300_000), FakeBehavior(outOfOrderWindow = 6, missingProbability = 0.3),
            FakeBehavior(jitterMs = 3), FakeBehavior(integrity = false, corruptProbability = 0.0, stallEveryBlocks = 5, stallMs = 30),
            FakeBehavior(disconnectAfterBlocks = 10, disconnectPermanent = false, stallMs = 50),
        )
        val refs = (0 until 12).map { "r$it" }
        refs.forEachIndexed { i, r -> p.add(r, size + i * 517, behaviors[i % behaviors.size]) }
        val dir = tempRoot()
        val c = StreamController(RealFileOps(), dir, testPolicy(), listOf(p))
        val failures = CopyOnWriteArrayList<String>()
        val opCount = AtomicInteger()
        val reads = AtomicLong(); val cancelledReads = AtomicLong()
        val live = ConcurrentHashMap.newKeySet<StreamHandle>()
        val writesBefore = Entry.writesAfterClose.get()
        fun check(cond: Boolean, what: () -> String) { if (!cond) failures += what() }

        val workers = (0 until 4).map { w ->
            Thread({
                val rng = Random(42L + w)
                val mine = ArrayList<StreamHandle>()
                val epochs = HashMap<StreamHandle, Long>()
                try {
                    while (opCount.incrementAndGet() <= ops && failures.isEmpty()) {
                        when (rng.nextInt(100)) {
                            in 0..14 -> runCatching { c.open("fake", refs.random(rng), if (rng.nextInt(4) == 0) Role.OTHER else Role.CURRENT_OR_NEXT) }
                                .onSuccess { mine += it; live += it }
                            in 15..54 -> mine.randomOrNull(rng)?.let { h ->
                                // read: either all correct bytes, or Cancelled with nothing copied, never partial
                                val ref = h.status().key.id
                                val len = rng.nextInt(1, 9000)
                                val off = rng.nextLong(0, h.source().length)
                                val buf = ByteArray(len) { 0x5A }
                                val ctx = h.readContext()
                                val canceller = if (rng.nextInt(6) == 0) Thread { Thread.sleep(rng.nextLong(5)); ctx.cancellation.cancel() }.apply { start() } else null
                                h.playhead(off)
                                val r = h.source().read(off, buf, 0, len, ctx)
                                canceller?.join()
                                reads.incrementAndGet()
                                when (r) {
                                    is ReadResult.Bytes -> {
                                        val v = c.entry(h.status().key)?.desc?.metadata?.get("v")?.toInt() ?: 0
                                        for (i in 0 until r.n) if (buf[i] != p.byteAt(ref, off + i, v)) { check(false) { "stale or uncommitted byte at ${off + i} of $ref" }; break }
                                        for (i in r.n until len) if (buf[i] != 0x5A.toByte()) { check(false) { "bytes written beyond n" }; break }
                                    }
                                    ReadResult.Cancelled -> { cancelledReads.incrementAndGet(); check(buf.all { it == 0x5A.toByte() }) { "a cancelled read copied bytes" } }
                                    else -> {}
                                }
                            }
                            in 55..64 -> mine.randomOrNull(rng)?.let { h ->
                                // seek: new read generation, an aim; sometimes a late, older aim too
                                val old = h.readContext()
                                h.newReadGeneration()
                                val e = (epochs[h] ?: 0) + 2; epochs[h] = e
                                h.aim(rng.nextLong(0, h.source().length), e)
                                if (rng.nextBoolean()) h.aim(0, e - 1)
                                val r = h.source().read(0, ByteArray(10), 0, 10, old)
                                check(r == ReadResult.Cancelled) { "an old generation read returned $r" }
                            }
                            in 65..69 -> mine.randomOrNull(rng)?.let { h ->
                                // verify: read a completed entry whole through an import lease
                                c.openCompleted(h.status().key)?.let { (src, lease) ->
                                    val ref = h.status().key.id
                                    val b = ByteArray(minOf(4096, src.length.toInt()))
                                    src.read(0, b, 0, b.size)
                                    for (i in b.indices) if (b[i] != p.byteAt(ref, i.toLong(), c.entry(h.status().key)?.desc?.metadata?.get("v")?.toInt() ?: 0)) { check(false) { "completed entry has wrong bytes" }; break }
                                    lease.close()
                                }
                            }
                            in 70..74 -> mine.randomOrNull(rng)?.let { h -> mine -= h; live -= h; h.close(CloseMode.KEEP_TRANSFER) }
                            in 75..89 -> mine.randomOrNull(rng)?.let { h -> mine -= h; live -= h; h.close(CloseMode.CANCEL_TRANSFER) }
                            in 90..94 -> mine.randomOrNull(rng)?.let { h -> c.entry(h.status().key)?.unavailable("removed") } // source lost
                            else -> c.backgroundKeys().randomOrNull(rng)?.let { c.cancelBackground(it) }
                        }
                        // Leased entries are never evicted; the accounting stays exact.
                        for (h in mine) check(c.entry(h.status().key) != null && c.isLeased(h.status().key)) { "a leased entry disappeared: ${h.status().key}" }
                        runCatching { c.checkInvariants() }.onFailure { failures += "invariant: ${it.message}" }
                    }
                } catch (t: Throwable) { failures += "worker $w: $t" }
                finally { for (h in mine) runCatching { live -= h; h.close(CloseMode.CANCEL_TRANSFER) } }
            }, "stress-$w")
        }
        workers.forEach { it.start() }
        val deadline = System.currentTimeMillis() + 240_000
        for (t in workers) { t.join(maxOf(1, deadline - System.currentTimeMillis())); if (t.isAlive) fail("deadlock or hang:\n" + threadDump()) }
        // Background transfers either finish or are cancelled.
        for (k in c.backgroundKeys()) c.cancelBackground(k)
        assertEquals(writesBefore, Entry.writesAfterClose.get(), "a writer used released storage")
        assertTrue(failures.isEmpty(), failures.take(5).joinToString("\n"))
        assertTrue(reads.get() > ops / 4, "the stress actually read (${reads.get()} reads, ${cancelledReads.get()} cancelled)")
        c.checkInvariants()
        c.close()

        // Recovery after all that: consistent, and every present block correct.
        val c2 = StreamController(RealFileOps(), dir, testPolicy(), listOf(p))
        c2.checkInvariants()
        for (r in refs) {
            val e = c2.entry(SourceKey("fake", r)) ?: continue
            val v = e.desc.metadata["v"]?.toInt() ?: 0
            val src = EntrySource(e); val bits = e.bitmap()
            var i = bits.nextSetBit(0)
            while (i >= 0) {
                val n = e.blockLength(i); val b = ByteArray(n)
                src.read(i.toLong() * e.blockSize, b, 0, n)
                for (k in 0 until n) if (b[k] != p.byteAt(r, i.toLong() * e.blockSize + k, v)) fail("recovered block $i of $r is wrong")
                i = bits.nextSetBit(i + 1)
            }
        }
        c2.close()
        println("stress: ${opCount.get() - 4} ops, ${reads.get()} reads (${cancelledReads.get()} cancelled)")
    }

    private fun threadDump(): String = ManagementFactory.getThreadMXBean().dumpAllThreads(true, true).joinToString("\n") { it.toString() }

    @Suppress("unused") private val keepImports = Collections.emptyList<Any>()
}
