package com.fidelis.torrent.stream

import com.fidelis.stream.CachePolicy
import com.fidelis.stream.CloseMode
import com.fidelis.stream.RealFileOps
import com.fidelis.stream.ReadResult
import com.fidelis.stream.SourceState
import com.fidelis.stream.StreamController
import com.fidelis.stream.StreamHandle
import com.fidelis.torrent.discovery.ArchiveSource
import org.junit.Assume.assumeTrue
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Gate 6: Archive streaming against archive.org itself (real redirects to storage nodes, real ETags and
 * Range answers), on a CC BY item from the calibration set. Runs only with FIDELIS_LIVE_ARCHIVE set (CI job).
 * Prints the timings; these are CI-network figures, not device measurements.
 */
class ArchiveLiveTest {
    @Test fun a_real_archive_file_streams_seeks_and_completes_md5_checked() {
        assumeTrue(System.getenv("FIDELIS_LIVE_ARCHIVE") != null)
        val id = "Abglanz"
        val f = ArchiveSource().files(id).filter { it.name.endsWith(".flac", true) && it.md5 != null }.minByOrNull { it.size }
            ?: fail("no FLAC with an MD5 in $id")
        println("live archive: $id/${f.name}, ${f.size} bytes, md5 ${f.md5}")
        val p = ArchiveStreamProvider()
        val c = StreamController(RealFileOps(), createTempDirectory("archive-live").toString(),
            CachePolicy(quotaBytes = 512L shl 20, reservedMinBytes = 64L shl 20, diskMarginBytes = 0, progressTimeoutNanos = 15_000_000_000, readDeadlineNanos = 120_000_000_000), listOf(p))
        val ref = ArchiveStreamProvider.Ref(id, f.name, f.size, f.md5).encode()
        val t0 = System.nanoTime()
        val h = c.open("archive", ref)
        val head = readAt(h, 0, 65_536)
        val first = (System.nanoTime() - t0) / 1_000_000
        assertEquals("fLaC", String(head, 0, 4, Charsets.US_ASCII), "a FLAC file starts with fLaC")
        println("live archive: first 64 KiB in $first ms")
        val mid = f.size / 2
        val t1 = System.nanoTime()
        h.aim(mid, 1)
        readAt(h, mid, 65_536)
        val seek = (System.nanoTime() - t1) / 1_000_000
        println("live archive: seek to the middle and 64 KiB in $seek ms; mode note: ${h.status().note}")
        val t2 = System.nanoTime()
        val all = readAt(h, 0, f.size.toInt(), 600_000)
        val whole = (System.nanoTime() - t2) / 1_000_000
        val md5 = MessageDigest.getInstance("MD5").digest(all).joinToString("") { "%02x".format(it) }
        assertEquals(f.md5, md5, "the streamed bytes match the Archive's listed MD5")
        val end = System.currentTimeMillis() + 60_000
        while (h.status().state != SourceState.COMPLETE) { if (System.currentTimeMillis() > end) fail("state ${h.status().state} (${h.status().note})"); Thread.sleep(50) }
        assertEquals("integrity checked (matches the Archive's listed MD5)", h.status().note)
        println("live archive: whole file in $whole ms (${"%.2f".format(f.size / 1e6 / (whole / 1000.0))} MB/s); complete, integrity checked; ${p.requests.get()} requests")
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
        assertTrue(p.requests.get() >= 1)
    }

    private fun readAt(h: StreamHandle, offset: Long, len: Int, timeoutMs: Long = 120_000): ByteArray {
        val b = ByteArray(len); var got = 0
        val end = System.currentTimeMillis() + timeoutMs
        while (got < len) {
            if (System.currentTimeMillis() > end) fail("read at $offset timed out at $got (${h.status().state}, ${h.status().note})")
            when (val r = h.source().read(offset + got, b, got, len - got, h.readContext())) {
                is ReadResult.Bytes -> got += r.n
                ReadResult.Stalled -> {}
                else -> fail("read at $offset: $r (${h.status().note})")
            }
        }
        return b
    }
}
