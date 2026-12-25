package com.fidelis.stream

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.BitSet

/**
 * The durable files of one cache entry (spec C4):
 * - `data`: the original bytes, reserved at admission for the final size;
 * - `journal.<firstSeq>`: records (seq, block, block CRC32C, length, record CRC32C);
 * - `index`: bitmap, size, metadata, last journal sequence `S`, complete flag, CRC32C.
 *
 * Not thread-safe: every call is made under the entry's journal coordinator (C1 lock order:
 * controller → coordinator → entry). Data and journal can reach the disk in any order: recovery keeps
 * a block only if its data matches the CRC in its record.
 */
class EntryStore private constructor(
    private val fs: FileOps,
    val dir: String,
    val desc: SourceDescription,
    val blockSize: Int,
    private val data: FileHandle,
    /** Physical reservation succeeded (C4); otherwise admission relied on a free-space check. */
    val physicallyReserved: Boolean,
) {
    val blockCount: Int = blocksFor(desc.size, blockSize)
    var lastSeq: Long = 0; private set
    /** Sequence covered by the durable index. */
    var indexSeq: Long = 0; private set
    private var journal: FileHandle? = null
    private var journalName: String? = null
    private var journalPos = 0L
    private var unsyncedBytes = 0L
    private var lastCheckpointNs = System.nanoTime()
    private var lastCompactionNs = System.nanoTime()
    /** fsync calls made (for the I/O-count test: they scale with checkpoints, not blocks). */
    var syncCount = 0; private set
    /** Journal sequence of each block's latest record (0: from the index). */
    private val blockSeq = LongArray(blockCount)
    /** Every record up to here is durable: checkpointed, or in the durable index (C4). */
    var syncedSeq: Long = 0; private set

    /** The blocks of [present] whose records a completed checkpoint or compaction covers. */
    fun durable(present: BitSet): BitSet {
        val out = BitSet()
        var i = present.nextSetBit(0)
        while (i >= 0) { if (blockSeq[i] <= syncedSeq) out.set(i); i = present.nextSetBit(i + 1) }
        return out
    }

    fun blockLength(index: Int): Int = if (index == blockCount - 1) (desc.size - index.toLong() * blockSize).toInt() else blockSize

    /** Writes one block and appends its journal record (not yet durable). Returns its sequence. */
    fun writeBlock(index: Int, bytes: ByteArray): Long {
        require(bytes.size == blockLength(index)) { "block $index: ${bytes.size} bytes, expected ${blockLength(index)}" }
        data.write(index.toLong() * blockSize, bytes, 0, bytes.size)
        val seq = ++lastSeq
        blockSeq[index] = seq
        val j = journal ?: openSegment(seq)
        val rec = record(seq, index, crc32c(bytes), bytes.size)
        j.write(journalPos, rec, 0, rec.size)
        journalPos += rec.size
        unsyncedBytes += bytes.size
        return seq
    }

    fun readAt(pos: Long, buf: ByteArray, off: Int, len: Int): Int = data.read(pos, buf, off, len)

    fun checkpointDue(policy: CachePolicy): Boolean =
        unsyncedBytes >= policy.checkpointBytes || (unsyncedBytes > 0 && System.nanoTime() - lastCheckpointNs >= policy.checkpointNanos)

    fun compactionDue(policy: CachePolicy): Boolean = System.nanoTime() - lastCompactionNs >= policy.compactionNanos && lastSeq > indexSeq

    /** One data fsync, then one journal fsync (C4 checkpoint). */
    fun checkpoint() {
        if (unsyncedBytes == 0L && journal == null) return
        val upTo = lastSeq
        data.sync(); syncCount++
        journal?.let { it.sync(); syncCount++ }
        syncedSeq = upTo
        unsyncedBytes = 0
        lastCheckpointNs = System.nanoTime()
    }

    /**
     * Compaction (C4): checkpoint, write `index.tmp` covering every record up to `S`, fsync, atomic
     * replace, directory sync, then a new journal segment `S+1`; older segments are deleted only after
     * the index is durable. The caller holds the coordinator, so no append interleaves.
     */
    fun compact(bitmap: BitSet, complete: Boolean) {
        checkpoint()
        val s = lastSeq
        writeIndex(bitmap, s, complete)
        indexSeq = s
        journal?.close(); journal = null; journalName = null; journalPos = 0
        for (name in fs.list(dir)) {
            val first = name.removePrefix("journal.").toLongOrNull() ?: continue
            if (name.startsWith("journal.") && first <= s) fs.delete("$dir/$name")
        }
        lastCompactionNs = System.nanoTime()
    }

    private fun writeIndex(bitmap: BitSet, s: Long, complete: Boolean) {
        val bytes = encodeIndex(desc, blockSize, bitmap, s, complete)
        val tmp = fs.open("$dir/index.tmp")
        try { tmp.write(0, bytes, 0, bytes.size); tmp.sync(); syncCount++ } finally { tmp.close() }
        fs.rename("$dir/index.tmp", "$dir/index")
        fs.syncDir(dir)
    }

    private fun openSegment(firstSeq: Long): FileHandle {
        val name = "journal.$firstSeq"
        val h = fs.open("$dir/$name")
        journal = h; journalName = name; journalPos = 0
        fs.syncDir(dir)
        return h
    }

    fun close() { runCatching { journal?.close() }; runCatching { data.close() } }

    companion object {
        const val MAGIC = 0x46534349 // "FSCI"
        const val VERSION = 1
        private const val REC = 24

        fun blocksFor(size: Long, blockSize: Int) = ((size + blockSize - 1) / blockSize).toInt()

        /** A new entry: reserved data file, empty durable index. */
        fun create(fs: FileOps, dir: String, desc: SourceDescription, blockSize: Int): EntryStore {
            fs.mkdirs(dir)
            val data = fs.open("$dir/data")
            val physical = data.reserve(desc.size)
            val st = EntryStore(fs, dir, desc, blockSize, data, physical)
            st.writeIndex(BitSet(), 0, false)
            fs.syncDir(dir.substringBeforeLast('/')) // the new directory entry itself
            return st
        }

        /**
         * Recovery (C4): the durable index, then every journal segment after `S`, record by record,
         * stopping a segment at its first torn record; a block is kept only if its data matches.
         */
        fun recover(fs: FileOps, dir: String): Recovered? {
            val idxBytes = readAll(fs, "$dir/index") ?: return null
            val idx = decodeIndex(idxBytes) ?: return null
            fs.delete("$dir/index.tmp")
            val data = fs.open("$dir/data")
            val st = EntryStore(fs, dir, idx.desc, idx.blockSize, data, physicallyReserved = false)
            val bits = idx.bitmap.clone() as BitSet
            var last = idx.seq
            val segments = fs.list(dir).mapNotNull { n -> n.removePrefix("journal.").toLongOrNull()?.takeIf { n.startsWith("journal.") }?.let { it to n } }.sortedBy { it.first }
            for ((_, name) in segments) {
                val j = readAll(fs, "$dir/$name") ?: continue
                var p = 0
                while (p + REC <= j.size) {
                    val r = parseRecord(j, p) ?: break // torn or garbage: the rest of this segment is ignored
                    p += REC
                    if (r.seq <= idx.seq) continue
                    if (r.block !in 0 until st.blockCount || r.len != st.blockLength(r.block)) break
                    val b = ByteArray(r.len)
                    val n = data.read(r.block.toLong() * idx.blockSize, b, 0, r.len)
                    if (n == r.len && crc32c(b) == r.crc) bits.set(r.block) else bits.clear(r.block)
                    if (r.seq > last) last = r.seq
                }
            }
            st.lastSeq = last
            st.indexSeq = idx.seq
            st.syncedSeq = last
            return Recovered(st, bits, idx.complete && bits.cardinality() == st.blockCount)
        }

        class Recovered(val store: EntryStore, val bitmap: BitSet, val complete: Boolean)

        private class Rec(val seq: Long, val block: Int, val crc: Int, val len: Int)

        private fun record(seq: Long, block: Int, crc: Int, len: Int): ByteArray {
            val b = java.nio.ByteBuffer.allocate(REC)
            b.putLong(seq).putInt(block).putInt(crc).putInt(len)
            b.putInt(crc32c(b.array(), 0, 20))
            return b.array()
        }

        private fun parseRecord(j: ByteArray, p: Int): Rec? {
            val b = java.nio.ByteBuffer.wrap(j, p, REC)
            val seq = b.long; val block = b.int; val crc = b.int; val len = b.int; val rc = b.int
            if (crc32c(j, p, 20) != rc || seq <= 0) return null
            return Rec(seq, block, crc, len)
        }

        private fun readAll(fs: FileOps, path: String): ByteArray? {
            if (!fs.exists(path)) return null
            val h = runCatching { fs.open(path) }.getOrNull() ?: return null
            return h.use {
                val n = it.size().toInt(); val b = ByteArray(n)
                if (n > 0 && it.read(0, b, 0, n) != n) null else b
            }
        }

        class Index(val desc: SourceDescription, val blockSize: Int, val bitmap: BitSet, val seq: Long, val complete: Boolean)

        fun encodeIndex(desc: SourceDescription, blockSize: Int, bitmap: BitSet, seq: Long, complete: Boolean): ByteArray {
            val bo = ByteArrayOutputStream(); val o = DataOutputStream(bo)
            o.writeInt(MAGIC); o.writeInt(VERSION); o.writeInt(blockSize); o.writeLong(desc.size); o.writeLong(seq)
            o.writeBoolean(complete)
            val meta = encodeMeta(desc).toByteArray()
            o.writeInt(meta.size); o.write(meta)
            val bm = bitmap.toByteArray()
            o.writeInt(bm.size); o.write(bm)
            o.flush()
            val body = bo.toByteArray()
            return body + java.nio.ByteBuffer.allocate(4).putInt(crc32c(body)).array()
        }

        fun decodeIndex(b: ByteArray): Index? = runCatching {
            if (b.size < 8) return null
            val crc = java.nio.ByteBuffer.wrap(b, b.size - 4, 4).int
            if (crc32c(b, 0, b.size - 4) != crc) return null
            val i = DataInputStream(b.inputStream(0, b.size - 4))
            if (i.readInt() != MAGIC || i.readInt() != VERSION) return null
            val bs = i.readInt(); val size = i.readLong(); val seq = i.readLong(); val complete = i.readBoolean()
            val meta = ByteArray(i.readInt()).also { i.readFully(it) }
            val bm = ByteArray(i.readInt()).also { i.readFully(it) }
            val desc = decodeMeta(String(meta), size) ?: return null
            Index(desc, bs, BitSet.valueOf(bm), seq, complete)
        }.getOrNull()

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun dec(s: String) = URLDecoder.decode(s, "UTF-8")

        fun encodeMeta(d: SourceDescription): String = buildString {
            append("provider=").append(enc(d.key.provider)).append('\n')
            append("id=").append(enc(d.key.id)).append('\n')
            d.bitrateBps?.let { append("bitrate=").append(it).append('\n') }
            for ((k, v) in d.metadata.toSortedMap()) append("m.").append(enc(k)).append('=').append(enc(v)).append('\n')
        }

        fun decodeMeta(s: String, size: Long): SourceDescription? {
            val kv = s.lines().filter { '=' in it }.map { it.substringBefore('=') to it.substringAfter('=') }
            val p = kv.firstOrNull { it.first == "provider" }?.second?.let(::dec) ?: return null
            val id = kv.firstOrNull { it.first == "id" }?.second?.let(::dec) ?: return null
            val br = kv.firstOrNull { it.first == "bitrate" }?.second?.toLongOrNull()
            val meta = kv.filter { it.first.startsWith("m.") }.associate { dec(it.first.removePrefix("m.")) to dec(it.second) }
            return SourceDescription(SourceKey(p, id), size, meta, br)
        }
    }
}

