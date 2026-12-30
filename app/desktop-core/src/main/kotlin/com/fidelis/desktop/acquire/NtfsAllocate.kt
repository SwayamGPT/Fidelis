package com.fidelis.desktop.acquire

import com.fidelis.stream.PhysicalAllocator
import com.sun.jna.Memory
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinNT

/**
 * C4 on Windows: reserves clusters for a stream-cache file with `SetFileInformationByHandle(FileAllocationInfo)`.
 * NTFS keeps the valid data length, so the reserved space reads as zeros and never exposes old disk contents.
 * A second handle is opened with full sharing (Java's own handle shares read and write).
 */
object NtfsAllocate : PhysicalAllocator {
    override fun allocate(raf: java.io.RandomAccessFile, path: String, size: Long): Boolean {
        if (!System.getProperty("os.name").startsWith("Windows")) return false
        val k = Kernel32.INSTANCE
        val h = k.CreateFile(path, WinNT.GENERIC_WRITE,
            WinNT.FILE_SHARE_READ or WinNT.FILE_SHARE_WRITE or WinNT.FILE_SHARE_DELETE, null, WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null)
        if (h == WinBase.INVALID_HANDLE_VALUE) return false
        try {
            val info = Memory(8).apply { setLong(0, size) } // FILE_ALLOCATION_INFO { LARGE_INTEGER AllocationSize }
            return k.SetFileInformationByHandle(h, WinBase.FileAllocationInfo, info, com.sun.jna.platform.win32.WinDef.DWORD(8))
        } finally { k.CloseHandle(h) }
    }

    /** The space NTFS has allocated to [path] (FILE_STANDARD_INFO.AllocationSize), for tests and diagnostics. */
    fun allocatedBytes(path: String): Long {
        val k = Kernel32.INSTANCE
        val h = k.CreateFile(path, WinNT.GENERIC_READ, WinNT.FILE_SHARE_READ or WinNT.FILE_SHARE_WRITE or WinNT.FILE_SHARE_DELETE,
            null, WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null)
        check(h != WinBase.INVALID_HANDLE_VALUE) { "cannot open $path" }
        try {
            val m = Memory(24) // FILE_STANDARD_INFO: AllocationSize, EndOfFile, NumberOfLinks, DeletePending, Directory
            check(k.GetFileInformationByHandleEx(h, WinBase.FileStandardInfo, m, com.sun.jna.platform.win32.WinDef.DWORD(24))) { "GetFileInformationByHandleEx failed" }
            return m.getLong(0)
        } finally { k.CloseHandle(h) }
    }
}
