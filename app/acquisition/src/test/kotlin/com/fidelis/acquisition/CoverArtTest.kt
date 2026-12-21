package com.fidelis.acquisition

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A stand-in for MusicBrainz + the Cover Art Archive (which redirects images to archive.org). */
class FakeCoverServer(val image: ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9, 9, 0xFF.toByte(), 0xD9.toByte())) : AutoCloseable {
    val searches = AtomicInteger()
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/ws/2/release-group/") { ex ->
            searches.incrementAndGet()
            val q = java.net.URLDecoder.decode(ex.requestURI.rawQuery, Charsets.UTF_8)
            val body = if ("Night Signal" in q) """{"release-groups":[{"id":"rg-1","score":100,"title":"Night Signal","artist-credit":[{"name":"Aurora Lanes"}]}]}""" else """{"release-groups":[]}"""
            val b = body.toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        createContext("/caa/") { ex ->
            if (ex.requestURI.path.contains("rg-1")) { ex.responseHeaders.add("Location", "/img/front.jpg"); ex.sendResponseHeaders(307, -1) }
            else ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        createContext("/img/") { ex -> ex.sendResponseHeaders(200, image.size.toLong()); ex.responseBody.use { it.write(image) } }
        start()
    }
    val base get() = "http://127.0.0.1:${http.address.port}"
    fun coverArt() = CoverArt(mbBase = "$base/ws/2", caaBase = "$base/caa", minIntervalMs = 0)
    override fun close() = http.stop(0)
}

class CoverArtTest {
    private val srv = FakeCoverServer()
    private val dir = createTempDirectory("covers").toFile()
    @AfterTest fun cleanup() { srv.close(); dir.deleteRecursively() }

    @Test fun findsAlbumCoverByNameAndFollowsTheRedirect() {
        val art = srv.coverArt()
        assertEquals("rg-1", art.releaseGroup("Aurora Lanes", "Night Signal"))
        assertContentEquals(srv.image, art.frontFor(null, "Aurora Lanes", "Night Signal"))
        assertNull(art.frontFor(null, "Nobody", "Nothing"))
        assertNull(art.frontFor("unknown-release", null, null))
    }

    @Test fun lookupIsCachedInMemoryAndOnDisk() {
        val file = File(dir, "art.tsv")
        val a = AlbumArtLookup(srv.coverArt(), file)
        val url = a.thumbnailUrl("Aurora Lanes", "Night Signal")
        assertEquals("${srv.base}/caa/release-group/rg-1/front-250", url)
        assertNull(a.thumbnailUrl("Nobody", "Nothing"))
        a.thumbnailUrl("Aurora Lanes", "Night Signal"); a.thumbnailUrl("Nobody", "Nothing")
        assertEquals(2, srv.searches.get())
        // A new lookup (next app start) reads the disk cache: no new requests.
        val b = AlbumArtLookup(srv.coverArt(), file)
        assertEquals(url, b.cached("aurora lanes", "night signal"))
        assertEquals("", b.cached("Nobody", "Nothing"))
        assertEquals(url, b.thumbnailUrl("Aurora Lanes", "Night Signal"))
        assertEquals(2, srv.searches.get())
    }
}
