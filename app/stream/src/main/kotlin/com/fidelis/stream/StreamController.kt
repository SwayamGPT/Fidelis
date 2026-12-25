package com.fidelis.stream

import com.fidelis.codec.flac.ByteSource
import java.util.BitSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What a stream is to the cache (C5): only current/next streams may use the reserved area. */
enum class Role { CURRENT_OR_NEXT, OTHER }

enum class Pool { UNRESERVED, RESERVED, RING }

/** What "Save to library" does for a handle (spec §3). */
sealed interface SaveAction {
    /** Complete: import the entry's own original bytes now. */
    data object ImportNow : SaveAction
    /** Partial: keep the transfer (KEEP_TRANSFER) and import when complete. */
    data object KeepTransfer : SaveAction
    /** Ring mode: a separate, normal download fetches the whole file. */
    data object SeparateDownload : SaveAction
}

/**
 * Owns stream lifecycles, generations, the stream cache, its leases and its two pools (spec §1, §3,
 * C1, C4, C5). One per app.
 */
class StreamController(
    private val fs: FileOps,
    private val root: String,
    val policy: CachePolicy = CachePolicy(),
    providers: List<StreamProvider>,
    /**
     * Called before an old-format entry is deleted at start-up, for entries an unfinished import holds
     * (C4): the acquisition layer moves it to the downloads area. Gate 1: optional.
     */
    private val onFormatChange: ((dir: String, desc: SourceDescription) -> Unit)? = null,
) : AutoCloseable {
    private val providers = providers.associateBy { it.name }
    /** The controller lock: outermost (C1). */
    private val lock = ReentrantLock()
    private var generation = 0L

    /** What the accounting needs from any cached source (C5). */
    private abstract inner class Rec(var pool: Pool, val charge: Long, val provider: StreamProvider) {
        var leases = 0
        var lastAccess = System.nanoTime()
        var evictFirst = false
        var currentRoles = 0
        abstract val key: SourceKey
        abstract val complete: Boolean
    }

    private inner class Record(val entry: Entry, pool: Pool, charge: Long, provider: StreamProvider) : Rec(pool, charge, provider) {
        override val key get() = entry.key
        override val complete get() = entry.complete
    }

    /** A source whose payload its provider owns (C5): only accounted, leased and evicted here. */
    private inner class DRecord(override val key: SourceKey, val desc: SourceDescription, pool: Pool, charge: Long, provider: StreamProvider) : Rec(pool, charge, provider) {
        @Volatile var group: DirectGroup? = null
        override val complete get() = group?.finished == true
    }

    private val records = HashMap<SourceKey, Record>()
    private val directs = HashMap<SourceKey, DRecord>()
    private val directBackground = HashMap<SourceKey, Thread>()
    private val background = HashMap<SourceKey, Background>()
    var usedUnreserved = 0L; private set
    var usedReserved = 0L; private set
    var usedRing = 0L; private set
    private var ringCount = 0

    init {
        fs.mkdirs("$root/entries")
        val versionPath = "$root/FORMAT"
        val current = readSmall(versionPath)
        if (current != FORMAT_VERSION) {
            for (d in fs.list("$root/entries")) {
                val dir = "$root/entries/$d"
                if (current != null) EntryStore.recover(fs, dir)?.let { r -> onFormatChange?.invoke(dir, r.store.desc); r.store.close() }
                fs.delete(dir)
            }
            writeSmall(versionPath, FORMAT_VERSION)
        }
        fs.delete("$root/rings") // orphan rings (C5)
        fs.mkdirs("$root/rings")
        for (d in fs.list("$root/entries")) {
            val dir = "$root/entries/$d"
            val r = EntryStore.recover(fs, dir)
            val p = r?.store?.desc?.key?.provider?.let { this.providers[it] }
            if (r == null || p == null || r.store.blockSize != policy.blockSize) { r?.store?.close(); fs.delete(dir); continue }
            val e = Entry(r.store.desc, policy, r.store, null, r.bitmap, r.complete)
            e.verify = { i, b -> p.verifyBlock(i, b) }
            val rec = Record(e, Pool.UNRESERVED, charge(r.store.desc), p)
            records[e.key] = rec
            usedUnreserved += rec.charge
        }
        lock.withLock { evictUntil(Pool.UNRESERVED, 0) }
    }

    private fun charge(d: SourceDescription) = EntryStore.blocksFor(d.size, policy.blockSize).toLong() * policy.blockSize
    private fun unreservedCapacity() = policy.quotaBytes - policy.reservedBytes

    // ---- admission and eviction (C5) ----------------------------------------------------------

    /** Evicts unleased entries of [pool] (complete first, then partial, oldest access first) until [need] fits. */
    private fun evictUntil(pool: Pool, need: Long): Boolean {
        fun used() = if (pool == Pool.UNRESERVED) usedUnreserved else usedReserved
        val cap = if (pool == Pool.UNRESERVED) unreservedCapacity() else policy.reservedBytes
        if (used() + need <= cap) return true
        val candidates = (records.values + directs.values).filter { it.pool == pool && it.leases == 0 && it.key !in background && it.key !in directBackground }
            .sortedWith(compareByDescending<Rec> { it.evictFirst }.thenByDescending { it.complete }.thenBy { it.lastAccess })
        for (c in candidates) {
            if (used() + need <= cap) break
            drop(c)
        }
        return used() + need <= cap
    }

    private fun drop(r: Rec) {
        if (r is DRecord) {
            directs.remove(r.key)
            if (r.pool == Pool.UNRESERVED) usedUnreserved -= r.charge else usedReserved -= r.charge
            runCatching { r.group?.remove() } // the owner deletes its payload (C8)
            return
        }
        r as Record
        records.remove(r.entry.key)
        when (r.pool) { Pool.UNRESERVED -> usedUnreserved -= r.charge; Pool.RESERVED -> usedReserved -= r.charge; Pool.RING -> { usedRing -= r.charge; ringCount-- } }
        r.entry.closeStorage()
        if (r.pool != Pool.RING) fs.delete(r.entry.store!!.dir)
    }

    private fun admit(desc: SourceDescription, p: StreamProvider, role: Role): Record {
        records[desc.key]?.let { r ->
            // A damaged entry is fetched again from scratch once nothing holds it (never reused).
            if ((r.entry.state() == SourceState.INTEGRITY_FAILURE || r.entry.invalid) && r.leases == 0 && desc.key !in background) { drop(r); return@let }
            if (r.entry.desc.sameResourceAs(desc)) return r
            // The source changed (C3): never mix; a leased entry can't be replaced under a reader.
            if (r.leases > 0 || desc.key in background) throw StreamRefusedException("source changed while in use")
            drop(r)
        }
        val c = charge(desc)
        val dir = "$root/entries/${desc.key.fileName}"
        fun persistent(pool: Pool): Record {
            if (fs.freeSpace(root) < c + policy.diskMarginBytes) throw StreamRefusedException("Not enough free space on the device")
            fs.delete(dir)
            val st = EntryStore.create(fs, dir, desc, policy.blockSize)
            val e = Entry(desc, policy, st, null, BitSet(), false)
            e.verify = { i, b -> p.verifyBlock(i, b) }
            val r = Record(e, pool, c, p)
            records[desc.key] = r
            if (pool == Pool.UNRESERVED) usedUnreserved += c else usedReserved += c
            return r
        }
        if (evictUntil(Pool.UNRESERVED, c)) return persistent(Pool.UNRESERVED)
        if (role == Role.CURRENT_OR_NEXT && evictUntil(Pool.RESERVED, c)) return persistent(Pool.RESERVED)
        if (role != Role.CURRENT_OR_NEXT) throw StreamRefusedException("Cache full")
        if (!p.supportsRing) throw StreamRefusedException("Cache full: free space or increase the cache to stream this")
        // Ring mode (C5).
        val required = desc.bitrateBps?.let { 90L * it / 8 } ?: policy.maxRingBytes
        val bytes = minOf(required, policy.maxRingBytes).coerceAtLeast(3L * policy.blockSize)
        val slots = ((bytes + policy.blockSize - 1) / policy.blockSize).toInt()
        val ringBytes = slots.toLong() * policy.blockSize
        if (ringCount >= policy.maxRings || usedRing + ringBytes > policy.ringAllowanceBytes)
            throw StreamRefusedException("Cache full: no room for another temporary stream")
        if (fs.freeSpace(root) < policy.ringAllowanceBytes + policy.diskMarginBytes) throw StreamRefusedException("Not enough free space on the device")
        val ring = RingStore(fs, "$root/rings/${desc.key.fileName}.${System.nanoTime()}", policy.blockSize, slots)
        val e = Entry(desc, policy, null, ring, BitSet(), false)
        e.verify = { i, b -> p.verifyBlock(i, b) }
        val r = Record(e, Pool.RING, ringBytes, p)
        records[desc.key] = r
        usedRing += ringBytes; ringCount++
        return r
    }

    /** When an entry stops being current/next: move it out of the reserved pool if there is room (C5). */
    private fun leaveReserved(r: Rec) {
        if (r.pool != Pool.RESERVED || r.currentRoles > 0) return
        if (evictUntil(Pool.UNRESERVED, r.charge)) {
            usedReserved -= r.charge; usedUnreserved += r.charge; r.pool = Pool.UNRESERVED; r.evictFirst = false
        } else r.evictFirst = true
    }

    private fun release(r: Rec, role: Role?) = lock.withLock {
        r.leases--
        r.lastAccess = System.nanoTime()
        if (role == Role.CURRENT_OR_NEXT) r.currentRoles--
        check(r.leases >= 0)
        if (r is Record && r.leases == 0 && r.pool == Pool.RING && records[r.entry.key] === r) drop(r)
        else leaveReserved(r)
    }

    // ---- streams ------------------------------------------------------------------------------

    /** Opens [ref] from provider [providerName] (spec §1). Network work (describe, start) runs outside the lock. */
    fun open(providerName: String, ref: String, role: Role = Role.CURRENT_OR_NEXT): StreamHandle {
        val p = providers[providerName] ?: throw StreamRefusedException("no provider $providerName")
        val desc = p.describe(ref)
        if (p is DirectStreamProvider) return openDirect(p, ref, desc, role)
        val (rec, gen) = lock.withLock {
            val r = admit(desc, p, role)
            r.leases++; if (role == Role.CURRENT_OR_NEXT) r.currentRoles++
            r.lastAccess = System.nanoTime()
            r to ++generation
        }
        val h = Handle(rec, gen, role, ref)
        h.start()
        return h
    }

    /** Lease-protected reader of a complete entry, for import (spec §3). */
    fun openCompleted(key: SourceKey): Pair<ByteSource, AutoCloseable>? = lock.withLock {
        directs[key]?.let { d ->
            val src = d.group?.takeIf { it.finished }?.completedSource() ?: return null
            d.leases++
            var released = false
            return src to AutoCloseable { lock.withLock { if (!released) { released = true; release(d, null) } } }
        }
        val r = records[key]?.takeIf { it.entry.complete && it.pool != Pool.RING } ?: return null
        r.leases++
        val src = EntrySource(r.entry)
        var released = false
        src to AutoCloseable { lock.withLock { if (!released) { released = true; release(r, null) } } }
    }

    fun isLeased(key: SourceKey) = lock.withLock { ((records[key] ?: directs[key])?.leases ?: 0) > 0 || key in background || key in directBackground }
    fun poolOf(key: SourceKey): Pool? = lock.withLock { (records[key] ?: directs[key])?.pool }
    fun directGroup(key: SourceKey): DirectGroup? = lock.withLock { directs[key]?.group }
    fun entry(key: SourceKey): Entry? = lock.withLock { records[key]?.entry }
    fun backgroundKeys(): Set<SourceKey> = lock.withLock { background.keys.toSet() }

    /** Asserts the accounting invariants (C5); used by tests. */
    fun checkInvariants() = lock.withLock {
        val all = records.values + directs.values
        val u = all.filter { it.pool == Pool.UNRESERVED }.sumOf { it.charge }
        val v = all.filter { it.pool == Pool.RESERVED }.sumOf { it.charge }
        check(u == usedUnreserved && v == usedReserved) { "counters drifted: $u/$usedUnreserved $v/$usedReserved" }
        check(usedUnreserved <= unreservedCapacity()) { "unreserved over capacity" }
        check(usedUnreserved + usedReserved <= policy.quotaBytes) { "over quota" }
        check(usedRing <= policy.ringAllowanceBytes && ringCount <= policy.maxRings)
    }

    /** Cancels a background transfer kept by KEEP_TRANSFER. */
    fun cancelBackground(key: SourceKey) { lock.withLock { background[key] }?.finish(cancel = true) }

    override fun close() {
        lock.withLock { background.values.toList() }.forEach { it.finish(cancel = true) }
        lock.withLock { directBackground.values.toList() }.forEach { it.interrupt(); it.join(2000) }
        lock.withLock { records.values.toList().forEach { r -> r.entry.flush(); r.entry.closeStorage(); if (r.pool == Pool.RING) fs.delete(r.entry.ring!!.path) } ; records.clear() }
    }

    /** Writes for a ticket that can be handed over atomically (KEEP_TRANSFER). */
    private inner class Writer(val rec: Record, @Volatile var ticket: WriterTicket) : BlockWriter {
        override val blockSize get() = rec.entry.blockSize
        override val blockCount get() = rec.entry.blockCount
        override fun commit(index: Int, bytes: ByteArray): Boolean {
            val ok = rec.entry.commit(ticket, index, bytes)
            if (ok && rec.pool != Pool.RING && rec.entry.missingFrom(0) == null) onFull(rec, onWriterThread = true)
            return ok
        }
        override fun missingFrom(from: Int) = rec.entry.missingFrom(from)
        override val finished: Boolean get() = rec.pool != Pool.RING && rec.entry.missingFrom(0) == null
        override fun unavailable(why: String) = rec.entry.unavailable(why)
        override fun invalidate(why: String) = rec.entry.invalidate(why)
        override fun integrityFailure(why: String) = rec.entry.integrityFailure(why)
    }

    /**
     * The entry is full. A background transfer then ends. [onWriterThread]: called from the transfer's own
     * commit, which must not join itself (it would wait out writerJoinMs, and an interrupt during that wait
     * killed the Android app with an uncaught InterruptedException). Its ticket is revoked, so nothing more lands.
     */
    private fun onFull(rec: Record, onWriterThread: Boolean = false) {
        if (rec.entry.tryComplete { rec.provider.verifyComplete(EntrySource(rec.entry), rec.entry.desc) })
            lock.withLock { background[rec.entry.key] }?.finish(cancel = false, join = !onWriterThread)
    }

    /** Joins a provider writer (C1 step 3); an interrupt ends the wait but is kept for the caller. */
    private fun joinWriter(t: Transfer?) {
        try { t?.join(policy.writerJoinMs) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
    }

    /** The owner of a transfer that outlives its handle (KEEP_TRANSFER, C1). */
    private inner class Background(val rec: Record, val transfer: Transfer?, val writer: Writer) {
        private var done = false
        fun finish(cancel: Boolean, join: Boolean = true) {
            lock.withLock { if (done) return; done = true }
            if (cancel) transfer?.cancel()
            rec.entry.revoke(writer.ticket)
            if (join) joinWriter(transfer)
            rec.entry.flush()
            lock.withLock { background.remove(rec.entry.key); release(rec, null) }
        }
    }

    private inner class Handle(val rec: Record, override val sourceGeneration: Long, val role: Role, val ref: String) : StreamHandle {
        private val entry = rec.entry
        private val rs = ReadState(sourceGeneration, 0, CancellationToken.root())
        private val writer = Writer(rec, entry.issueTicket(sourceGeneration))
        @Volatile private var transfer: Transfer? = null
        private var lastEpoch = Long.MIN_VALUE
        private val closeLock = Any()
        @Volatile private var closed = false

        fun start() {
            if (entry.complete) return // replay from the cache: no network (spec §3)
            entry.clearUnavailable() // a new transfer (open or Retry) starts afresh; integrity failures stay
            val from = entry.missingFrom(0)?.toLong()?.times(entry.blockSize) ?: return
            transfer = rec.provider.start(ref, entry.desc, writer, from)
        }

        private val view = object : ProgressiveSource {
            override val length get() = entry.desc.size
            override fun read(offset: Long, buf: ByteArray, off: Int, len: Int, ctx: ReadContext) = entry.read(rs, offset, buf, off, len, ctx)
        }

        override fun source(): ProgressiveSource = view
        override fun readContext(): ReadContext = entry.lock.withLock { ReadContext(rs.sourceGeneration, rs.readGeneration, rs.scope) }
        override fun newReadGeneration(): ReadContext = entry.newReadGeneration(rs)

        override fun status(): StreamStatus {
            val ph = entry.lock.withLock { rs.playhead }
            val ahead = entry.aheadBytes(ph)
            val br = entry.desc.bitrateBps
            val ring = entry.ring
            return StreamStatus(
                entry.key, entry.desc.size, entry.ranges(), ahead, br?.let { ahead * 8.0 / it }, entry.state(), ring != null,
                if (ring != null && br != null) { val s = ring.slots.toLong() * ring.blockSize * 8.0 / br; (s * 2 / 3) to (s / 3) } else null,
                ph,
                if (entry.complete) rec.provider.completionLabel(entry.desc) else (transfer as? TransferInfo)?.note(),
            )
        }

        override fun aim(offset: Long, seekEpoch: Long) {
            synchronized(closeLock) {
                if (closed || seekEpoch < lastEpoch) return // an older seek never overrides a newer one (C1)
                lastEpoch = seekEpoch
            }
            entry.aim(offset)
            transfer?.aim(offset)
        }

        override fun playhead(offset: Long) {
            entry.lock.withLock { rs.playhead = offset }
            entry.ringPlayhead(offset)
        }

        override fun cancelTransfer() { transfer?.cancel() }

        override fun close(mode: CloseMode) {
            synchronized(closeLock) { if (closed) return; closed = true }
            entry.closeReads(rs) // 1. cancel all reads
            // One background owner per entry: a second KEEP for the same source closes normally (its
            // bytes are already being fetched by the first), so there is never a duplicate transfer or import.
            val keep = mode == CloseMode.KEEP_TRANSFER && rec.pool != Pool.RING && !entry.complete && transfer != null &&
                lock.withLock { if (entry.key in background) false else { rec.leases++; true } }
            if (keep) {
                // 2. hand the writer to a TransferOwner, which took its own lease first: no gap.
                writer.ticket = entry.handOver(writer.ticket, sourceGeneration)
                val b = Background(rec, transfer, writer)
                lock.withLock { background[entry.key] = b }
                release(rec, role)
                if (entry.missingFrom(0) == null) onFull(rec)
                return
            }
            transfer?.cancel()           // 2. stop the provider writer
            entry.revoke(writer.ticket)  //    nothing it sends from now on can land
            joinWriter(transfer)         // 3. join: no in-flight commit
            entry.flush()                // 4. final checkpoint and index
            release(rec, role)           // 5. only then release the lease
        }

        fun saveAction(): SaveAction = when {
            rec.pool == Pool.RING -> SaveAction.SeparateDownload
            entry.complete -> SaveAction.ImportNow
            else -> SaveAction.KeepTransfer
        }
    }

    /** What Save to library does for [h] (spec §3). */
    fun saveAction(h: StreamHandle): SaveAction = when (h) {
        is DirectHandle -> h.saveAction()
        else -> (h as Handle).saveAction()
    }

    // ---- sources whose payload a provider owns (BitTorrent; C5, C8) -------------------------------

    private fun admitDirect(desc: SourceDescription, p: StreamProvider, role: Role): DRecord {
        directs[desc.key]?.let { r ->
            if (r.desc.sameResourceAs(desc) && r.group?.lost() == null) return r
            if (r.leases > 0 || desc.key in directBackground) throw StreamRefusedException("source changed while in use")
            drop(r)
        }
        val c = desc.size
        val pool = when {
            evictUntil(Pool.UNRESERVED, c) -> Pool.UNRESERVED
            role == Role.CURRENT_OR_NEXT && evictUntil(Pool.RESERVED, c) -> Pool.RESERVED
            // No ring for an owned payload (librqbit stores pieces on disk): refused cleanly (C5).
            else -> throw StreamRefusedException("Cache full: free space or increase the cache to stream this")
        }
        if (fs.freeSpace(root) < c + policy.diskMarginBytes) throw StreamRefusedException("Not enough free space on the device")
        val r = DRecord(desc.key, desc, pool, c, p)
        directs[desc.key] = r
        if (pool == Pool.UNRESERVED) usedUnreserved += c else usedReserved += c
        return r
    }

    private fun openDirect(p: DirectStreamProvider, ref: String, desc: SourceDescription, role: Role): StreamHandle {
        val (rec, gen) = lock.withLock {
            val r = admitDirect(desc, p, role)
            r.leases++; if (role == Role.CURRENT_OR_NEXT) r.currentRoles++
            r.lastAccess = System.nanoTime()
            r to ++generation
        }
        try {
            // The engine call (adding or re-adding the torrent) runs outside the controller lock.
            val g = rec.group ?: p.openGroup(ref, desc).also { rec.group = it }
            return DirectHandle(rec, g, g.openStream(), gen, role)
        } catch (t: Throwable) {
            lock.withLock { release(rec, role); if (rec.leases == 0 && rec.group == null) drop(rec) }
            throw t
        }
    }

    /** A handle over an owned payload: the same generations, cancellation and states as a cached one (C1, C2). */
    private inner class DirectHandle(private val rec: DRecord, private val group: DirectGroup, private val stream: DirectStream,
                                     override val sourceGeneration: Long, private val role: Role) : StreamHandle {
        private val l = Any()
        private var readGeneration = 0L
        private var scope = CancellationToken.root()
        @Volatile private var closed = false
        @Volatile private var playhead = 0L
        @Volatile private var stalls = 0
        private var lastEpoch = Long.MIN_VALUE
        private val readIds = java.util.concurrent.atomic.AtomicLong()
        private val size = rec.desc.size

        private fun valid(ctx: ReadContext) = !closed && ctx.sourceGeneration == sourceGeneration && ctx.readGeneration == readGeneration && !ctx.cancellation.isCancelled
        private fun total() = group.ranges().sumOf { it.last - it.first + 1 }

        private val view = object : ProgressiveSource {
            override val length get() = size
            override fun read(offset: Long, buf: ByteArray, off: Int, len: Int, ctx: ReadContext): ReadResult {
                if (len == 0) return ReadResult.Bytes(0)
                require(offset >= 0 && off >= 0 && len > 0 && off + len <= buf.size)
                val start = System.nanoTime()
                var lastProgress = start
                var seen = total()
                val id = readIds.incrementAndGet()
                val reg = ctx.cancellation.onCancel { runCatching { stream.cancelRead(id) } }
                try {
                    while (true) {
                        synchronized(l) { if (!valid(ctx)) return ReadResult.Cancelled }
                        if (offset >= size) return ReadResult.Eof
                        group.lost()?.let { return ReadResult.Unavailable(it) }
                        val now = System.nanoTime()
                        val budget = minOf(lastProgress + policy.progressTimeoutNanos, start + policy.readDeadlineNanos) - now
                        if (budget <= 0) { stalls++; return ReadResult.Stalled }
                        val scratch = ByteArray(minOf(len, policy.maxCopyBytes))
                        when (val r = stream.read(offset, scratch, 0, scratch.size, maxOf(1L, minOf(budget / 1_000_000, 500L)).toInt(), id)) {
                            is DirectRead.Bytes -> synchronized(l) {
                                // The copy happens only while this read's generations are still current (C1).
                                if (!valid(ctx)) return ReadResult.Cancelled
                                System.arraycopy(scratch, 0, buf, off, r.n)
                                stalls = 0
                                return ReadResult.Bytes(r.n)
                            }
                            DirectRead.Eof -> return ReadResult.Eof
                            DirectRead.Cancelled -> return ReadResult.Cancelled
                            DirectRead.Removed -> return ReadResult.Unavailable("the torrent was removed")
                            DirectRead.Timeout -> { val t = total(); if (t != seen) { seen = t; lastProgress = System.nanoTime() } }
                        }
                    }
                } finally { reg.close() }
            }
        }

        override fun source(): ProgressiveSource = view
        override fun readContext(): ReadContext = synchronized(l) { ReadContext(sourceGeneration, readGeneration, scope) }
        override fun newReadGeneration(): ReadContext {
            val old: CancellationToken
            val ctx = synchronized(l) { old = scope; readGeneration++; scope = CancellationToken.root(); ReadContext(sourceGeneration, readGeneration, scope) }
            old.cancel() // outside the lock (C1)
            return ctx
        }

        override fun status(): StreamStatus {
            val ranges = group.ranges()
            val ph = playhead
            val ahead = ranges.firstOrNull { ph in it }?.let { it.last + 1 - ph } ?: 0L
            val br = rec.desc.bitrateBps
            val state = when {
                group.lost() != null -> SourceState.SOURCE_UNAVAILABLE
                group.finished -> SourceState.COMPLETE
                stalls >= 3 -> SourceState.RETRY_REQUIRED
                else -> SourceState.ACTIVE
            }
            return StreamStatus(rec.key, size, ranges, ahead, br?.let { ahead * 8.0 / it }, state, false, null, ph,
                if (group.finished) rec.provider.completionLabel(rec.desc) else null)
        }

        override fun aim(offset: Long, seekEpoch: Long) {
            synchronized(l) { if (closed || seekEpoch < lastEpoch) return; lastEpoch = seekEpoch }
            // The owner prioritises pieces from each read position itself (librqbit streams).
        }

        override fun playhead(offset: Long) { playhead = offset }
        override fun cancelTransfer() {}

        override fun close(mode: CloseMode) {
            val old: CancellationToken
            synchronized(l) { if (closed) return; closed = true; old = scope }
            old.cancel()
            stream.close() // cancels this stream's reads first, then frees it (C8)
            if (mode == CloseMode.KEEP_TRANSFER && !group.finished && lock.withLock { rec.key !in directBackground }) {
                // Save to library: keep the payload leased until it is complete, then release it.
                lock.withLock {
                    rec.leases++
                    val t = Thread({
                        try { while (!group.finished && group.lost() == null) Thread.sleep(200) } catch (_: InterruptedException) {}
                        lock.withLock { directBackground.remove(rec.key); release(rec, null) }
                    }, "fidelis-keep-direct").apply { isDaemon = true }
                    directBackground[rec.key] = t
                    t.start()
                }
            }
            release(rec, role)
        }

        fun saveAction(): SaveAction = if (group.finished) SaveAction.ImportNow else SaveAction.KeepTransfer
    }

    private fun readSmall(path: String): String? = if (!fs.exists(path)) null else fs.open(path).use { h ->
        val b = ByteArray(h.size().toInt()); h.read(0, b, 0, b.size); String(b).trim()
    }

    private fun writeSmall(path: String, v: String) {
        val tmp = "$path.tmp"
        fs.open(tmp).use { it.write(0, v.toByteArray(), 0, v.length); it.sync() }
        fs.rename(tmp, path); fs.syncDir(root)
    }

    companion object { const val FORMAT_VERSION = "stream-cache-1" }
}

/** A plain [ByteSource] over the committed bytes of an entry (imports, completion checks). */
class EntrySource(private val e: Entry) : ByteSource {
    override val length: Long get() = e.desc.size
    override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (position >= length) return -1
        val n = e.lock.withLock { e.contiguousFrom(position, len) }
        if (n <= 0) throw StreamUnavailableException("bytes at $position are not cached")
        val tmp = ByteArray(n)
        val st = e.store ?: throw StreamUnavailableException("ring entries cannot be read whole")
        if (st.readAt(position, tmp, 0, n) != n) throw java.io.IOException("short read")
        System.arraycopy(tmp, 0, dst, off, n)
        return n
    }
    override fun close() {}
}

