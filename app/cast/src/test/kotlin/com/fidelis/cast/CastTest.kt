package com.fidelis.cast

import com.fidelis.codec.flac.ByteArraySource
import com.fidelis.codec.flac.FlacWriter
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A UPnP renderer double: description, AVTransport/ConnectionManager SOAP, a "player" that fetches the media. */
class FakeRenderer(private val sinks: String, private val trackMs: Long = 3000) : AutoCloseable {
    val http: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base get() = "http://127.0.0.1:${http.address.port}"
    val actions = CopyOnWriteArrayList<String>()
    @Volatile var uri: String? = null
    @Volatile var state = "NO_MEDIA_PRESENT"
    @Volatile var downFor = 0           // answer this many SOAP calls with a dropped connection
    @Volatile var received: ByteArray? = null
    @Volatile var startedAt = 0L
    @Volatile var seekMs = 0L
    @Volatile var volume = 42
    val uris = java.util.concurrent.CopyOnWriteArrayList<String>()
    val receivedAll = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
    private fun pos(): Long { val p = seekMs + if (state == "PLAYING") System.currentTimeMillis() - startedAt else 0; if (state == "PLAYING" && p >= trackMs) state = "STOPPED"; return minOf(p, trackMs) }

    init {
        http.createContext("/desc.xml") { ex ->
            val b = """<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
              <friendlyName>Test Streamer</friendlyName><manufacturer>Fake</manufacturer><modelName>R1</modelName><serviceList>
              <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/avt</controlURL></service>
              <service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType><controlURL>/cm</controlURL></service>
              <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/rc</controlURL></service>
              </serviceList></device></root>""".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.write(b); ex.close()
        }
        for (path in listOf("/avt", "/cm", "/rc")) http.createContext(path) { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val action = ex.requestHeaders.getFirst("SOAPACTION").substringAfter('#').trim('"')
            actions += action
            if (downFor > 0) { downFor--; ex.close(); return@createContext }
            fun arg(n: String) = Regex("<$n>(.*?)</$n>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)?.replace("&amp;", "&")?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&quot;", "\"")
            val out = when (action) {
                "GetProtocolInfo" -> "<Source></Source><Sink>$sinks</Sink>"
                "SetAVTransportURI" -> { uri = arg("CurrentURI"); uris += uri; seekMs = 0; state = "STOPPED"; "" }
                "Play" -> { state = "PLAYING"; startedAt = System.currentTimeMillis(); Thread { fetch() }.start(); "" }
                "SetVolume" -> { volume = arg("DesiredVolume")!!.toInt(); "" }
                "Pause" -> { state = "PAUSED_PLAYBACK"; "" }
                "Stop" -> { state = "STOPPED"; "" }
                "Seek" -> { seekMs = CastSession.parseHms(arg("Target")); "" }
                "GetPositionInfo" -> "<Track>1</Track><TrackDuration>${CastSession.hms(trackMs)}</TrackDuration><RelTime>${CastSession.hms(pos())}</RelTime>"
                "GetTransportInfo" -> "<CurrentTransportState>$state</CurrentTransportState>"
                "GetVolume" -> "<CurrentVolume>$volume</CurrentVolume>"
                else -> ""
            }
            val b = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:${action}Response xmlns:u="x">$out</u:${action}Response></s:Body></s:Envelope>""".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.write(b); ex.close()
        }
        http.start()
    }

    /** Fetches the media like a streamer: a small first range, then the rest. */
    private fun fetch() {
        val u = uri ?: return
        fun get(range: String?): ByteArray {
            val c = URI(u).toURL().openConnection() as HttpURLConnection
            range?.let { c.setRequestProperty("Range", it) }
            return c.inputStream.use { it.readBytes() }.also { c.disconnect() }
        }
        val head = get("bytes=0-999"); val rest = get("bytes=1000-")
        received = head + rest
        receivedAll += head + rest
    }

    /** "Reboots": forgets the media. */
    fun reboot() { uri = null; state = "NO_MEDIA_PRESENT" }

    override fun close() = http.stop(0)
}

class CastTest {
    private val closers = ArrayList<AutoCloseable>()
    @AfterTest fun done() { closers.reversed().forEach { runCatching { it.close() } } }

    private val flac: ByteArray by lazy {
        val pcm = IntArray(44100 * 3 * 2) { (9000 * sin(2 * PI * 330 * (it / 2) / 44100.0)).toInt() + it % 5 }
        ByteArrayOutputStream().also { FlacWriter.write(it, pcm, 44100, 2, 16) }.toByteArray()
    }
    private fun item() = CastItem("Song", "Artist", "Album") { ByteArraySource(flac) }
    private fun <T : AutoCloseable> T.closing() = also { closers += it }

    private fun waitFor(ms: Long, c: () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < end) { if (c()) return true; Thread.sleep(20) }; return c() }

    @Test fun ssdpFindsTheRendererAndItsServices() {
        val r = FakeRenderer("http-get:*:audio/flac:*").closing()
        val responder = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).closing()
        Thread {
            val buf = ByteArray(2048)
            runCatching { while (true) {
                val p = DatagramPacket(buf, buf.size); responder.receive(p)
                if (!String(p.data, 0, p.length).startsWith("M-SEARCH")) continue
                val reply = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: ${r.base}/desc.xml\r\nST: ${Ssdp.RENDERER}\r\nUSN: uuid:test::${Ssdp.RENDERER}\r\n\r\n".toByteArray()
                responder.send(DatagramPacket(reply, reply.size, p.socketAddress))
            } }
        }.apply { isDaemon = true; start() }
        val found = Ssdp.search(800, InetSocketAddress("127.0.0.1", responder.localPort))
        val d = found.single()
        assertEquals("Test Streamer", d.name)
        assertTrue(d.avTransport.endsWith("/avt")); assertTrue(d.connectionManager!!.endsWith("/cm"))
    }

    @Test fun originalFlacIsDeliveredByteForByte() {
        val r = FakeRenderer("http-get:*:audio/mpeg:*,http-get:*:audio/flac:*").closing()
        val server = MediaServer(InetAddress.getByName("127.0.0.1")).closing()
        val s = CastSession(Ssdp.describe("${r.base}/desc.xml"), server, "127.0.0.1", pollMs = 100).closing()
        val f = s.cast(item())
        assertEquals(CastFormat.Original("audio/flac"), f)
        assertTrue(waitFor(5000) { r.received != null })
        assertContentEquals(flac, r.received)
        assertTrue(waitFor(3000) { s.state?.status == "Cast · Original FLAC delivered" }, "${s.state}")
        assertTrue(s.state!!.positionMs >= 0); assertEquals(42, s.currentVolume())
        assertTrue(r.actions.containsAll(listOf("GetProtocolInfo", "SetAVTransportURI", "Play")))
    }

    @Test fun wavFallbackIsBitExactAndRefusalIsExplicit() {
        assertTrue(CastNegotiator.choose("http-get:*:audio/mpeg:*", 44100, 16, 2) is CastFormat.Refused)
        assertTrue(CastNegotiator.choose("http-get:*:audio/L16;rate=44100;channels=2:*", 44100, 24, 2) is CastFormat.Refused, "no bit-depth reduction")
        assertEquals(CastFormat.L16("audio/L16;rate=44100;channels=2"), CastNegotiator.choose("http-get:*:audio/L16;rate=44100;channels=2:*", 44100, 16, 2))
        val r = FakeRenderer("http-get:*:audio/wav:*").closing()
        val server = MediaServer(InetAddress.getByName("127.0.0.1")).closing()
        val s = CastSession(Ssdp.describe("${r.base}/desc.xml"), server, "127.0.0.1", pollMs = 100).closing()
        assertEquals(CastFormat.Wav("audio/wav"), s.cast(item()))
        assertTrue(waitFor(5000) { r.received != null })
        val wav = r.received!!
        assertEquals("RIFF", String(wav, 0, 4)); assertEquals("WAVE", String(wav, 8, 4))
        // The PCM in the WAV equals the FLAC's decoded samples.
        val pcm = IntArray((wav.size - 44) / 2) { (wav[44 + 2 * it].toInt() and 0xFF) or (wav[45 + 2 * it].toInt() shl 8) }
        val expect = IntArray(44100 * 3 * 2) { (9000 * sin(2 * PI * 330 * (it / 2) / 44100.0)).toInt() + it % 5 }
        assertContentEquals(expect, pcm)
        assertTrue(waitFor(3000) { s.state?.status == "Cast · LPCM delivered (bit-exact decode)" })
    }

    @Test fun pcmMediaSeeksToAnyByte() {
        val m = PcmMedia({ ByteArraySource(flac) }, wav = true)
        val all = ByteArray(m.length.toInt()); var p = 0
        while (p < all.size) { val n = m.read(p.toLong(), all, p, minOf(5000, all.size - p)); if (n <= 0) break; p += n }
        for (at in listOf(44L, 45L, 1001L, 200_001L, m.length - 10)) {
            val b = ByteArray(9); val n = m.read(at, b, 0, 9)
            assertContentEquals(all.copyOfRange(at.toInt(), at.toInt() + n), b.copyOf(n), "at $at")
        }
    }

    @Test fun resumesAfterAnOutageAndARendererReboot() {
        val r = FakeRenderer("http-get:*:audio/flac:*").closing()
        val server = MediaServer(InetAddress.getByName("127.0.0.1")).closing()
        val s = CastSession(Ssdp.describe("${r.base}/desc.xml"), server, "127.0.0.1", pollMs = 100).closing()
        s.cast(item())
        assertTrue(waitFor(4000) { (s.state?.positionMs ?: 0) > 1500 })
        r.downFor = 4
        assertTrue(waitFor(3000) { s.state?.connected == false }, "outage noticed")
        assertTrue(waitFor(3000) { s.state?.connected == true }, "back after the outage")
        val before = r.actions.count { it == "SetAVTransportURI" }
        r.reboot()
        assertTrue(waitFor(3000) { r.actions.count { it == "SetAVTransportURI" } > before }, "media set again after the reboot")
        assertTrue(waitFor(3000) { r.actions.contains("Seek") && r.state == "PLAYING" }, "resumed at the last position: ${r.actions}")
        assertTrue(r.seekMs >= 1500, "seek target ${r.seekMs} ms")
    }

    @Test fun aQueueAdvancesWhenTheRendererFinishesATrack() {
        val second = run {
            val pcm = IntArray(44100 * 2 * 2) { (5000 * sin(2 * PI * 550 * (it / 2) / 44100.0)).toInt() }
            ByteArrayOutputStream().also { FlacWriter.write(it, pcm, 44100, 2, 16) }.toByteArray()
        }
        val r = FakeRenderer("http-get:*:audio/flac:*", trackMs = 2500).closing()
        val server = MediaServer(InetAddress.getByName("127.0.0.1")).closing()
        val s = CastSession(Ssdp.describe("${r.base}/desc.xml"), server, "127.0.0.1", pollMs = 100).closing()
        s.cast(listOf(item(), CastItem("Two", "Artist", "Album") { ByteArraySource(second) }), 0)
        assertTrue(waitFor(12_000) { r.uris.size >= 2 && r.receivedAll.size >= 2 }, "second track set after the first ended: ${r.uris}")
        assertContentEquals(second, r.receivedAll[1])
        assertTrue(waitFor(2000) { s.state?.index == 1 && s.state?.title == "Two" })
        s.setVolume(17); assertEquals(17, r.volume); assertEquals(17, s.state?.volume)
    }

    @Test fun byebyeMarksTheRendererGone() {
        val sock = DatagramSocket(0, InetAddress.getByName("127.0.0.1")); val port = sock.localPort; sock.close()
        var gone = false
        Ssdp.monitor("uuid:abc::urn:x", port = port, group = null, bind = InetAddress.getByName("127.0.0.1")) { gone = true }.use {
            Thread.sleep(200)
            DatagramSocket().use { d ->
                val other = "NOTIFY * HTTP/1.1\r\nNTS: ssdp:byebye\r\nUSN: uuid:other::urn:x\r\n\r\n".toByteArray()
                d.send(DatagramPacket(other, other.size, InetSocketAddress("127.0.0.1", port)))
                Thread.sleep(200); assertTrue(!gone, "another device leaving does not count")
                val msg = "NOTIFY * HTTP/1.1\r\nNTS: ssdp:byebye\r\nUSN: uuid:abc::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n".toByteArray()
                d.send(DatagramPacket(msg, msg.size, InetSocketAddress("127.0.0.1", port)))
            }
            assertTrue(waitFor(2000) { gone })
        }
    }
}
