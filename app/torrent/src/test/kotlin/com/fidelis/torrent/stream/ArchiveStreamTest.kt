package com.fidelis.torrent.stream

import com.fidelis.stream.CachePolicy
import com.fidelis.stream.CloseMode
import com.fidelis.stream.ReadResult
import com.fidelis.stream.RealFileOps
import com.fidelis.stream.SourceKey
import com.fidelis.stream.SourceState
import com.fidelis.stream.StreamController
import com.fidelis.stream.StreamHandle
import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Gate 5: Internet Archive streaming over HTTP Range, against a fixture server that misbehaves on demand (C9). */
class ArchiveStreamTest {
    private val content = Random(21).nextBytes(1_500_000)
    private val md5 = MessageDigest.getInstance("MD5").digest(content).joinToString("") { "%02x".format(it) }

    /** How the fixture server answers. */
    private class Mode {
        @Volatile var ignoreRange = false
        @Volatile var wrongStart = false
        @Volatile var wrongTotal = false
        @Volatile var gzip = false
        @Volatile var notFound = false
        @Volatile var refuse416Once = false
        @Volatile var dropFirstAt: Int? = null
        @Volatile var etagFromRequest: Int? = null // from this request on, a different ETag
        @Volatile var bytesPerSecond: Long? = null
        @Volatile var body: ByteArray? = null // serve other bytes than the listed ones
        @Volatile var changedFromRequest: Pair<Int, ByteArray>? = null // from this request on, other bytes
    }

