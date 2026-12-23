package com.fidelis.torrent

import com.fidelis.acquisition.provider.TransferSource
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A read-only channel over an OS handle the engine passed to Fidelis (plan step 7, `ft_open_file`).
 * Positional reads only (its own position field, no shared cursor); `read` is synchronized; `close`
 * is idempotent and closes the handle exactly once. The handle is never reopened by path.
 */
abstract class HandleChannel : SeekableByteChannel, TransferSource {
    private val closed = AtomicBoolean(false)
    private var pos = 0L
    private val sizeOnce by lazy { nativeSize() }

    protected abstract fun nativeSize(): Long
    /** Reads up to [n] bytes at [offset] into [buf]; returns the count (0 only at end of file). */
    protected abstract fun nativeRead(buf: ByteArray, n: Int, offset: Long): Int
    protected abstract fun nativeClose()

    override val size: Long get() = sizeOnce
    override val channel get() = this
    override fun size(): Long = sizeOnce
    override fun isOpen() = !closed.get()
    override fun position() = pos
    override fun position(newPosition: Long): SeekableByteChannel { require(newPosition >= 0); pos = newPosition; return this }
    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    @Synchronized
    override fun read(dst: ByteBuffer): Int {
        if (closed.get()) throw ClosedChannelException()
        if (!dst.hasRemaining()) return 0
        if (pos >= size) return -1
        val n = minOf(dst.remaining().toLong(), 1L shl 20, size - pos).toInt()
        val tmp = ByteArray(n)
        val got = nativeRead(tmp, n, pos)
        if (got == 0) throw IOException("read returned 0 bytes at $pos before the end ($size)")
        dst.put(tmp, 0, got)
        pos += got
        return got
    }

    override fun close() { if (closed.compareAndSet(false, true)) nativeClose() }
}

/** Windows: ReadFile with an OVERLAPPED offset on a synchronous handle (no FILE_FLAG_OVERLAPPED). */
class NativeHandleChannel(private val handle: Long) : HandleChannel() {
    private interface K32 : StdCallLibrary {
        fun ReadFile(h: WinNT.HANDLE, buf: ByteArray, n: Int, read: IntByReference, ov: WinBase.OVERLAPPED): Boolean
        fun GetFileSizeEx(h: WinNT.HANDLE, size: LongByReference): Boolean
        fun CloseHandle(h: WinNT.HANDLE): Boolean
    }
    private val k32 by lazy { Native.load("kernel32", K32::class.java, W32APIOptions.DEFAULT_OPTIONS) }
    private val h = WinNT.HANDLE(Pointer(handle))

    init { require(handle != -1L && handle != 0L) { "invalid handle" } }

    override fun nativeSize(): Long {
        val r = LongByReference()
        if (!k32.GetFileSizeEx(h, r)) throw IOException("GetFileSizeEx failed (Win32 error ${Native.getLastError()})")
        return r.value
    }

    override fun nativeRead(buf: ByteArray, n: Int, offset: Long): Int {
        val ov = WinBase.OVERLAPPED().apply { Offset = offset.toInt(); OffsetHigh = (offset ushr 32).toInt(); Internal = BaseTSD.ULONG_PTR(0); InternalHigh = BaseTSD.ULONG_PTR(0) }
        val read = IntByReference()
        if (!k32.ReadFile(h, buf, n, read, ov)) {
            val err = Native.getLastError()
            if (err == ERROR_HANDLE_EOF) return 0
            throw IOException("ReadFile failed (Win32 error $err)")
        }
        return read.value
    }

    override fun nativeClose() { k32.CloseHandle(h) }

    companion object { const val ERROR_HANDLE_EOF = 38 }
}

/** Linux/macOS desktops: pread on the passed descriptor. (Android adopts the fd in a ParcelFileDescriptor.) */
class FdChannel(private val fd: Int) : HandleChannel() {
    private interface LibC : Library {
        fun pread(fd: Int, buf: ByteArray, n: Long, off: Long): Long
        fun lseek(fd: Int, off: Long, whence: Int): Long
        fun close(fd: Int): Int
    }
    private val c by lazy { Native.load(if (Platform.isWindows()) "msvcrt" else "c", LibC::class.java) }

    init { require(fd >= 0) { "invalid descriptor" } }

    override fun nativeSize(): Long = c.lseek(fd, 0, 2 /* SEEK_END */).also { if (it < 0) throw IOException("lseek failed (errno ${Native.getLastError()})") }
    override fun nativeRead(buf: ByteArray, n: Int, offset: Long): Int {
        while (true) {
            val r = c.pread(fd, buf, n.toLong(), offset)
            if (r >= 0) return r.toInt()
            val e = Native.getLastError()
            if (e != 4 /* EINTR */) throw IOException("pread failed (errno $e)")
        }
    }
    override fun nativeClose() { c.close(fd) }
}
