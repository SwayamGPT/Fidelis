package com.fidelis.hub.client

import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.codec.flac.FlacWriter
import com.fidelis.codec.flac.Md5Status
import com.fidelis.hub.Hub
import com.fidelis.hub.HubConfig
import com.fidelis.hub.HubTls
import com.fidelis.hub.api.PairingLink
import com.fidelis.hub.api.Scopes
import com.fidelis.hub.hubModule
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The phone side against a real hub: Netty, TLS with the hub's self-signed certificate, real pairing. */
class HubClientTest {
    private val base = createTempDirectory("fidelis-hubclient").toFile()
    private val music = File(base, "music").apply { mkdirs() }
    private val config = HubConfig(dataDir = File(base, "data"), musicDir = music)
    private val hub = Hub.open(config)
    private val tls = HubTls.loadOrCreate(config.dataDir).also { hub.certificateSha256 = it.certificateSha256 }
    private val server = embeddedServer(Netty, applicationEnvironment { }, configure = {
        sslConnector(tls.keyStore, tls.alias, { tls.password }, { tls.password }) { host = "127.0.0.1"; port = 0 }
    }) { hubModule(hub) }.start()
    private val port = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().first().port }

    @AfterTest fun close() { server.stop(100, 1000); hub.close(); base.deleteRecursively() }

    private fun flac(rel: String, vararg tags: Pair<String, String>, seconds: Int = 3): File {
        val f = File(music, rel).apply { parentFile.mkdirs() }
        val r = Random(rel.hashCode())
        FlacWriter.write(f, IntArray(44100 * seconds * 2) { r.nextInt(-20000, 20000) }, 44100, 2, 16, tags.groupBy({ it.first }, { it.second }))
        return f
    }

    private fun link(fp: String = tls.certificateSha256, addrs: List<String> = listOf("127.0.0.1:$port")) =
        PairingLink(hub.auth.createPairingCode(Scopes.PHONE).first, fp, addrs)

    private fun paired(): HubClient = HubClient(HubClient.pair(PairingLink.parse(link().format())!!, "Pixel"))

    @Test fun pairingLinkRoundTripsAndRejectsGarbage() {
        val l = link()
        assertEquals(l, PairingLink.parse(l.format()))
        assertNull(PairingLink.parse("fidelis-pair:?code=x&fp=AB&a=h:1"), "fingerprint must be a full SHA-256")
        assertNull(PairingLink.parse("https://evil/?code=x"))
    }

    @Test fun pinsTheCertificateAndFallsBackAcrossAddresses() {
        val wrong = tls.certificateSha256.replaceRange(0, 2, if (tls.certificateSha256.startsWith("00")) "11" else "00")
        assertFailsWith<javax.net.ssl.SSLException> { HubClient.pair(link(fp = wrong), "Mallory") }
        // First address dead (e.g. LAN while away), second answers (e.g. Tailscale).
        val p = HubClient.pair(link(addrs = listOf("127.0.0.1:1", "127.0.0.1:$port")), "Pixel")
        assertTrue(p.token.length >= 40)
        assertTrue(!p.toString().contains(p.token), "toString never prints the token")
        val c = HubClient(p.copy(addresses = listOf("127.0.0.1:1", "127.0.0.1:$port")))
        assertEquals(0, c.library().albums.size)
    }

    @Test fun syncFollowsTheCursorAndFallsBackToSnapshot() {
        flac("A/One/01.flac", "TITLE" to "One", "ARTIST" to "A", "ALBUM" to "One", "TRACKNUMBER" to "1")
        hub.rescan()
        val c = paired()
        val store = FileMirrorStore(File(base, "phone/mirror.json"))
        val sync = SyncClient(c.asSyncSource(), store)
        val first = sync.sync()
        assertIs<SyncResult.Updated>(first); assertTrue(first.fullSnapshot)
        assertEquals(1, store.load()!!.library.albums.single().tracks.size)
        assertIs<SyncResult.UpToDate>(sync.sync())

        flac("A/One/02.flac", "TITLE" to "Two", "ARTIST" to "A", "ALBUM" to "One", "TRACKNUMBER" to "2")
        hub.rescan()
        val upd = sync.sync()
        assertIs<SyncResult.Updated>(upd); assertTrue(!upd.fullSnapshot && upd.changes > 0)
        assertEquals(2, store.load()!!.library.albums.single().tracks.size)

        // The phone was away long enough for the hub to prune past its cursor: 410 -> snapshot.
        flac("B/x.flac", "TITLE" to "X", "ARTIST" to "B")
        hub.rescan()
        hub.library.pruneChanges(1)
        val exp = sync.sync()
        assertIs<SyncResult.Updated>(exp); assertTrue(exp.fullSnapshot)
        assertEquals(1, store.load()!!.library.singles.size)
    }

    @Test fun hubStreamDecodesBitExactAndSeeks() {
        flac("s.flac", "TITLE" to "S", seconds = 4)
        hub.rescan()
        val c = paired()
        val f = c.library().singles.single().files.single()
        val src = HubStreamSource(f.sizeBytes, HubStreamSource.reader(c, f.id), blockSize = 64 * 1024)
        FlacDecoder(src).use { d -> while (d.decodeFrame() != null) { }; assertEquals(Md5Status.VERIFIED, d.md5Status) }
        val again = HubStreamSource(f.sizeBytes, HubStreamSource.reader(c, f.id), blockSize = 64 * 1024)
        FlacDecoder(again).use { d -> d.seek(44100L * 3); assertNotNull(d.decodeFrame()) }
        assertTrue(again.requests < f.sizeBytes / (64 * 1024), "a seek fetches only what it reads (${again.requests} requests)")
    }

    /** Fails after [limit] bytes, like a connection dropping mid-download. */
    private class Dropping(s: InputStream, var limit: Long) : FilterInputStream(s) {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (limit <= 0) throw IOException("connection reset")
            val n = super.read(b, off, minOf(len.toLong(), limit).toInt()); if (n > 0) limit -= n; return n
        }
    }

    @Test fun offlineCopiesResumeVerifyAndEvict() {
        flac("a.flac", "TITLE" to "A", seconds = 3); flac("b.flac", "TITLE" to "B", seconds = 2)
        hub.rescan()
        val c = paired()
        val tracks = c.library().singles.sortedBy { it.title }
        val fa = tracks[0].files.single(); val fb = tracks[1].files.single()
        val store = OfflineStore(File(base, "phone/offline"))
        // Interrupted, then resumed from the .part file.
        assertFailsWith<IOException> { store.download(fa, { id, from -> Dropping(c.audio(id, from), 50_000) }, pinned = true) }
        assertNull(store.valid(fa))
        val resumedFrom = mutableListOf<Long>()
        store.download(fa, { id, from -> resumedFrom += from; c.audio(id, from) }, pinned = true)
        assertEquals(listOf(50_000L), resumedFrom)
        assertNotNull(store.valid(fa))
        // Corrupted in transit: never promoted.
        val corrupt = AudioFetcher { id, from ->
            val bytes = c.audio(id, from).readBytes(); bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x55).toByte(); bytes.inputStream()
        }
        assertFailsWith<Exception> { store.download(fb, corrupt, pinned = false) }
        assertNull(store.valid(fb))
        store.download(fb, c.asFetcher(), pinned = false)
        // Over quota: the unpinned copy goes, the pinned one stays.
        assertEquals(listOf(fb.id), store.evict(fa.sizeBytes))
        assertNotNull(store.valid(fa))
        // Survives a restart.
        assertNotNull(OfflineStore(File(base, "phone/offline")).also { it.reconcile() }.valid(fa))
    }

    @Test fun resolverPrefersDeviceThenHubThenPolicy() {
        flac("r.flac", "TITLE" to "R", "ARTIST" to "Q", seconds = 1)
        hub.rescan()
        val c = paired()
        val t = c.library().singles.single()
        val store = OfflineStore(File(base, "phone/off2"))
        var reachable = true
        val r = PlaybackResolver(store, { c }, { reachable })
        assertEquals(LocalSource.HUB_STREAM, (r.resolve(t, PlaybackPolicy()) as Resolution.Local).source)
        assertIs<Resolution.Unavailable>(r.resolve(t, PlaybackPolicy(hubStreaming = false)))
        reachable = false
        assertEquals(Resolution.Streaming("spotify", "Q R"), r.resolve(t, PlaybackPolicy(spotifyFallback = true)))
        store.download(t.files.single(), c.asFetcher(), pinned = true)
        val local = r.resolve(t, PlaybackPolicy(hubStreaming = false)) as Resolution.Local
        assertEquals(LocalSource.DEVICE_STORAGE, local.source, "a device copy wins, whatever the network")
        FlacDecoder(local.open()).use { d -> while (d.decodeFrame() != null) { }; assertEquals(Md5Status.VERIFIED, d.md5Status) }
    }
}