    private val mode = Mode()
    private val requests = AtomicInteger()
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/download/item/") { ex ->
            val n = requests.incrementAndGet()
            val data = mode.changedFromRequest?.takeIf { n >= it.first }?.second ?: mode.body ?: content
            try {
                if (mode.notFound) { ex.sendResponseHeaders(404, -1); return@createContext }
                if (mode.refuse416Once && n == 1) { ex.sendResponseHeaders(416, -1); return@createContext }
                ex.responseHeaders.add("ETag", if (mode.etagFromRequest != null && n >= mode.etagFromRequest!!) "\"v2\"" else "\"v1\"")
                if (mode.gzip) ex.responseHeaders.add("Content-Encoding", "gzip")
                val range = ex.requestHeaders.getFirst("Range")?.let { Regex("""bytes=(\d+)-""").find(it)?.groupValues?.get(1)?.toInt() }
                val from = if (range != null && !mode.ignoreRange) range else 0
                if (range != null && !mode.ignoreRange) {
                    val start = if (mode.wrongStart) from + 1 else from
                    val total = if (mode.wrongTotal) data.size + 7 else data.size
                    ex.responseHeaders.add("Content-Range", "bytes $start-${data.size - 1}/$total")
                    ex.sendResponseHeaders(206, (data.size - from).toLong())
                } else ex.sendResponseHeaders(200, data.size.toLong())
                ex.responseBody.use { out ->
                    var pos = from
                    val drop = if (n == 1) mode.dropFirstAt else null
                    while (pos < data.size) {
                        val k = minOf(16_384, data.size - pos, drop?.let { it - pos }?.takeIf { it > 0 } ?: Int.MAX_VALUE)
                        out.write(data, pos, k); pos += k
                        if (drop != null && pos >= drop) { ex.close(); return@createContext } // cut mid-block
                        mode.bytesPerSecond?.let { Thread.sleep(k * 1000L / it) }
                    }
                }
            } catch (_: java.io.IOException) {}
        }
        executor = java.util.concurrent.Executors.newCachedThreadPool() // like a real server: requests answered concurrently
        start()
    }
    @AfterTest fun stop() { server.stop(0); (server.executor as java.util.concurrent.ExecutorService).shutdownNow() }

    private val base = "http://127.0.0.1:${server.address.port}".toHttpUrl()
    private fun rig(withMd5: Boolean = true): Triple<ArchiveStreamProvider, StreamController, String> {
        val p = ArchiveStreamProvider(base, { listOf(InetAddress.getLoopbackAddress()) }, testLocal = true)
        val c = StreamController(RealFileOps(), createTempDirectory("archive-cache").toString(),
            CachePolicy(quotaBytes = 64L shl 20, reservedMinBytes = 8L shl 20, diskMarginBytes = 0, progressTimeoutNanos = 3_000_000_000, readDeadlineNanos = 20_000_000_000), listOf(p))
        val ref = ArchiveStreamProvider.Ref("item", "Disc 1/01 Song.flac", content.size.toLong(), if (withMd5) md5 else null).encode()
        return Triple(p, c, ref)
    }

    private fun readAt(h: StreamHandle, offset: Long, len: Int, timeoutMs: Long = 20_000): ByteArray {
        val b = ByteArray(len); var got = 0
        val end = System.currentTimeMillis() + timeoutMs
        while (got < len) {
            if (System.currentTimeMillis() > end) fail("read at $offset timed out at $got")
            when (val r = h.source().read(offset + got, b, got, len - got, h.readContext())) {
                is ReadResult.Bytes -> got += r.n
                ReadResult.Stalled -> {}
                else -> fail("read at $offset: $r")
            }
        }
        return b
    }

    private fun waitState(h: StreamHandle, s: SourceState, ms: Long = 20_000) {
        val end = System.currentTimeMillis() + ms
        while (h.status().state != s) { if (System.currentTimeMillis() > end) fail("state ${h.status().state}, expected $s (note ${h.status().note})"); Thread.sleep(20) }
    }

    @Test fun range_honoured_streams_exactly_and_completes_md5_checked() {
        val (_, c, ref) = rig()
        val h = c.open("archive", ref)
        assertContentEquals(content, readAt(h, 0, content.size))
        waitState(h, SourceState.COMPLETE)
        assertEquals("integrity checked (matches the Archive's listed MD5)", h.status().note)
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_seek_with_range_support_jumps_to_the_offset() {
        mode.bytesPerSecond = 300_000
        val (_, c, ref) = rig()
        val h = c.open("archive", ref)
        val t0 = System.currentTimeMillis()
        h.aim(1_300_000, 1)
        assertContentEquals(content.copyOfRange(1_300_000, 1_310_000), readAt(h, 1_300_000, 10_000))
        assertTrue(System.currentTimeMillis() - t0 < 3_000, "jumped with a Range request (in order: ~4.3 s)")
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_server_ignoring_range_is_read_sequentially_from_byte_zero() {
        mode.ignoreRange = true
        val (_, c, ref) = rig()
        val h = c.open("archive", ref)
        h.aim(1_000_000, 1)
        // The body starts at byte 0: it is never written at the asked offset, so the bytes are right.
        assertContentEquals(content.copyOfRange(1_000_000, 1_020_000), readAt(h, 1_000_000, 20_000))
        assertEquals("This server doesn't allow seeking ahead", h.status().note)
        waitState(h, SourceState.COMPLETE)
        assertContentEquals(content, readAt(h, 0, content.size))
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_wrong_content_range_start_or_total_means_the_source_changed() {
        for (wrongStart in listOf(true, false)) {
            mode.wrongStart = wrongStart; mode.wrongTotal = !wrongStart
            val (_, c, ref) = rig()
            val h = c.open("archive", ref)
            waitState(h, SourceState.SOURCE_UNAVAILABLE)
            h.close(CloseMode.CANCEL_TRANSFER); c.close()
        }
    }

    @Test fun a_changed_etag_invalidates_the_source() {
        mode.bytesPerSecond = 400_000
        mode.etagFromRequest = 2
        val (_, c, ref) = rig()
        val h = c.open("archive", ref)
        readAt(h, 0, 10_000)
        h.aim(1_200_000, 1) // a new request: its ETag differs
        waitState(h, SourceState.SOURCE_UNAVAILABLE)
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun a_connection_dropped_mid_block_never_commits_the_partial_block() {
        mode.dropFirstAt = 100_123 // inside the second 64 KiB block
        val (_, c, ref) = rig()
        val h = c.open("archive", ref)
        assertContentEquals(content, readAt(h, 0, content.size))
        waitState(h, SourceState.COMPLETE)
        assertTrue(requests.get() >= 2, "reconnected")
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun compressed_responses_and_missing_files_are_refused() {
        mode.gzip = true
        rig().let { (_, c, ref) -> val h = c.open("archive", ref); waitState(h, SourceState.SOURCE_UNAVAILABLE); h.close(CloseMode.CANCEL_TRANSFER); c.close() }
        mode.gzip = false; mode.notFound = true
        rig().let { (_, c, ref) -> val h = c.open("archive", ref); waitState(h, SourceState.SOURCE_UNAVAILABLE); h.close(CloseMode.CANCEL_TRANSFER); c.close() }
    }

    @Test fun a_416_is_retried_once() {
        mode.refuse416Once = true
        val (_, c, ref) = rig()
        val h = c.open("archive", ref)
        assertContentEquals(content, readAt(h, 0, content.size))
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }

    @Test fun md5_mismatch_is_damaged_and_no_md5_is_unverified() {
        mode.body = content.copyOf().also { it[777_777] = (it[777_777] + 1).toByte() }
        rig().let { (_, c, ref) ->
            val h = c.open("archive", ref)
            waitState(h, SourceState.INTEGRITY_FAILURE)
            h.close(CloseMode.CANCEL_TRANSFER); c.close()
        }
        mode.body = null
        rig(withMd5 = false).let { (_, c, ref) ->
            val h = c.open("archive", ref)
            waitState(h, SourceState.COMPLETE)
            assertEquals("unverified (the Archive lists no checksum for this file)", h.status().note)
            h.close(CloseMode.CANCEL_TRANSFER); c.close()
        }
    }

    @Test fun a_sequential_reconnect_compares_cached_bytes_and_detects_a_change() {
        mode.ignoreRange = true
        mode.dropFirstAt = 700_000
        val (_, c, ref) = rig()
        // The reconnect (request 2) reads from byte 0 again, but the file now differs early on: the cache sees it.
        mode.changedFromRequest = 2 to content.copyOf().also { it[50_000] = (it[50_000] + 1).toByte() }
        val h = c.open("archive", ref)
        waitState(h, SourceState.SOURCE_UNAVAILABLE)
        assertTrue(requests.get() >= 2)
        assertTrue(c.entry(SourceKey("archive", "item/Disc 1/01 Song.flac"))!!.bitmap().cardinality() > 0)
        h.close(CloseMode.CANCEL_TRANSFER); c.close()
    }
}
