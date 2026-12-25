package com.fidelis.player.acquire

import android.system.ErrnoException
import android.system.Os
import com.fidelis.stream.PhysicalAllocator

/**
 * C4 on Android: `posix_fallocate` (mode 0) reserves real blocks for a stream-cache file on ext4 and f2fs, so a
 * stream never hits ENOSPC mid-write and the file is not sparse. Returns false where the file system refuses.
 */
object Fallocate : PhysicalAllocator {
    override fun allocate(raf: java.io.RandomAccessFile, path: String, size: Long): Boolean =
        try { Os.posix_fallocate(raf.fd, 0, size); true } catch (e: ErrnoException) { false }
}
