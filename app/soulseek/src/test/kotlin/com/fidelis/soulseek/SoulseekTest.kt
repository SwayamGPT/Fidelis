package com.fidelis.soulseek

import java.io.File
import java.net.ServerSocket
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WireTest {
    @Test fun loginMatchesTheProtocolDocExample() {
        val expected = ("48 00 00 00 01 00 00 00 08 00 00 00 75 73 65 72 6e 61 6d 65 08 00 00 00 70 61 73 73 77 6f 72 64 b1 00 00 00 20 00 " +
            "00 00 64 35 31 63 39 61 37 65 39 33 35 33 37 34 36 61 36 30 32 30 66 39 36 30 32 64 34 35 32 39 32 39 01 00 00 00")
            .split(' ').map { it.toInt(16).toByte() }.toByteArray()
        val out = java.io.ByteArrayOutputStream()
        Frames.write(out, Server.login("username", "password", 1))
        assertContentEquals(expected, out.toByteArray())
    }

    @Test fun searchResponseRoundTrips() {
        val files = listOf(FileInfo("@@x\\Artist\\Album\\01 Song.flac", 30_000_000, mapOf(Attr.DURATION to 241, Attr.SAMPLE_RATE to 96000, Attr.BIT_DEPTH to 24)))
        val r = Reader(Peer.fileSearchResponse("bob", 0xFFFF_FFF0L, files, true, 123456, 3))
        assertEquals(Peer.FILE_SEARCH_RESPONSE, r.u32().toInt())
        val res = Peer.decodeFileSearchResponse(r)
        assertEquals("bob", res.username); assertEquals(0xFFFF_FFF0L, res.token)
        assertEquals(files, res.files); assertTrue(res.slotFree); assertEquals(123456, res.uploadSpeed); assertEquals(3, res.queueLength)
        assertEquals(24, res.files[0].bitDepth); assertEquals("@@x\\Artist\\Album", res.files[0].folder)
    }

    @Test fun folderListingsRoundTrip() {
        val folder = SharedFolder("@@x\\A\\B", listOf(FileInfo("@@x\\A\\B\\1.flac", 10), FileInfo("@@x\\A\\B\\2.flac", 20, mapOf(Attr.BIT_DEPTH to 16))))
        val r = Reader(Peer.folderContentsResponse(7, "@@x\\A\\B", listOf(folder))); r.u32()
        val fc = Peer.decodeFolderContents(r)
        assertEquals(7, fc.token); assertEquals(listOf(folder), fc.folders)
        val r2 = Reader(Peer.sharedFileListResponse(listOf(folder))); r2.u32()
        assertEquals(listOf(folder), Peer.decodeSharedFileList(r2))
    }

    @Test fun ipAndLatin1() {
        assertEquals("192.168.1.20", Ip.toText(Ip.toU32("192.168.1.20")))
        assertEquals("café", Reader.decodeText(byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte())))
        assertEquals("café", Reader.decodeText("café".toByteArray()))
    }

    @Test fun shareMatching() {
        val idx = ShareIndex(listOf(
            SharedEntry(FileInfo("@@fidelis\\Björk\\Homogenic (1997)\\01 Hunter.flac", 1)) { error("") },
            SharedEntry(FileInfo("@@fidelis\\Björk\\Homogenic (1997)\\02 Jóga (Live).flac", 1)) { error("") },
        ))
        assertEquals(2, idx.match("bjork homogenic").size)
        assertEquals(1, idx.match("bjork joga").size)
        assertEquals(1, idx.match("bjork homogenic -live").size)
        assertEquals(0, idx.match("a").size)
        assertEquals(1, idx.folderCount)
    }
}

class SoulseekTest {
    private val dir = createTempDirectory("slsk").toFile()
    private val closers = mutableListOf<AutoCloseable>()
    @AfterTest fun cleanup() { closers.reversed().forEach { runCatching { it.close() } }; dir.deleteRecursively() }

    private fun server(passwords: Map<String, String> = emptyMap(), excluded: List<String> = emptyList()) = FakeServer(passwords, excluded).also { closers += it }

    /** A port nothing listens on: advertising it forces peers to use indirect connections. */
    private fun deadPort() = ServerSocket(0).use { it.localPort }

    private fun client(srv: FakeServer, name: String, password: String = "pw", reachable: Boolean = true) =
        SoulseekClient(SoulseekConfig(name, password, host = "127.0.0.1", port = srv.port, listenPort = 0,
            advertisedPort = if (reachable) null else deadPort(), indirectTimeoutMs = 8_000, minSearchIntervalMs = 0))
            .also { closers += it; it.start() }

