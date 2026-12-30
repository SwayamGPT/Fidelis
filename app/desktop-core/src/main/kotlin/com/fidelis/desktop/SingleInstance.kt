package com.fidelis.desktop

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock

/**
 * One Fidelis per user: two players would fight over the exclusive device and the library
 * database. An OS file lock (released automatically if the process dies) on a file in [dir].
 */
class SingleInstance private constructor(private val channel: FileChannel, private val lock: FileLock) : AutoCloseable {
    override fun close() { runCatching { lock.release() }; runCatching { channel.close() } }

    companion object {
        /** The lock, or null if another Fidelis holds it. */
        fun tryAcquire(dir: File): SingleInstance? {
            dir.mkdirs()
            val ch = RandomAccessFile(File(dir, "instance.lock"), "rw").channel
            val lock = try { ch.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
            if (lock == null) { ch.close(); return null }
            return SingleInstance(ch, lock)
        }
    }
}
