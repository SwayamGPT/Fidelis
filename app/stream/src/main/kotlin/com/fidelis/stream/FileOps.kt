package com.fidelis.stream

import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * The file operations the cache needs, so durability can be tested against a fault-injecting
 * implementation (C4, C15). Paths are '/'-separated strings.
 */
interface FileOps {
    fun open(path: String): FileHandle
    fun exists(path: String): Boolean
    /** Atomic replace of [to] by [from]. */
    fun rename(from: String, to: String)
    fun delete(path: String)
    fun list(dir: String): List<String>
    fun mkdirs(dir: String)
    /** Makes completed renames/creates in [dir] durable where the platform allows it. */
    fun syncDir(dir: String)
    fun freeSpace(dir: String): Long
}

interface FileHandle : AutoCloseable {
    fun size(): Long
    fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int
    fun write(pos: Long, buf: ByteArray, off: Int, len: Int)
    fun sync()
    /** Reserves [size] bytes. Returns true only when the space is physically allocated (C4). */
    fun reserve(size: Long): Boolean
}

/**
 * Real files. Physical reservation is a hook: on Android it is set to `Os.posix_fallocate`
 * (gate 6); on the JVM there is no fallocate, so admission falls back to a free-space check (C4).
 */
class RealFileOps(private val allocate: ((RandomAccessFile, Long) -> Boolean)? = null) : FileOps {
    private fun p(s: String): Path = Paths.get(s)

    override fun open(path: String): FileHandle {
        p(path).parent?.let { Files.createDirectories(it) }
        val raf = RandomAccessFile(path, "rw")
        // RandomAccessFile I/O, not FileChannel: an interrupted thread closes a FileChannel for every user
        // of it, and writers are cancelled by interruption. Positioned access is serialised per handle.
        return object : FileHandle {
            private val io = Any()
            override fun size() = synchronized(io) { raf.length() }
            override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int = synchronized(io) {
                if (pos >= raf.length()) return -1
                raf.seek(pos)
                var done = 0
                while (done < len) { val n = raf.read(buf, off + done, len - done); if (n <= 0) break; done += n }
                if (done == 0 && len > 0) -1 else done
            }
            override fun write(pos: Long, buf: ByteArray, off: Int, len: Int) = synchronized(io) { raf.seek(pos); raf.write(buf, off, len) }
            override fun sync() = synchronized(io) { raf.fd.sync() }
            override fun reserve(size: Long): Boolean = synchronized(io) {
                val physical = allocate?.invoke(raf, size) ?: false
                if (!physical && raf.length() < size) raf.setLength(size)
                physical
            }
            override fun close() = synchronized(io) { raf.close() }
        }
    }

    override fun exists(path: String) = Files.exists(p(path))
    override fun rename(from: String, to: String) {
        try { Files.move(p(from), p(to), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (e: AtomicMoveNotSupportedException) { Files.move(p(from), p(to), StandardCopyOption.REPLACE_EXISTING) }
    }
    override fun delete(path: String) {
        val f = p(path)
        if (Files.isDirectory(f)) Files.walk(f).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        else Files.deleteIfExists(f)
    }
    override fun list(dir: String): List<String> =
        if (!Files.isDirectory(p(dir))) emptyList() else Files.list(p(dir)).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
    override fun mkdirs(dir: String) { Files.createDirectories(p(dir)) }
    override fun syncDir(dir: String) {
        // POSIX: fsync on the directory. Windows has no directory sync (documented guarantee, C4).
        if (System.getProperty("os.name").startsWith("Windows")) return
        runCatching { FileChannel.open(p(dir), StandardOpenOption.READ).use { it.force(true) } }
    }
    override fun freeSpace(dir: String): Long = runCatching { Files.getFileStore(p(dir)).usableSpace }.getOrDefault(Long.MAX_VALUE)
}
