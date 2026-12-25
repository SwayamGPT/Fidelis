package com.fidelis.stream

import java.util.BitSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A ring: a bounded disk window for a stream that the cache cannot admit (C5). Blocks map to
 * `index % slots`; each slot has a version so a read that raced a slot reuse is detected.
 */
class RingStore(private val fs: FileOps, val path: String, val blockSize: Int, val slots: Int) {
    private val h: FileHandle = fs.open(path).also { it.reserve(slots.toLong() * blockSize) }
    val slotVersion = LongArray(slots)
    fun write(index: Int, bytes: ByteArray) = h.write((index % slots).toLong() * blockSize, bytes, 0, bytes.size)
    fun read(index: Int, within: Int, buf: ByteArray, off: Int, len: Int) =
        h.read((index % slots).toLong() * blockSize + within, buf, off, len)
    fun close() { runCatching { h.close() }; runCatching { fs.delete(path) } }
}

/** A writer's right to commit into one entry for one source generation (C1). */
class WriterTicket internal constructor(val id: Long, val sourceGeneration: Long)

/** Per-handle read state, guarded by the entry lock. */
internal class ReadState(var sourceGeneration: Long, var readGeneration: Long, var scope: CancellationToken) {
    var closed = false
    var playhead = 0L
}

/**
 * One cache entry in memory (C1). Locks, outermost first: the controller lock, then [coordinator]
 * (all journal/data I/O), then [lock] (memory only: generations, bitmap, bounded copies).
 */