/**
 * The decoder-facing adapter: the existing [ByteSource] interface over a [StreamHandle]. Each read uses
 * the handle's current context. A read that is not here yet waits (on the decode-ahead thread only):
 * `Stalled` is reported to [onStall] and the read waits again; it re-aims the transfer at a position
 * that is not buffered (latest aim wins, at most every 150 ms: C1 seek debounce). A changed generation
 * becomes [ReadCancelledException]; a lost or damaged source becomes a typed exception (C7).
 */
class ProgressiveByteSource(
    private val h: StreamHandle,
    private val onStall: () -> Unit = {},
    private val waitOnStall: Boolean = true,
) : com.fidelis.codec.flac.RemoteByteSource {
    private var lastAimAt = 0L
    private var lastAimPos = -1L
    @Volatile private var pendingAim = -1L
    @Volatile private var aimScheduled = false

    override val length: Long get() = h.source().length
    private var lastEnd = -1L

    override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        h.playhead(position)
        if (lastEnd >= 0 && position != lastEnd) seekHint(position) // a jump: aim the transfer there now
        val n = readLoop(position, dst, off, len)
        if (n > 0) lastEnd = position + n
        return n
    }

    private fun readLoop(position: Long, dst: ByteArray, off: Int, len: Int): Int {
        while (true) {
            if (Thread.currentThread().isInterrupted) throw ReadCancelledException()
            when (val r = h.source().read(position, dst, off, len, h.readContext())) {
                is ReadResult.Bytes -> return r.n
                ReadResult.Eof -> return -1
                ReadResult.Cancelled -> throw ReadCancelledException()
                ReadResult.Stalled -> {
                    onStall()
                    if (!waitOnStall) throw StreamStalledException()
                    maybeAim(position)
                }
                is ReadResult.Unavailable -> throw StreamUnavailableException(r.why)
                is ReadResult.Integrity -> throw StreamIntegrityException(r.why)
            }
        }
    }

    private fun maybeAim(position: Long) {
        val now = System.nanoTime()
        if (position == lastAimPos || now - lastAimAt < 150_000_000) return
        lastAimAt = now; lastAimPos = position
        h.aim(position, now)
    }

    /**
     * A jump (a seek): the transfer is re-aimed 150 ms later at the latest position, so scrubbing makes
     * one re-aim, not one per position (spec §6 debounce).
     */
    fun seekHint(position: Long) {
        pendingAim = position
        synchronized(this) { if (aimScheduled) return; aimScheduled = true }
        DEBOUNCE.schedule({
            synchronized(this) { aimScheduled = false }
            val p = pendingAim
            lastAimAt = System.nanoTime(); lastAimPos = p
            h.aim(p, System.nanoTime())
        }, 150, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    companion object {
        private val DEBOUNCE = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fidelis-seek-debounce").apply { isDaemon = true } }
    }

    override fun close() {}
}