    private fun until(timeoutMs: Long = 10_000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) { if (System.currentTimeMillis() > end) error("timed out waiting for $what; ${lastDownload ?: ""}"); Thread.sleep(20) }
    }

    private var lastDownload: Download? = null
    private val content = Random(7).nextBytes(3_000_000)
    private val remote = "@@fidelis\\Artist\\Album (2001)\\01 Artist - Song.flac"

    private fun sharer(srv: FakeServer, reachable: Boolean = true, share: Boolean = true): SoulseekClient {
        val f = File(dir, "src.flac").apply { writeBytes(content) }
        return client(srv, "sharer", reachable = reachable).apply {
            setShares(ShareIndex(listOf(
                SharedEntry(FileInfo(remote, f.length(), mapOf(Attr.DURATION to 200, Attr.SAMPLE_RATE to 44100, Attr.BIT_DEPTH to 16))) { f.inputStream() },
                SharedEntry(FileInfo("@@fidelis\\Artist\\Album (2001)\\02 Artist - Other.flac", 5)) { "hello".byteInputStream() },
            )))
            setSharing(share)
        }
    }

    private fun searchAndDownload(srv: FakeServer, downloader: SoulseekClient): Download {
        until(what = "logins") { downloader.isLoggedIn }
        val h = downloader.search("artist song")
        until(what = "a search result") { h.results.isNotEmpty() }
        val res = h.results.first()
        assertEquals("sharer", res.username)
        val f = res.files.single()
        assertEquals(remote, f.path); assertEquals(16, f.bitDepth); assertEquals(200, f.durationSec)
        return downloader.download(res.username, f.path, f.size, File(dir, "out/song.flac"))
    }

    @Test fun searchAndDownloadDirect() {
        val srv = server()
        val s = sharer(srv); until(what = "sharer login") { s.isLoggedIn }
        val d = searchAndDownload(srv, client(srv, "me"))
        until(what = "download") { d.state.terminal }
        assertEquals(TransferState.COMPLETED, d.state, d.error)
        assertContentEquals(content, d.dest.readBytes())
        assertTrue(!d.part.exists())
    }

    @Test fun sharerBehindNatIsReachedIndirectly() {
        val srv = server()
        val s = sharer(srv, reachable = false); until(what = "sharer login") { s.isLoggedIn }
        val d = searchAndDownload(srv, client(srv, "me"))
        until(what = "download") { d.state.terminal }
        assertEquals(TransferState.COMPLETED, d.state, d.error)
        assertContentEquals(content, d.dest.readBytes())
    }

    @Test fun downloaderBehindNatPiercesBack() {
        val srv = server()
        val s = sharer(srv); until(what = "sharer login") { s.isLoggedIn }
        val d = searchAndDownload(srv, client(srv, "me", reachable = false))
        until(timeoutMs = 20_000, what = "download") { d.state.terminal }
        assertEquals(TransferState.COMPLETED, d.state, d.error)
        assertContentEquals(content, d.dest.readBytes())
    }

    @Test fun resumesFromPartialFile() {
        val srv = server()
        val s = sharer(srv); until(what = "sharer login") { s.isLoggedIn }
        val me = client(srv, "me"); until(what = "login") { me.isLoggedIn }
        val dest = File(dir, "out/song.flac").apply { parentFile.mkdirs() }
        File(dest.path + ".part").writeBytes(content.copyOf(1_234_567))
        val d = me.download("sharer", remote, content.size.toLong(), dest).also { lastDownload = it }
        until(what = "download") { d.state.terminal }
        assertEquals(TransferState.COMPLETED, d.state, d.error)
        assertContentEquals(content, dest.readBytes())
    }

    @Test fun wholeFolderListing() {
        val srv = server()
        val s = sharer(srv); until(what = "sharer login") { s.isLoggedIn }
        val me = client(srv, "me"); until(what = "login") { me.isLoggedIn }
        val files = me.folderContents("sharer", "@@fidelis\\Artist\\Album (2001)")
        assertEquals(listOf("01 Artist - Song.flac", "02 Artist - Other.flac"), files.map { it.basename })
    }

    @Test fun notSharingMeansNoResultsAndRefusals() {
        val srv = server()
        val s = sharer(srv, share = false); until(what = "sharer login") { s.isLoggedIn }
        val me = client(srv, "me"); until(what = "login") { me.isLoggedIn }
        val h = me.search("artist song")
        Thread.sleep(1500)
        assertTrue(h.results.isEmpty())
        val d = me.download("sharer", remote, content.size.toLong(), File(dir, "x.flac"))
        until(what = "refusal") { d.state.terminal }
        assertEquals(TransferState.FAILED, d.state)
        assertEquals("refused: ${Reasons.NOT_SHARED}", d.error)
    }

    @Test fun bannedPhrasesAreReportedAndNeverAnswered() {
        val srv = server(excluded = listOf("Artist Song"))
        val s = sharer(srv); until(what = "sharer login") { s.isLoggedIn && s.excludedPhrases.isNotEmpty() }
        val me = client(srv, "me"); until(what = "login") { me.isLoggedIn && me.excludedPhrases.isNotEmpty() }
        assertEquals("Artist Song", me.blockedPhrase("artist song"))
        assertEquals(null, me.blockedPhrase("artist"))
        val blocked = me.search("artist song")
        val other = me.search("other")
        until(what = "the allowed search") { other.results.isNotEmpty() }
        Thread.sleep(500)
        assertTrue(blocked.results.isEmpty())
        // Files whose path contains a banned phrase are not offered either.
        assertTrue(other.results.single().files.none { "Artist - Song" in it.path })
        assertTrue(me.stats.searchResponses.get() >= 1)
    }

    @Test fun wrongPasswordIsRejected() {
        val srv = server(mapOf("me" to "right"))
        val me = client(srv, "me", password = "wrong")
        until(what = "rejection") { me.state is ClientState.Rejected }
        assertEquals("login refused: INVALIDPASS", me.state.toString())
        assertTrue(!me.config.toString().contains("wrong"))
    }
}
