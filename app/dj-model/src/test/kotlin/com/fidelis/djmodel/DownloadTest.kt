package com.fidelis.djmodel

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Gate 9: the pinned download (C12) against a local server. */
class DownloadTest {
    private val gguf = File(javaClass.getResource("/tiny-llama.gguf")!!.toURI()).readBytes()
    private val sha = MessageDigest.getInstance("SHA-256").digest(gguf).joinToString("") { "%02x".format(it) }
    @Volatile private var body = gguf
    @Volatile private var cutAt: Int? = null
    private var requests = 0
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/m") { ex ->
            requests++
            val from = ex.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
            val b = body
            if (from > 0) { ex.responseHeaders.add("Content-Range", "bytes $from-${b.size - 1}/${b.size}"); ex.sendResponseHeaders(206, (b.size - from).toLong()) }
            else ex.sendResponseHeaders(200, b.size.toLong())
            try { ex.responseBody.use { o -> val end = cutAt?.takeIf { requests == 1 } ?: b.size; o.write(b, from, maxOf(0, minOf(end, b.size) - from)); if (end < b.size) ex.close() } } catch (_: IOException) {}
        }
        start()
    }
    @AfterTest fun stop() = server.stop(0)

    private val dir = createTempDirectory("models").toFile()
    private val url = "http://127.0.0.1:${server.address.port}/m"
    private fun entry(size: Long = gguf.size.toLong(), hash: String = sha, family: String = "llama") =
        ModelEntry("tiny", "Tiny", "SMALL", family, "test/tiny", "F32", 1, "MIT", null, false, false, false, true, 2, 64, size, "a".repeat(40), "tiny.gguf", size, hash)
    private fun store(space: Long = Long.MAX_VALUE) = ModelStore(dir, { _, from -> (URL(url).openConnection() as HttpURLConnection).apply { if (from > 0) setRequestProperty("Range", "bytes=$from-") } }, { space })

    @Test fun an_interrupted_download_resumes_and_is_verified() {
        cutAt = gguf.size / 2
        val s = store()
        assertFailsWith<IOException> { s.download(entry(), "rt") }
        assertEquals(ModelStore.State.PARTIAL, s.state(entry(), "rt"))
        s.download(entry(), "rt")
        assertEquals(ModelStore.State.INSTALLED, s.state(entry(), "rt"))
        assertTrue(s.path(entry()).readBytes().contentEquals(gguf))
        assertEquals(2, requests, "the second request resumed (Range)")
    }

    @Test fun a_wrong_hash_size_or_header_is_rejected_and_nothing_is_installed() {
        val s = store()
        assertFailsWith<IOException> { s.download(entry(hash = "0".repeat(64)), "rt") }
        assertEquals(ModelStore.State.NOT_INSTALLED, s.state(entry(), "rt"))
        assertFailsWith<IOException> { s.download(entry(size = gguf.size - 10L), "rt") } // the server sends more than pinned
        s.remove(entry())
        val notGguf = ByteArray(gguf.size) { 7 }; body = notGguf
        val h = MessageDigest.getInstance("SHA-256").digest(notGguf).joinToString("") { "%02x".format(it) }
        val e = assertFailsWith<IOException> { s.download(entry(hash = h), "rt") }
        assertTrue(e.message!!.contains("GGUF"), e.message)
        body = gguf; s.remove(entry())
        assertFailsWith<IOException> { s.download(entry(family = "qwen3"), "rt") } // unexpected architecture
        assertEquals(ModelStore.State.NOT_INSTALLED, s.state(entry(), "rt"))
    }

    @Test fun disk_space_is_checked_before_every_start_and_resume() {
        cutAt = gguf.size / 2
        assertFailsWith<IOException> { store().download(entry(), "rt") }
        assertFailsWith<ModelStore.NotEnoughSpace> { store(space = 1000).download(entry(), "rt") }
    }

    @Test fun a_working_model_is_never_replaced_by_a_failed_download() {
        val s = store(); s.download(entry(), "rt")
        val before = s.path(entry()).readBytes()
        body = ByteArray(gguf.size) { 1 }
        assertFailsWith<IOException> { s.download(entry(), "rt2") }
        assertTrue(s.path(entry()).readBytes().contentEquals(before))
        assertEquals(ModelStore.State.NEEDS_UPDATE, s.state(entry(), "rt2"), "a runtime change asks for a new download; the old file is never loaded")
    }

    @Test fun orphans_and_removal_leave_nothing_behind() {
        File(dir, "old.gguf.part").writeBytes(ByteArray(10))
        val s = store(); s.cleanOrphans()
        assertTrue(!File(dir, "old.gguf.part").exists())
        s.download(entry(), "rt"); File(dir, "tiny.cache").mkdirs()
        s.remove(entry())
        assertEquals(emptyList(), dir.listFiles()!!.map { it.name })
        s.rememberFailure(entry(), "rt"); assertTrue(s.failedBefore(entry(), "rt")); s.removeAll(); assertTrue(!s.failedBefore(entry(), "rt"))
    }

    @Test fun the_gguf_header_is_read() {
        val h = GgufHeader.read(File(javaClass.getResource("/tiny-llama.gguf")!!.toURI()))
        assertEquals("llama", h.architecture); assertEquals(2L, h.layers); assertEquals(64L, h.kvDim)
    }

    @Test fun the_catalogue_offers_only_pinned_models_and_the_memory_formula() {
        val c = Catalog.load()
        assertTrue(c.models.all { it.pinned }, "every entry pinned by the pin workflow (revision, file, size, SHA-256)")
        val nc = c.byId("qwen2.5-3b")!!
        assertTrue(nc.nonCommercial && !nc.offerable, "the non-commercial model waits for its licence text to be read")
        assertEquals(listOf("qwen3-0.6b", "qwen2.5-0.5b"), c.offered(4.0, windows = false).map { it.id }, "a 4 GB phone: the Small tier")
        assertEquals("qwen3-0.6b", c.default(4.0, false)?.id)
        assertEquals("qwen3-1.7b", c.default(8.0, false)?.id)
        assertEquals("qwen3-1.7b", c.default(16.0, true)?.id, "Windows: Medium by default; Large is opt-in")
        assertTrue(c.offered(16.0, true).any { it.id == "qwen3-4b" && it.optIn })
        // Qwen3 1.7B: ~1.1 GB weights + KV (2 × 28 × 2048 × 1024 × 2) + runtime + 512 MB on Android.
        val need = Admission.required(1_100_000_000, 28, 1024, windows = false)
        assertEquals(1_100_000_000L + 234_881_024L + (200L shl 20) + (512L shl 20), need)
        assertTrue(!Admission.fits(need - 1, 1_100_000_000, 28, 1024, false))
    }
}
