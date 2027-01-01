package com.fidelis.torrent

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.acquisition.DownloadSettings
import com.fidelis.library.Library
import kotlin.io.path.createTempDirectory
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TorrentServiceTest {
    private val dir = createTempDirectory("torrent-service").toFile()
    private val payload = dir.resolve("payload").apply { mkdirs() }
    private val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${dir.resolve("lib.db").path}"))

    private fun torrent(vararg files: String): ByteArray {
        val list = files.joinToString("") { f -> val p = f.split('/'); "d6:lengthi1e4:pathl" + p.joinToString("") { "${it.toByteArray().size}:$it" } + "ee" }
        return "d4:infod5:filesl${list}e4:name5:Album12:piece lengthi16384e6:pieces0:ee".toByteArray()
    }

    @Test
    fun the_add_sheet_offers_only_audio_and_artwork_and_settings_round_trip() {
        val fake = FakeTorrentEngine(payload)
        val svc = TorrentService(lib.db, dir.resolve("state"), payload, TorrentSettings(enabled = true, seedByDefault = false), openEngine = { fake })
        val sheet = svc.addTorrentFile(torrent("Album/01.flac", "Album/02.flac", "Album/cover.jpg"), "Album")
        assertEquals(3, sheet.selectable.size)
        assertEquals(0L, svc.provider.group(sheet.groupId)!!.seeding, "the seeding default comes from settings")
        assertFailsWith<IllegalArgumentException> { svc.addTorrentFile(torrent("Film/movie.mkv")) }
        svc.provider.removeGroupNow(sheet.groupId)
        assertEquals(null, svc.provider.group(sheet.groupId))
        svc.close()
        val s = TorrentSettings(enabled = true, indexers = listOf(TorrentSettings.Indexer("Local", "http://127.0.0.1:9117/api", "key1")), port = 51413)
        assertEquals(s, TorrentSettings.decode(s.encode()))
        // Imported Prowlarr indexers share a key: it goes only with the last of them.
        val two = TorrentSettings(indexers = listOf(TorrentSettings.Indexer("P · A", "http://h/1/api", "shared"), TorrentSettings.Indexer("P · B", "http://h/2/api", "shared"), TorrentSettings.Indexer("J", "http://j/api", "own")))
        val one = two.copy(indexers = two.indexers.drop(1))
        assertEquals(emptySet(), one.unusedKeysSince(two))
        assertEquals(setOf("shared", "own"), TorrentSettings().unusedKeysSince(two))
        assertEquals(TorrentSettings(), TorrentSettings.decode("not json"))
        val d = DownloadSettings(formatOrder = listOf("WAV", "FLAC", "MP3"), allowLossy = true, sharing = true)
        assertEquals(d, DownloadSettings.decode(d.encode()))
        assertEquals(listOf("WAV", "FLAC"), d.formatPolicy.order, "unknown codecs are dropped from the order")
        assertTrue(d.shareSettings.onlyVerified)
    }

    @Test
    fun a_streamed_archive_or_torrent_song_resolves_to_its_one_file_for_saving() {
        val fake = FakeTorrentEngine(payload)
        val itemTorrent = torrent("item/01 Intro.mp3", "item/01 Intro.flac", "item/02 Song.flac")
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/download/item/item_archive.torrent") { ex -> ex.sendResponseHeaders(200, itemTorrent.size.toLong()); ex.responseBody.use { it.write(itemTorrent) } }
            start()
        }
        try {
            val archive = com.fidelis.torrent.discovery.ArchiveSource("http://127.0.0.1:${server.address.port}".toHttpUrl(), testLocal = true)
            val svc = TorrentService(lib.db, dir.resolve("state2"), payload, TorrentSettings(enabled = true), archiveSource = { archive }, openEngine = { fake })
            // The fake engine lists Album/01.flac (1000 B), Album/02.flac (2000 B) and Album/cover.jpg.
            val (sheet, f) = svc.sheetForStream(com.fidelis.torrent.stream.StreamingHub.SaveSource.Archive("item", "02.flac", 2000))
            assertEquals("Album/02.flac", f.path, "the Archive's own torrent, and only the streamed file")
            assertEquals(3, sheet.files.size)
            assertTrue(fake.calls.any { it.startsWith("add ") }, "the item's torrent was fetched and added")
            assertFailsWith<IllegalStateException>("same name, other size: not the streamed file") {
                svc.sheetForStream(com.fidelis.torrent.stream.StreamingHub.SaveSource.Archive("item", "02.flac", 5))
            }
            val (_, g) = svc.sheetForStream(com.fidelis.torrent.stream.StreamingHub.SaveSource.Torrent("ab", 0, 1000, itemTorrent, null))
            assertEquals("Album/01.flac", g.path, "a torrent stream saves the file it streamed")
            svc.close()
        } finally { server.stop(0) }
    }

    @Test
    fun an_unreachable_home_address_says_why_and_which_port() {
        val e = java.net.SocketTimeoutException("failed to connect to /10.230.180.2 (port 80) from /192.0.0.2 (port 58088) after 20000ms: isConnected failed: ETIMEDOUT (Connection timed out)")
        val why = SearchErrors.describe(com.fidelis.torrent.discovery.TorznabException(SearchErrors.describe(e), com.fidelis.torrent.discovery.TorznabException.Kind.NETWORK))
        assertTrue(why.startsWith("could not reach 10.230.180.2:80"), why)
        assertTrue("same Wi-Fi" in why && "9696" in why, why)
        val remote = SearchErrors.describe(java.net.ConnectException("failed to connect to /8.8.8.8 (port 9696) from /1.2.3.4 (port 1): ECONNREFUSED"))
        assertTrue("running and reachable" in remote && "Wi-Fi" !in remote && "9696" !in remote.substringAfter("reachable"), remote)
    }

    @Test
    fun an_indexer_set_to_https_on_a_plain_http_server_does_not_stop_the_other_sources() {
        val docs = """{"response":{"docs":[{"identifier":"some_album_flac","title":"An Album","creator":"Somebody","format":["Flac"]}]}}""".toByteArray()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex -> ex.sendResponseHeaders(200, docs.size.toLong()); ex.responseBody.use { it.write(docs) } }
            start()
        }
        try {
            val port = server.address.port
            val archive = com.fidelis.torrent.discovery.ArchiveSource("http://127.0.0.1:$port".toHttpUrl(), testLocal = true)
            // The user's indexer: https:// to a server that only speaks plain HTTP (a Prowlarr at home, say).
            val s = TorrentSettings(enabled = true, indexers = listOf(TorrentSettings.Indexer("Prowlarr · X", "https://127.0.0.1:$port/1/api", null)))
            val svc = TorrentService(lib.db, dir.resolve("state3"), payload, s, archiveSource = { archive }, openEngine = { FakeTorrentEngine(payload) })
            val errors = java.util.concurrent.ConcurrentHashMap<String, String>()
            val results = kotlinx.coroutines.runBlocking {
                val out = ArrayList<Pair<com.fidelis.torrent.discovery.DiscoverySource, com.fidelis.torrent.discovery.DiscoveryResult>>()
                svc.search(com.fidelis.torrent.discovery.MusicQuery(null, null, "album")) { src, why -> errors[src.displayName] = why }.collect { out += it }
                out
            }
            assertEquals(listOf("Internet Archive"), results.map { it.first.displayName }.distinct(), "the Archive still answers")
            val why = errors["Prowlarr · X"] ?: error("the failing indexer is named: $errors")
            assertTrue("change it to http://" in why, why)
            svc.close()
        } finally { server.stop(0) }
    }

    @Test
    fun a_result_whose_download_is_a_magnet_is_added_by_its_magnet() {
        val fake = FakeTorrentEngine(payload)
        val svc = TorrentService(lib.db, dir.resolve("state"), payload, TorrentSettings(enabled = true), openEngine = { fake })
        val magnet = "magnet:?xt=urn:btih:${"aa".repeat(20)}"
        val source = object : com.fidelis.torrent.discovery.DiscoverySource, com.fidelis.torrent.discovery.TorrentFetcher {
            override val id = "test"; override val displayName = "Prowlarr · Test"
            override suspend fun capabilities() = throw UnsupportedOperationException()
            override fun search(query: com.fidelis.torrent.discovery.MusicQuery) = kotlinx.coroutines.flow.emptyFlow<com.fidelis.torrent.discovery.DiscoveryResult>()
            override fun fetchTorrent(url: String): ByteArray = error("not a .torrent")
            override fun fetch(url: String) = com.fidelis.torrent.discovery.Fetched.Magnet(magnet)
        }
        val r = com.fidelis.torrent.discovery.DiscoveryResult("Album", null, "http://127.0.0.1:9696/1/download?link=x", 1000, 5, 5, setOf(3040), null,
            com.fidelis.torrent.discovery.Relevance.AUDIO, com.fidelis.torrent.discovery.Provenance("Prowlarr · Test", "g", null))
        val sheet = svc.addResult(r, source)
        assertTrue(sheet.files.isNotEmpty(), "the magnet's files come from its metadata")
        svc.close()
    }

    @Test
    fun the_albums_artwork_is_fetched_through_an_owned_handle() {
        val fake = FakeTorrentEngine(payload)
        val svc = TorrentService(lib.db, dir.resolve("state"), payload, TorrentSettings(enabled = true), openEngine = { fake })
        val sheet = svc.addTorrentFile(torrent("Album/01.flac", "Album/02.flac", "Album/cover.jpg"))
        val art = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val got = java.util.concurrent.LinkedBlockingQueue<Any>()
        svc.fetchCover(sheet.groupId, 2, dir.resolve("cover.img")) { got.put(it ?: "none") }
        assertEquals("[2]", svc.provider.group(sheet.groupId)!!.selection, "the artwork is selected")
        fake.complete(sheet.groupId, 2, art)
        val f = got.poll(10, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(f is java.io.File && f.readBytes().contentEquals(art), "$f")
        svc.close()
    }
}
