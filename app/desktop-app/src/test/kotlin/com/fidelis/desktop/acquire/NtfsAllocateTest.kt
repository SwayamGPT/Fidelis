package com.fidelis.desktop.acquire

import com.fidelis.stream.RealFileOps
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** C4 / C15 on NTFS (Windows CI): stream-cache space is physically reserved and reads back as zeros. */
class NtfsAllocateTest {
    @Test fun reserve_allocates_clusters_and_exposes_no_old_data() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val dir = File(System.getProperty("java.io.tmpdir"), "fidelis-alloc-${System.nanoTime()}").apply { mkdirs() }
        try {
            // Leave old data on the disk first: write and delete a file of non-zero bytes.
            File(dir, "old").apply { writeBytes(ByteArray(32 shl 20) { 0x5A }); delete() }
            val path = File(dir, "data").path
            val size = 48L shl 20
            RealFileOps(NtfsAllocate).open(path).use { h ->
                assertTrue(h.reserve(size), "NTFS reports the reservation as physical")
                assertEquals(size, h.size(), "the file has its final length")
                val alloc = NtfsAllocate.allocatedBytes(path)
                println("NTFS allocation: $alloc bytes for a $size-byte file")
                assertTrue(alloc >= size, "allocated $alloc bytes, at least $size")
                val buf = ByteArray(1 shl 20)
                for (pos in listOf(0L, size / 2, size - buf.size)) {
                    assertEquals(buf.size, h.read(pos, buf, 0, buf.size))
                    assertTrue(buf.all { it == 0.toByte() }, "reserved space reads as zeros at $pos")
                }
                // Writes into the reserved space land where they should.
                h.write(size - 4, byteArrayOf(1, 2, 3, 4), 0, 4); h.sync()
                val tail = ByteArray(4); h.read(size - 4, tail, 0, 4)
                assertEquals(listOf<Byte>(1, 2, 3, 4), tail.toList())
            }
        } finally { dir.deleteRecursively() }
    }
}
