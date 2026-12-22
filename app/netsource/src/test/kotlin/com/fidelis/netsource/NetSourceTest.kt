package com.fidelis.netsource

import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.codec.flac.FlacWriter
import com.fidelis.codec.flac.Md5Status
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetSourceTest {
    private val servers = ArrayList<HttpServer>()
    @AfterTest fun stop() { servers.forEach { it.stop(0) } }

    private val flac: ByteArray by lazy {
        val n = 44100 * 3
        val pcm = IntArray(n * 2) { (12000 * sin(2 * PI * 440 * (it / 2) / 44100.0) + (it % 7) * 3).toInt() }
        ByteArrayOutputStream().also { FlacWriter.write(it, pcm, 44100, 2, 16) }.toByteArray()
    }

    private fun serve(handler: (HttpExchange) -> Unit): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> try { handler(ex) } catch (_: Exception) { } finally { ex.close() } }
        s.start(); servers += s
        return "http://127.0.0.1:${s.address.port}"
    }

    /** Serves [data] with Range support; [fault] may break a response. */
    private fun sendRange(ex: HttpExchange, data: ByteArray, fault: (Int) -> String? = { null }, n: Int = 0) {
        val range = ex.requestHeaders.getFirst("Range")
        val (from, to) = range?.removePrefix("bytes=")?.split('-')?.let { it[0].toLong() to (it[1].toLongOrNull() ?: (data.size - 1L)).coerceAtMost(data.size - 1L) } ?: (0L to data.size - 1L)
        val body = data.copyOfRange(from.toInt(), to.toInt() + 1)
        if (range != null) ex.responseHeaders.add("Content-Range", "bytes $from-$to/${data.size}")
        when (fault(n)) {
            "drop" -> { ex.sendResponseHeaders(if (range != null) 206 else 200, body.size.toLong()); ex.responseBody.write(body, 0, body.size / 3); ex.responseBody.flush(); throw RuntimeException("dropped") }
            "slow" -> { Thread.sleep(60); ex.sendResponseHeaders(if (range != null) 206 else 200, body.size.toLong()); ex.responseBody.write(body) }
            else -> { ex.sendResponseHeaders(if (range != null) 206 else 200, body.size.toLong()); ex.responseBody.write(body) }
        }
    }

    private fun decodesExactly(src: com.fidelis.codec.flac.ByteSource) {
        FlacDecoder(src).use { d -> while (d.decodeFrame() != null) { }; assertEquals(Md5Status.VERIFIED, d.md5Status) }
    }

    @Test fun rangeReadsSurviveDropsSlownessAndUseTheCache() {
        val requests = AtomicInteger()
        val base = serve { ex ->
            val n = requests.incrementAndGet()
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (auth != "Basic " + Base64.getEncoder().encodeToString("me:pw".toByteArray())) { ex.sendResponseHeaders(401, -1); return@serve }
            sendRange(ex, flac, { k -> when { k % 4 == 0 -> "drop"; k % 5 == 0 -> "slow"; else -> null } }, n)
        }
        val cacheDir = Files.createTempDirectory("ns-cache").toFile()
        val cache = BlockCache(cacheDir, blockSize = 16 * 1024)
        val http = HttpTransport({ Credentials("me", "pw") })
        val url = "$base/music/a.flac"
        val src = RemoteByteSource("t|$url", flac.size.toLong(), cache, backoffMs = 5) { f, l -> http.range(url, f, l).first }
        decodesExactly(src)
        assertTrue(src.retried > 0, "drops were retried (resumed at the block)")
        // Second play: everything from the cache, no network.
        val again = RemoteByteSource("t|$url", flac.size.toLong(), cache, backoffMs = 5) { _, _ -> error("network used") }
        decodesExactly(again)
        assertEquals(0, again.networkReads)
        // A damaged cache block is detected and fetched again.
        val victim = cacheDir.listFiles()!!.first { !it.name.endsWith(".sha256") }
        victim.writeBytes(victim.readBytes().also { it[10] = (it[10].toInt() xor 1).toByte() })
        val healed = RemoteByteSource("t|$url", flac.size.toLong(), cache, backoffMs = 5) { f, l -> http.range(url, f, l).first }
        decodesExactly(healed)
        assertEquals(1, cache.corruptDiscarded); assertEquals(1, healed.networkReads)
    }

    @Test fun expiredCredentialsReloginOnceAndTruncationGivesUp() {
        var password = "old"
        val base = serve { ex ->
            if (ex.requestHeaders.getFirst("Authorization") != "Basic " + Base64.getEncoder().encodeToString("me:new".toByteArray())) { ex.sendResponseHeaders(401, -1); return@serve }
            sendRange(ex, flac)
        }
        val http = HttpTransport({ Credentials("me", password) })
        val url = "$base/a.flac"
        var relogins = 0
        val src = RemoteByteSource("x", flac.size.toLong(), null, backoffMs = 1, reauth = { relogins++; password = "new" }) { f, l -> http.range(url, f, l).first }
        decodesExactly(src)
        assertEquals(1, relogins)
        // A server that always cuts the body short: bounded retries, then a clear error.
        val bad = serve { ex -> sendRange(ex, flac, { "drop" }) }
        val t = HttpTransport()
        val s2 = RemoteByteSource("y", flac.size.toLong(), null, retries = 2, backoffMs = 1) { f, l -> t.range("$bad/a.flac", f, l).first }
        val e = assertFailsWith<java.io.IOException> { s2.read(0, ByteArray(100), 0, 100) }
        assertTrue("giving up" in e.message!!)
    }

    @Test fun webDavListsWithPropfindAndPlaysOverRange() {
        val methods = CopyOnWriteArrayList<String>()
        val base = serve { ex ->
            methods += "${ex.requestMethod} ${ex.requestURI.path} depth=${ex.requestHeaders.getFirst("Depth")}"
            if (ex.requestMethod == "PROPFIND") {
                val xml = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">
                  <d:response><d:href>/dav/Music/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                  <d:response><d:href>/dav/Music/Some%20Album/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                  <d:response><d:href>/dav/Music/01%20Song.flac</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${flac.size}</d:getcontentlength>
                    <d:getlastmodified>Tue, 01 Dec 2026 10:00:00 GMT</d:getlastmodified></d:prop></d:propstat></d:response>
                </d:multistatus>""".toByteArray()
                ex.sendResponseHeaders(207, xml.size.toLong()); ex.responseBody.write(xml)
            } else sendRange(ex, flac)
        }
        val lib = WebDavLibrary("NAS", "$base/dav/Music", null)
        val items = lib.list("")
        assertEquals(listOf("Some Album" to true, "01 Song.flac" to false), items.map { it.name to it.dir })
        assertEquals(flac.size.toLong(), items[1].size)
        assertTrue(methods.any { it.startsWith("PROPFIND /dav/Music") && it.endsWith("depth=1") })
        decodesExactly(lib.open(items[1]))
    }

    @Test fun subsonicUsesTokenAuthAndOnlyTheDownloadEndpoint() {
        val calls = CopyOnWriteArrayList<String>()
        val base = serve { ex ->
            val path = ex.requestURI.path; val q = ex.requestURI.rawQuery.orEmpty()
            calls += "$path?$q"
            fun json(body: String) { val b = """{"subsonic-response":{"status":"ok","version":"1.16.1",$body}}""".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.write(b) }
            when (path) {
                "/rest/ping.view" -> json(""""x":1""")
                "/rest/getArtists.view" -> json(""""artists":{"index":[{"name":"A","artist":[{"id":"ar1","name":"Artist"}]}]}""")
                "/rest/getArtist.view" -> json(""""artist":{"id":"ar1","album":[{"id":"al1","name":"Album","artist":"Artist"}]}""")
                "/rest/getAlbum.view" -> json(""""album":{"id":"al1","song":[{"id":"s1","title":"Song","size":${flac.size},"artist":"Artist","album":"Album"}]}""")
                "/rest/download.view" -> sendRange(ex, flac)
                else -> { ex.sendResponseHeaders(404, -1) }
            }
        }
        val lib = SubsonicLibrary("Navidrome", base, Credentials("me", "secret"))
        lib.ping()
        val artist = lib.list("").single(); val album = lib.list(artist.path).single(); val song = lib.list(album.path).single()
        assertEquals("Song", song.name)
        decodesExactly(lib.open(song))
        assertTrue(calls.none { "stream.view" in it }, "never the transcoding endpoint")
        assertTrue(calls.all { "&t=" in it && "&s=" in it }, "token auth on every call")
        assertTrue(calls.none { "secret" in it || "p=" in it.substringAfter('?').split('&').joinToString("&") { p -> if (p.startsWith("p=")) "p=" else "" } }, "the password never travels")
    }

    @Test fun pinnedCertificateIsRequired() {
        val ks = io.ktor.network.tls.certificates.buildKeyStore {
            certificate("test") { password = "pw"; domains = listOf("127.0.0.1", "localhost") }
        }
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance("SunX509").apply { init(ks, "pw".toCharArray()) }
        val ssl = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        val s = com.sun.net.httpserver.HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.httpsConfigurator = com.sun.net.httpserver.HttpsConfigurator(ssl)
        s.createContext("/") { ex -> try { sendRange(ex, flac) } finally { ex.close() } }
        s.start(); servers += s
        val url = "https://127.0.0.1:${s.address.port}/a.flac"
        val fp = sha256Fingerprint((ks.getCertificate("test") as java.security.cert.X509Certificate).encoded)
        val (b, total) = HttpTransport(pin = CertificatePin(fp)).range(url, 0, 4)
        assertEquals("fLaC", String(b)); assertEquals(flac.size.toLong(), total)
        assertFailsWith<java.io.IOException> { HttpTransport(pin = CertificatePin("00:" + fp.substring(3))).range(url, 0, 4) }
        assertFalse(fp.isEmpty())
    }

    @Test fun sourceConfigNeverHoldsThePassword() {
        val c = SourceConfig("id1", "webdav", "NAS", "https://nas/dav", user = "me")
        assertFalse("password" in kotlinx.serialization.json.Json.encodeToString(SourceConfig.serializer(), c))
        assertEquals("Credentials(me, ****)", Credentials("me", "secret").toString())
        assertTrue(File(".").exists())
    }
}

class SourceManagerTest {
    @Test fun addOpenRemoveKeepsPasswordsInTheVault() {
        var saved: String? = null
        val secrets = HashMap<String, String>()
        val vault = object : SecretVault { override fun get(id: String) = secrets[id]; override fun put(id: String, value: String?) { if (value == null) secrets.remove(id) else secrets[id] = value } }
        val m = SourceManager({ saved }, { saved = it }, vault, null)
        val c = m.add("webdav", "NAS", "http://127.0.0.1:1/dav", "me", "pw")
        assertEquals(listOf("NAS"), m.sources().map { it.name })
        assertFalse(saved!!.contains("pw")); assertEquals("pw", secrets["netsource:${c.id}"])
        assertTrue(m.test("webdav", "http://127.0.0.1:1/dav", null, null, null, null, null).isFailure, "an unreachable server fails the test")
        m.remove(c.id)
        assertTrue(m.sources().isEmpty()); assertTrue(secrets.isEmpty())
    }
}