/** Cache tuning (C4–C6). Tests shrink the intervals. */
data class CachePolicy(
    val blockSize: Int = 64 * 1024,
    val quotaBytes: Long = 2L shl 30,
    val checkpointBytes: Long = 4L shl 20,
    val checkpointNanos: Long = 5_000_000_000,
    val compactionNanos: Long = 60_000_000_000,
    val progressTimeoutNanos: Long = 15_000_000_000,
    val readDeadlineNanos: Long = 120_000_000_000,
    val maxCopyBytes: Int = 256 * 1024,
    val ringAllowanceBytes: Long = 128L shl 20,
    val maxRingBytes: Long = 64L shl 20,
    val maxRings: Int = 2,
    val diskMarginBytes: Long = 256L shl 20,
    val writerJoinMs: Long = 5_000,
    /** Lower bound of the reserved area (C5); tests shrink it. */
    val reservedMinBytes: Long = 512L shl 20,
    /** Share of the quota reserved for the current and next streams (Settings; C5 default 25 %). */
    val reservedShare: Double = 0.25,
) {
    /** The reserved area: max(share of the quota, 512 MB), inside the quota (C5); never more than the quota. */
    val reservedBytes: Long get() = minOf(quotaBytes, maxOf((quotaBytes * reservedShare.coerceIn(0.1, 0.5)).toLong(), reservedMinBytes))
}
