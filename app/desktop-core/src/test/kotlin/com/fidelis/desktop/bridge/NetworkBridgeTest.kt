package com.fidelis.desktop.bridge

import com.fidelis.codec.flac.FlacWriter
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.netsource.SecretVault
import com.fidelis.netsource.SourceManager
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkBridgeTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    @AfterTest fun stop() = server.stop(0)

    @Test fun add_browse_play_and_remove_a_webdav_source_without_exposing_the_password() {
        val flac = ByteArrayOutputStream().also { FlacWriter.write(it, IntArray(4410 * 2) { it % 50 }, 44100, 2, 16) }.toByteArray()
        server.createContext("/") { ex ->
            if (ex.requestMethod == "PROPFIND") {
                val xml = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">
                  <d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                  <d:response><d:href>/dav/Album/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                  <d:response><d:href>/dav/01%20Song.flac</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${flac.size}</d:getcontentlength></d:prop></d:propstat></d:response>
                  <d:response><d:href>/dav/notes.txt</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>5</d:getcontentlength></d:prop></d:propstat></d:response>
                </d:multistatus>""".toByteArray()
                ex.sendResponseHeaders(207, xml.size.toLong()); ex.responseBody.use { it.write(xml) }
            } else { ex.sendResponseHeaders(200, flac.size.toLong()); ex.responseBody.use { it.write(flac) } }
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}/dav"
        var saved: String? = null
        val secrets = HashMap<String, String>()
        val m = SourceManager({ saved }, { saved = it }, object : SecretVault {
            override fun get(id: String) = secrets[id]; override fun put(id: String, value: String?) { if (value == null) secrets.remove(id) else secrets[id] = value }
        }, null)
        var played: Pair<List<DesktopTrack>, Int>? = null
        val b = NetworkBridge(m) { t, i -> played = t to i }

        assertTrue(b.check("webdav", base, "me", "secret", null, null, null).ok)
        assertFalse(b.check("webdav", "http://127.0.0.1:1/dav", null, null, null, null, null).ok)
        val src = b.add("webdav", "NAS", base, "me", "secret", null, null, null)
        assertEquals(listOf("NAS"), b.list().map { it.name })
        assertFalse(JsonOut.encode(b.list()).toString().contains("secret"), "the password never leaves the core")

        val top = b.browse(src.id, "")
        assertEquals(listOf(Triple("Album", true, false), Triple("01 Song.flac", false, true), Triple("notes.txt", false, false)), top.map { Triple(it.name, it.dir, it.playable) })
        b.play(src.id, "", top[1].path)
        assertEquals(listOf("01 Song.flac") to 0, played!!.first.map { it.title } to played!!.second)

        b.remove(src.id)
        assertTrue(b.list().isEmpty()); assertTrue(secrets.isEmpty())
    }
}
