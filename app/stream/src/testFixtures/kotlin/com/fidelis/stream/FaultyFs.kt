package com.fidelis.stream

import java.io.IOException
import kotlin.random.Random

/**
 * An in-memory file system that models what a crash or power loss can leave behind (C4, C15):
 * - file writes stay pending until `sync`;
 * - creates, renames and deletes stay pending until `syncDir` of their directory;
 * - [crash] keeps a random subset of pending writes (reordered, the last one possibly torn) and a
 *   random prefix of pending directory operations.
 * Linux/JVM evidence only: real-file-system runs are separate (C15).
 */
class FaultyFs(private val seed: Long = 1) : FileOps {
    private class Write(val pos: Long, val bytes: ByteArray)
    private class MemFile(var durable: ByteArray = ByteArray(0)) {
        val pending = ArrayList<Write>()
        fun current(): ByteArray { var c = durable; for (w in pending) c = apply(c, w.pos, w.bytes); return c }
    }
    private sealed interface DirOp { val dir: String }
    private data class Link(override val dir: String, val path: String, val id: Long?) : DirOp // id null = delete

    private val lock = Any()
    private var nextId = 1L
    private val files = HashMap<Long, MemFile>()
    private val current = HashMap<String, Long>()
    private val durable = HashMap<String, Long>()
    private val pendingDir = ArrayList<DirOp>()
    var syncs = 0; private set
    var freeBytes: Long = Long.MAX_VALUE
    /** After this many more writes, writes fail as if the disk were full. */
    var failWritesAfter: Int? = null
    /** After this many more mutating operations, the process "dies": every call throws [SimulatedCrash]. */
    var crashAfterOps: Int? = null
    @Volatile var crashed = false; private set

    class SimulatedCrash : RuntimeException("simulated crash")

    private fun op() {
        if (crashed) throw SimulatedCrash()
        crashAfterOps?.let { if (it <= 0) { crashed = true; throw SimulatedCrash() }; crashAfterOps = it - 1 }
    }

    private fun parent(p: String) = p.substringBeforeLast('/', "")

    override fun open(path: String): FileHandle = synchronized(lock) {
        if (path !in current) op()
        val id = current[path] ?: (nextId++).also { files[it] = MemFile(); current[path] = it; pendingDir += Link(parent(path), path, it) }
        Handle(id)
    }

    private inner class Handle(val id: Long) : FileHandle {
        override fun size(): Long = synchronized(lock) { files[id]!!.current().size.toLong() }
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int = synchronized(lock) {
            val c = files[id]!!.current()
            if (pos >= c.size) return -1
            val n = minOf(len.toLong(), c.size - pos).toInt()
            System.arraycopy(c, pos.toInt(), buf, off, n); n
        }
        override fun write(pos: Long, buf: ByteArray, off: Int, len: Int) {
            synchronized(lock) {
                op()
                failWritesAfter?.let { if (it <= 0) throw IOException("No space left on device"); failWritesAfter = it - 1 }
                files[id]!!.pending += Write(pos, buf.copyOfRange(off, off + len))
            }
        }
        override fun sync() { synchronized(lock) { op(); val f = files[id]!!; f.durable = f.current(); f.pending.clear(); syncs++ } }
        override fun reserve(size: Long) = false
        override fun close() {}
    }

    override fun exists(path: String) = synchronized(lock) { path in current || current.keys.any { it.startsWith("$path/") } }
    override fun rename(from: String, to: String) {
        synchronized(lock) {
            op()
            val id = current.remove(from) ?: throw IOException("no $from")
            current[to] = id
            pendingDir += Link(parent(from), from, null); pendingDir += Link(parent(to), to, id)
        }
    }
    override fun delete(path: String) {
        synchronized(lock) {
            op()
            val gone = current.keys.filter { it == path || it.startsWith("$path/") }
            for (p in gone) { current.remove(p); pendingDir += Link(parent(p), p, null) }
        }
    }
    override fun list(dir: String): List<String> = synchronized(lock) {
        current.keys.filter { parent(it) == dir || it.startsWith("$dir/") }.map { it.removePrefix("$dir/").substringBefore('/') }.distinct().sorted()
    }
    override fun mkdirs(dir: String) {}
    override fun syncDir(dir: String) {
        synchronized(lock) {
            op()
            val (mine, rest) = pendingDir.partition { it.dir == dir }
            for (op in mine) applyLink(durable, op as Link)
            pendingDir.clear(); pendingDir += rest
            syncs++
        }
    }
    override fun freeSpace(dir: String) = freeBytes

    private fun applyLink(m: HashMap<String, Long>, l: Link) { if (l.id == null) m.remove(l.path) else m[l.path] = l.id }

    /**
     * The state a crash leaves: a new file system with only durable data plus a random subset of what was
     * pending. [mode] 0 = drop everything pending; 1 = random subset, reordered, last one torn; 2 = keep
     * everything pending (a clean kill after the writes reached the device).
     */
    fun crash(rng: Random = Random(seed), mode: Int = 1): FaultyFs = synchronized(lock) {
        val out = FaultyFs(seed + 1)
        val names = HashMap(durable)
        val keepDir = when (mode) { 0 -> 0; 2 -> pendingDir.size; else -> rng.nextInt(pendingDir.size + 1) }
        for (op in pendingDir.take(keepDir)) applyLink(names, op as Link)
        for ((id, f) in files) {
            var c = f.durable
            val kept = when (mode) { 0 -> emptyList(); 2 -> f.pending.toList(); else -> f.pending.filter { rng.nextBoolean() }.shuffled(rng) }
            for ((k, w) in kept.withIndex()) {
                val torn = mode == 1 && k == kept.lastIndex && rng.nextInt(4) == 0
                c = apply(c, w.pos, if (torn) w.bytes.copyOf(rng.nextInt(w.bytes.size + 1)) else w.bytes)
            }
            out.files[id] = MemFile(c)
        }
        out.nextId = nextId
        out.current.putAll(names); out.durable.putAll(names)
        out
    }

    companion object {
        private fun apply(c: ByteArray, pos: Long, b: ByteArray): ByteArray {
            val end = (pos + b.size).toInt()
            val out = if (end > c.size) c.copyOf(end) else c.copyOf()
            System.arraycopy(b, 0, out, pos.toInt(), b.size)
            return out
        }
    }
}