class Entry internal constructor(
    val desc: SourceDescription,
    val policy: CachePolicy,
    internal val store: EntryStore?,
    internal val ring: RingStore?,
    initialBits: BitSet,
    complete: Boolean,
) {
    val key: SourceKey get() = desc.key
    val blockSize: Int = store?.blockSize ?: ring!!.blockSize
    val blockCount: Int = EntryStore.blocksFor(desc.size, blockSize)

    internal val coordinator = ReentrantLock()
    internal val lock = ReentrantLock()
    private val cond = lock.newCondition()

    // ---- guarded by lock -------------------------------------------------------------------
    private val bits = initialBits.clone() as BitSet
    var complete = complete; private set
    private val validTickets = HashSet<Long>()
    private var ticketSeq = 0L
    private var unavailable: String? = null
    /** The source is known to have changed (C3): no commit is accepted and the entry never completes. */
    @Volatile var invalid = false; private set
    private var integrity: String? = null
    private var progress = 0L
    private var lastCommitBlock = -1
    private var aimBlock = 0
    /** Stalls since the last committed progress, counted per source (C2). */
    var stalls = 0; private set
    private var ringLow = 0
    private val strikes = HashMap<Int, Int>()
    internal var verify: ((Int, ByteArray) -> Boolean?)? = null
    // -------------------------------------------------------------------------------------------

    fun blockLength(index: Int): Int = if (index == blockCount - 1) (desc.size - index.toLong() * blockSize).toInt() else blockSize

    fun bitmap(): BitSet = lock.withLock { bits.clone() as BitSet }

    /** Blocks guaranteed to survive a crash now (covered by a completed checkpoint or compaction). */
    fun durableBlocks(): BitSet = coordinator.withLock { store?.durable(bitmap()) ?: BitSet() }

    fun state(): SourceState = lock.withLock {
        when {
            integrity != null -> SourceState.INTEGRITY_FAILURE
            invalid -> SourceState.SOURCE_UNAVAILABLE
            complete -> SourceState.COMPLETE
            unavailable != null -> SourceState.SOURCE_UNAVAILABLE
            stalls >= 3 -> SourceState.RETRY_REQUIRED
            else -> SourceState.ACTIVE
        }
    }

    internal fun signalAll() = lock.withLock { cond.signalAll() }

    // ---- writers ------------------------------------------------------------------------------

    internal fun issueTicket(sourceGeneration: Long): WriterTicket = coordinator.withLock {
        lock.withLock { val t = WriterTicket(++ticketSeq, sourceGeneration); validTickets += t.id; t }
    }

    /** Revokes [t]: after this returns no commit with it can land (it needs the coordinator). */
    internal fun revoke(t: WriterTicket) = coordinator.withLock { lock.withLock { validTickets -= t.id } }

    /** Moves writing rights from [old] to a new ticket with no gap (KEEP_TRANSFER, C1). */
    internal fun handOver(old: WriterTicket, sourceGeneration: Long): WriterTicket = coordinator.withLock {
        lock.withLock { validTickets -= old.id; val t = WriterTicket(++ticketSeq, sourceGeneration); validTickets += t.id; t }
    }

    /**
     * Commits block [index] (C1, C4). Serialised by the coordinator, so a revocation cannot fall
     * between the checks and the bitmap update. Returns false if refused.
     */
    internal fun commit(t: WriterTicket, index: Int, bytes: ByteArray): Boolean = coordinator.withLock {
        if (storageClosed) { if (lock.withLock { t.id in validTickets }) writesAfterClose.incrementAndGet(); return@withLock false }
        if (invalid) return@withLock false
        val ok = lock.withLock {
            t.id in validTickets && index in 0 until blockCount && !bits[index] && bytes.size == blockLength(index) &&
                integrity == null && (ring == null || index in ringLow until ringLow + ring.slots)
        }
        if (!ok) {
            val present = lock.withLock { t.id in validTickets && index in 0 until blockCount && bits[index] }
            // A block that arrives again must equal the stored one: a difference means the source changed (C3, C9).
            if (present && store != null && bytes.size == blockLength(index)) {
                val stored = ByteArray(bytes.size)
                val st = store
                val same = runCatching { st.readAt(index.toLong() * blockSize, stored, 0, stored.size) == stored.size && stored.contentEquals(bytes) }.getOrDefault(true)
                if (!same) { invalidate("the source changed: block $index differs from the cached copy"); return@withLock false }
            }
            return@withLock present
        }
        if (verify?.invoke(index, bytes) == false) {
            val failed = lock.withLock { (strikes.merge(index, 1, Int::plus) ?: 1) >= 2 }
            if (failed) integrityFailure("block $index failed its source check twice")
            return@withLock false
        }
        try {
            if (store != null) store.writeBlock(index, bytes)
            else {
                // Sequence lock per slot: odd while the slot is being written, so a read that overlaps the
                // write always sees a different version afterwards.
                val slot = index % ring!!.slots
                lock.withLock { ring.slotVersion[slot]++; bits.clear(index) }
                try { ring.write(index, bytes) } finally { lock.withLock { ring.slotVersion[slot]++ } }
                testHookAfterRingWrite?.invoke()
            }
        } catch (e: java.io.IOException) {
            // Disk full (or another write error): the entry stays at its last durable state, partial (C4).
            unavailable("Cache full: the device storage is full (${e.message})")
            return@withLock false
        }
        val marked = lock.withLock {
            cond.signalAll()
            // A ring may have moved while the block was written: only a block still inside the window may
            // be marked present (the window holds at most one block per slot).
            if (ring != null && index !in ringLow until ringLow + ring.slots) false
            else { bits.set(index); progress++; lastCommitBlock = index; stalls = 0; true }
        }
        if (!marked) return@withLock false
        if (store != null) try {
            if (store.checkpointDue(policy)) store.checkpoint()
            if (store.compactionDue(policy)) store.compact(bitmap(), complete)
        } catch (e: java.io.IOException) { unavailable("Cache full: the device storage is full (${e.message})") }
        true
    }

    /** First missing block at or after [from] (wrapping to the start), or null when none is missing. */
    fun missingFrom(from: Int): Int? = lock.withLock {
        val limit = if (ring != null) minOf(blockCount, ringLow + ring.slots) else blockCount
        val a = bits.nextClearBit(maxOf(from, if (ring != null) ringLow else 0))
        when {
            a < limit -> a
            ring != null -> null
            else -> bits.nextClearBit(0).takeIf { it < blockCount }
        }
    }

    internal fun aim(offset: Long) = lock.withLock { aimBlock = (offset / blockSize).toInt(); cond.signalAll() }

    fun unavailable(why: String) = lock.withLock { if (unavailable == null) unavailable = why; cond.signalAll() }
    /** The source changed (C3): unavailable for good; a new open fetches it again from scratch. */
    fun invalidate(why: String) = lock.withLock { invalid = true; unavailable = why; cond.signalAll() }
    fun clearUnavailable() = lock.withLock { if (!invalid) unavailable = null; stalls = 0 }
    fun integrityFailure(why: String) = lock.withLock { if (integrity == null) integrity = why; cond.signalAll() }

    /**
     * Marks the entry complete when every block is present and [sourceCheck] passes, and records it in a
     * durable index (C4). Returns whether it is complete now.
     */
    internal fun tryComplete(sourceCheck: () -> Boolean): Boolean = coordinator.withLock {
        val full = lock.withLock { bits.cardinality() == blockCount && integrity == null && !invalid }
        if (!full || store == null) return@withLock false
        if (lock.withLock { complete }) return@withLock true
        if (!sourceCheck()) { integrityFailure("the complete file failed its source check"); return@withLock false }
        try { store.compact(bitmap(), true) } catch (e: java.io.IOException) {
            unavailable("Cache full: the device storage is full (${e.message})"); return@withLock false
        }
        lock.withLock { complete = true; cond.signalAll() }
        true
    }

    /** Final checkpoint and index update (close, eviction). */
    /** Forces a durable checkpoint now (C4). For tools and durability tests in other modules. */
    fun checkpoint() { flush() }

    internal fun flush() = coordinator.withLock {
        try { store?.compact(bitmap(), lock.withLock { complete }) } catch (e: java.io.IOException) { unavailable("Cache full: the device storage is full (${e.message})") }
    }

    // ---- ring window ------------------------------------------------------------------------

    /** Moves the ring window so 1/3 of it lies behind [offset] (C5). Memory only. */
    internal fun ringPlayhead(offset: Long) {
        val r = ring ?: return
        lock.withLock {
            val behind = r.slots / 3
            val low = maxOf(0, (offset / blockSize).toInt() - behind)
            if (low == ringLow) return
            ringLow = low
            var i = bits.nextSetBit(0)
            while (i >= 0) { if (i !in low until low + r.slots) bits.clear(i); i = bits.nextSetBit(i + 1) }
            cond.signalAll()
        }
    }

    // ---- readers ----------------------------------------------------------------------------

    internal fun contiguousFrom(offset: Long, max: Int): Int {
        // caller holds lock
        var b = (offset / blockSize).toInt()
        var n = 0L
        var within = offset - b.toLong() * blockSize
        while (n < max && b < blockCount && bits[b]) {
            n += blockLength(b) - within
            within = 0; b++
        }
        return minOf(n, max.toLong(), desc.size - offset).toInt()
    }

    internal fun aheadBytes(offset: Long): Long = lock.withLock {
        if (offset >= desc.size) return 0
        var b = (offset / blockSize).toInt(); var n = 0L; var within = offset - b.toLong() * blockSize
        while (b < blockCount && bits[b]) { n += blockLength(b) - within; within = 0; b++ }
        n
    }

    internal fun ranges(): List<LongRange> = lock.withLock {
        val out = ArrayList<LongRange>()
        var i = bits.nextSetBit(0)
        while (i >= 0) {
            val j = bits.nextClearBit(i)
            out += (i.toLong() * blockSize) until minOf(desc.size, j.toLong() * blockSize)
            i = bits.nextSetBit(j)
        }
        out
    }

    /**
     * The read path (C1, C2). Bytes are copied into [buf] only under the entry lock, after checking both
     * generations and the token: whichever takes the lock first wins against a cancel.
     */
    internal fun read(rs: ReadState, offset: Long, buf: ByteArray, off: Int, len: Int, ctx: ReadContext): ReadResult {
        if (len == 0) return ReadResult.Bytes(0)
        require(offset >= 0 && off >= 0 && len > 0 && off + len <= buf.size)
        val start = System.nanoTime()
        var lastProgressAt = start
        var seen = lock.withLock { progress }
        val reqBlock = (offset / blockSize).toInt()
        val reg = ctx.cancellation.onCancel { signalAll() }
        try {
            while (true) {
                var plan = 0
                var versions: LongArray? = null
                lock.withLock {
                    if (!valid(rs, ctx)) return ReadResult.Cancelled
                    if (offset >= desc.size) return ReadResult.Eof
                    plan = contiguousFrom(offset, minOf(len, policy.maxCopyBytes))
                    if (plan == 0) {
                        integrity?.let { return ReadResult.Integrity(it) }
                        unavailable?.let { return ReadResult.Unavailable(it) }
                        if (progress != seen) {
                            // Progress counts when a block inside the requested range or between the aim
                            // and it was committed (C2).
                            if (lastCommitBlock == reqBlock || lastCommitBlock in minOf(aimBlock, reqBlock)..reqBlock) lastProgressAt = System.nanoTime()
                            seen = progress
                        }
                        val now = System.nanoTime()
                        val wait = minOf(lastProgressAt + policy.progressTimeoutNanos, start + policy.readDeadlineNanos) - now
                        if (wait <= 0) { stalls++; return ReadResult.Stalled }
                        cond.awaitNanos(wait)
                        return@withLock
                    }
                    if (ring != null) {
                        val first = reqBlock; val last = ((offset + plan - 1) / blockSize).toInt()
                        versions = LongArray(last - first + 1) { ring.slotVersion[(first + it) % ring.slots] }
                        if (versions!!.any { it % 2L != 0L }) { plan = 0; cond.awaitNanos(1_000_000); return@withLock }
                    }
                }
                if (plan == 0) continue
                val scratch = ByteArray(plan)
                testHookBeforeRead?.invoke()
                if (!readStored(offset, scratch)) continue
                testHookBeforeCopy?.invoke()
                lock.withLock {
                    if (!valid(rs, ctx)) return ReadResult.Cancelled
                    versions?.let { v ->
                        val r = ring!!
                        val unchanged = v.indices.all { r.slotVersion[(reqBlock + it) % r.slots] == v[it] && bits[reqBlock + it] }
                        if (!unchanged) return@withLock // the ring reused a slot meanwhile: read again
                    }
                    System.arraycopy(scratch, 0, buf, off, plan)
                    return ReadResult.Bytes(plan)
                }
            }
        } finally { reg.close() }
    }

    private fun readStored(offset: Long, dst: ByteArray): Boolean {
        if (store != null) return store.readAt(offset, dst, 0, dst.size) == dst.size
        var pos = offset; var done = 0
        while (done < dst.size) {
            val b = (pos / blockSize).toInt(); val within = (pos - b.toLong() * blockSize).toInt()
            val n = minOf(dst.size - done, blockLength(b) - within)
            if (ring!!.read(b, within, dst, done, n) != n) return false
            done += n; pos += n
        }
        return true
    }

    private fun valid(rs: ReadState, ctx: ReadContext) =
        !rs.closed && rs.sourceGeneration == ctx.sourceGeneration && rs.readGeneration == ctx.readGeneration && !ctx.cancellation.isCancelled

    internal fun newReadGeneration(rs: ReadState): ReadContext {
        val old: CancellationToken
        val ctx: ReadContext
        lock.withLock {
            old = rs.scope
            rs.readGeneration++
            rs.scope = CancellationToken.root()
            ctx = ReadContext(rs.sourceGeneration, rs.readGeneration, rs.scope)
            cond.signalAll()
        }
        old.cancel() // callbacks outside every lock (C1)
        return ctx
    }

    internal fun closeReads(rs: ReadState) {
        val old: CancellationToken
        lock.withLock { rs.closed = true; old = rs.scope; cond.signalAll() }
        old.cancel()
    }

    /** Test-only: runs between the disk read and the final checked copy (the race window, C1). */
    @Volatile internal var testHookBeforeCopy: (() -> Unit)? = null
    /** Test-only: runs after a ring block was written, before it is marked present. */
    @Volatile internal var testHookAfterRingWrite: (() -> Unit)? = null
    /** Test-only: runs after the read was planned under the lock, before the disk read. */
    @Volatile internal var testHookBeforeRead: (() -> Unit)? = null

    @Volatile private var storageClosed = false

    internal fun closeStorage() = coordinator.withLock { storageClosed = true; store?.close(); ring?.close() }

    companion object {
        /** Commits attempted on released storage (must stay 0; checked by the stress test). */
        val writesAfterClose = java.util.concurrent.atomic.AtomicInteger()
    }

    @Suppress("unused") private fun awaitForTests(ms: Long) = lock.withLock { cond.await(ms, TimeUnit.MILLISECONDS) }
}
