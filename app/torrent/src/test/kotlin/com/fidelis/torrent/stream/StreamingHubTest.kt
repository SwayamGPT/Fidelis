package com.fidelis.torrent.stream

import com.fidelis.playback.PlayState
import com.fidelis.stream.SourceState
import com.fidelis.stream.StreamItem
import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Gate 6: what the apps use (StreamingHub): queue items, labels, the cached prefix for Save to library, Clear. */
class StreamingHubTest {
    private val content = Random(3).nextBytes(800_000)
    private val md5 = MessageDigest.getInstance("MD5").digest(content).joinToString("") { "%02x".format(it) }
    @Volatile private var bytesPerSecond: Long? = null
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/download/item/") { ex ->
            try {
                ex.responseHeaders.add("ETag", "\"v1\"")
                val from = ex.requestHeaders.getFirst("Range")?.let { Regex("""bytes=(\d+)-""").find(it)?.groupValues?.get(1)?.toInt() } ?: 0
                ex.responseHeaders.add("Content-Range", "bytes $from-${content.size - 1}/${content.size}")
                ex.sendResponseHeaders(206, (content.size - from).toLong())
                ex.responseBody.use { out ->
                    var pos = from
                    while (pos < content.size) {
                        val k = minOf(16_384, content.size - pos); out.write(content, pos, k); pos += k
                        bytesPerSecond?.let { Thread.sleep(k * 1000L / it) }
                    }
                }
            } catch (_: java.io.IOException) {}
        }
        executor = java.util.concurrent.Executors.newCachedThreadPool() // like a real server: requests answered concurrently
        start()
    }
    @AfterTest fun stop() { server.stop(0); (server.executor as java.util.concurrent.ExecutorService).shutdownNow() }

    private val root = createTempDirectory("hub").toFile()
    private fun hub() = StreamingHub(root, { null }, { null },
        archive = ArchiveStreamProvider("http://127.0.0.1:${server.address.port}".toHttpUrl(), { listOf(InetAddress.getLoopbackAddress()) }, testLocal = true))

    private fun until(ms: Long = 20_000, what: String, f: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!f()) { if (System.currentTimeMillis() > end) fail("timed out: $what"); Thread.sleep(20) }
    }

    @Test fun an_archive_item_streams_completes_with_its_label_and_offers_its_bytes() {
        val h = hub()
        val q = h.archive("item", "01 Song.flac", content.size.toLong(), md5, "Song", "Artist", "Album")
        assertEquals("Internet Archive", h.sourceName(q))
        assertEquals("Streaming · Internet Archive", h.label(q, PlayState.IDLE), "before opening")
        (q.stream as StreamItem).prefetch()
        until(what = "complete") { h.status(q)?.state == SourceState.COMPLETE }
        assertEquals("Complete · integrity checked (matches the Archive's listed MD5)", h.label(q, PlayState.PLAYING))
        val (src, len) = h.cachedPrefix(q) ?: fail("no prefix")
        assertEquals(content.size.toLong(), len)
        val got = ByteArray(len.toInt()); var pos = 0
        while (pos < got.size) { val n = src.read(pos.toLong(), got, pos, got.size - pos); assertTrue(n > 0); pos += n }
        assertContentEquals(content, got)
        assertNull(h.soulseekSource(q), "only Soulseek items are saved through a download")
        assertTrue(h.usedBytes() >= content.size)
        q.stream!!.release()
        h.clearCache()
        assertTrue(h.usedBytes() < content.size, "cleared: ${h.usedBytes()}")
        h.close()
    }

    @Test fun a_partial_stream_offers_only_its_contiguous_prefix() {
        bytesPerSecond = 200_000
        val h = hub()
        val q = h.archive("item", "01 Song.flac", content.size.toLong(), md5, "Song")
        (q.stream as StreamItem).prefetch()
        until(what = "some bytes") { (h.cachedPrefix(q)?.second ?: 0) >= 200_000 }
        val (src, len) = h.cachedPrefix(q)!!
        assertTrue(len < content.size, "partial: $len")
        val got = ByteArray(len.toInt()); var pos = 0
        while (pos < got.size) { val n = src.read(pos.toLong(), got, pos, got.size - pos); assertTrue(n > 0); pos += n }
        assertContentEquals(content.copyOf(len.toInt()), got)
        q.stream!!.release(); h.close()
    }
}
