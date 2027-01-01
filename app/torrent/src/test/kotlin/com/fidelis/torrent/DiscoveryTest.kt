package com.fidelis.torrent

import com.fidelis.torrent.discovery.AddressPolicy
import com.fidelis.torrent.discovery.Magnet
import com.fidelis.torrent.discovery.ManualSource
import com.fidelis.torrent.discovery.MusicQuery
import com.fidelis.torrent.discovery.Relevance
import com.fidelis.torrent.discovery.RelevanceFilter
import com.fidelis.torrent.discovery.SafeHttp
import com.fidelis.torrent.discovery.SafeXml
import com.fidelis.torrent.discovery.TorrentFiles
import com.fidelis.torrent.discovery.TorznabConfig
import com.fidelis.torrent.discovery.TorznabException
import com.fidelis.torrent.discovery.TorznabSource
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiscoveryTest {
    private val servers = mutableListOf<HttpServer>()
    /** Every request a fixture saw: path + query (to check what was sent where). */
    private val seen = CopyOnWriteArrayList<String>()

    private fun server(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex -> seen += "${ex.localAddress.port}${ex.requestURI}"; try { handler(ex) } finally { ex.close() } }
            start(); servers += this
        }

    private fun HttpExchange.reply(code: Int, body: String, headers: Map<String, String> = emptyMap()) {
        headers.forEach { (k, v) -> responseHeaders.add(k, v) }
        val b = body.toByteArray()
        sendResponseHeaders(code, if (b.isEmpty()) -1 else b.size.toLong())
        if (b.isNotEmpty()) responseBody.write(b)
    }

    @AfterTest fun stop() { servers.forEach { it.stop(0) } }

    private val caps = """<?xml version="1.0" encoding="UTF-8"?>
        <caps><limits max="100" default="50"/>
        <searching><search available="yes" supportedParams="q"/><music-search available="yes" supportedParams="q,artist,album"/></searching>
        <categories><category id="3000" name="Audio"><subcat id="3040" name="Audio/Lossless"/><subcat id="100044" name="Custom audio"/></category><category id="2000" name="Movies"/>
        <category id="100045" name="Custom other"/></categories></caps>"""

    private fun rss(items: String) = """<?xml version="1.0"?><rss version="2.0" xmlns:torznab="http://torznab.com/schemas/2015/feed"><channel>$items</channel></rss>"""
    private fun item(title: String, cat: Int?, link: String, extra: String = "") =
        """<item><title>$title</title><guid>$title</guid><link>$link</link><size>1000</size>${cat?.let { "<category>$it</category>" } ?: ""}$extra
           <torznab:attr name="seeders" value="5"/></item>"""

    private fun indexer(handler: (HttpExchange) -> Unit): String { val s = server(handler); return "http://127.0.0.1:${s.address.port}" }

    private fun torrent(vararg files: String): ByteArray {
        val list = files.joinToString("") { f -> val parts = f.split('/'); "d6:lengthi1e4:pathl" + parts.joinToString("") { "${it.toByteArray().size}:$it" } + "ee" }
        return "d4:infod5:filesl${list}e4:name5:Album12:piece lengthi16384e6:pieces0:ee".toByteArray()
    }

    @Test
    fun caps_then_music_search_with_the_indexers_own_parameters_and_no_hardcoded_categories() = runBlocking {
        val url = indexer { ex ->
            val q = ex.requestURI.query ?: ""
            when {
                "t=caps" in q -> ex.reply(200, caps)
                "t=music" in q -> ex.reply(200, rss(item("Artist - Album [FLAC]", 3040, "magnet:?xt=urn:btih:" + "a".repeat(40))))
                else -> ex.reply(400, "")
            }
        }
        val src = TorznabSource(TorznabConfig("Local", url, "SECRETKEY"))
        val r = src.search(MusicQuery("Artist", "Album")).toList()
        assertEquals(1, r.size)
        assertEquals(Relevance.AUDIO, r[0].relevance)
        val music = seen.single { "t=music" in it }
        assertTrue("artist=Artist" in music && "album=Album" in music)
        assertFalse("cat=" in music, "no hard-coded categories")
    }

    @Test
    fun falls_back_to_plain_search_without_music_search() = runBlocking {
        val url = indexer { ex ->
            val q = ex.requestURI.query ?: ""
            if ("t=caps" in q) ex.reply(200, "<caps><searching><search available=\"yes\" supportedParams=\"q\"/><music-search available=\"no\"/></searching><categories/></caps>")
            else ex.reply(200, rss(item("X", 3000, "magnet:?xt=urn:btih:" + "b".repeat(40))))
        }
        TorznabSource(TorznabConfig("L", url, null)).search(MusicQuery("A", "B")).toList()
        assertTrue(seen.any { "t=search" in it && "q=A%20B" in it })
    }

    @Test
    fun a_prowlarr_answer_starting_with_a_byte_order_mark_is_read() = runBlocking {
        // Prowlarr and Jackett (.NET) start their XML with U+FEFF; it used to fail as "text outside the root element".
        val bom = "\uFEFF"
        val url = indexer { ex ->
            val q = ex.requestURI.query ?: ""
            if ("t=caps" in q) ex.reply(200, bom + caps)
            else ex.reply(200, bom + rss(item("The Band - Album [FLAC]", 3040, "magnet:?xt=urn:btih:" + "a".repeat(40))))
        }
        val r = TorznabSource(TorznabConfig("Prowlarr", url, null)).search(MusicQuery(null, null, "band")).toList()
        assertEquals(listOf("The Band - Album [FLAC]"), r.map { it.title })
        // A web page (a server address instead of a feed) says so.
        val page = indexer { ex -> ex.reply(200, "<!DOCTYPE html><html><body>Prowlarr</body></html>") }
        val e = kotlin.test.assertFailsWith<com.fidelis.torrent.discovery.TorznabException> {
            TorznabSource(TorznabConfig("Prowlarr", page, null)).search(MusicQuery(null, null, "band")).toList()
        }
        kotlin.test.assertTrue("web page" in (e.message ?: ""), e.message)
    }

    @Test
    fun results_are_classified_by_their_own_categories_and_file_lists() = runBlocking {
        lateinit var base: String
        val audioFiles = torrent("Album/01.flac", "Album/cover.jpg")
        val videoFiles = torrent("Film/movie.mkv")
        val url = indexer { ex ->
            val q = ex.requestURI.query ?: ""
            when {
                "t=caps" in q -> ex.reply(200, caps)
                ex.requestURI.path == "/dl/audio" -> ex.reply(200, String(audioFiles, Charsets.ISO_8859_1))
                ex.requestURI.path == "/dl/video" -> ex.reply(200, String(videoFiles, Charsets.ISO_8859_1))
                else -> ex.reply(200, rss(
                    item("audio cat", 3040, "magnet:?xt=urn:btih:" + "c".repeat(40)) +
                    item("custom audio subcat", 100044, "magnet:?xt=urn:btih:" + "d".repeat(40)) +
                    item("movie", 2000, "magnet:?xt=urn:btih:" + "e".repeat(40)) +
                    item("unknown with audio files", null, "$base/dl/audio") +
                    item("unknown with video only", null, "$base/dl/video") +
                    item("unknown magnet only", null, "magnet:?xt=urn:btih:" + "f".repeat(40))))
            }
        }
        base = url
        val r = TorznabSource(TorznabConfig("L", url, null)).search(MusicQuery(null, null, "x")).toList()
        assertEquals(listOf("audio cat", "custom audio subcat", "unknown with audio files"), r.map { it.title })
        assertEquals(Relevance.UNKNOWN_WITH_AUDIO_FILES, r[2].relevance)
        assertEquals(listOf("Album/01.flac", "Album/cover.jpg"), r[2].files)
    }

    @Test
    fun an_audio_category_with_only_video_or_archives_is_dropped() {
        assertEquals(RelevanceFilter.Decision.DROP, RelevanceFilter.decide(RelevanceFilter.Category.AUDIO, listOf("a/x.mkv", "a/readme.nfo")))
        assertEquals(RelevanceFilter.Decision.DROP, RelevanceFilter.decide(RelevanceFilter.Category.AUDIO, listOf("a/album.zip")))
        assertEquals(RelevanceFilter.Decision.KEEP, RelevanceFilter.decide(RelevanceFilter.Category.AUDIO, listOf("a/01.wav", "a/cover.png")))
        assertTrue(RelevanceFilter.selectable("a/01.aiff")); assertTrue(RelevanceFilter.selectable("a/cover.jpg")); assertFalse(RelevanceFilter.selectable("a/setup.exe"))
    }

    @Test
    fun authentication_failure_and_unsupported_capabilities_are_reported() {
        val url = indexer { ex -> ex.reply(200, """<?xml version="1.0"?><error code="100" description="Incorrect user credentials (apikey=SECRETKEY)"/>""") }
        val e = assertFailsWith<TorznabException> { runBlocking { TorznabSource(TorznabConfig("L", url, "SECRETKEY")).capabilities() } }
        assertEquals(TorznabException.Kind.AUTH, e.kind)
        assertFalse("SECRETKEY" in e.message!!, "the key is redacted from errors")
        val url2 = indexer { ex -> ex.reply(200, """<error code="203" description="Function not available"/>""") }
        assertEquals(TorznabException.Kind.UNSUPPORTED, assertFailsWith<TorznabException> { runBlocking { TorznabSource(TorznabConfig("L", url2, null)).capabilities() } }.kind)
        val url3 = indexer { ex -> ex.reply(401, "") }
        assertEquals(TorznabException.Kind.AUTH, assertFailsWith<TorznabException> { runBlocking { TorznabSource(TorznabConfig("L", url3, "k")).capabilities() } }.kind)
    }

    @Test
    fun a_download_that_redirects_to_a_magnet_is_used_and_other_schemes_are_refused() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val magnet = "magnet:?xt=urn:btih:$hash&dn=Album"
        val url = indexer { ex ->
            when (ex.requestURI.path) {
                "/dl/magnet" -> ex.reply(302, "", mapOf("Location" to magnet))
                "/dl/file" -> ex.reply(302, "", mapOf("Location" to "file:///etc/passwd"))
                "/dl/script" -> ex.reply(302, "", mapOf("Location" to "javascript:alert(1)"))
                "/dl/bad" -> ex.reply(302, "", mapOf("Location" to "magnet:?dn=no-hash"))
                else -> ex.reply(404, "")
            }
        }
        val src = TorznabSource(TorznabConfig("Prowlarr · L", url, null))
        assertEquals(com.fidelis.torrent.discovery.Fetched.Magnet(magnet), src.fetch("$url/dl/magnet"))
        assertFailsWith<TorznabException> { src.fetch("$url/dl/file") }
        assertFailsWith<TorznabException> { src.fetch("$url/dl/script") }
        assertEquals(TorznabException.Kind.BAD_RESPONSE, assertFailsWith<TorznabException> { src.fetch("$url/dl/bad") }.kind)
    }

    @Test
    fun search_keeps_an_audio_result_whose_link_is_a_magnet_and_drops_an_unknown_one() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        lateinit var base: String
        base = indexer { ex ->
            val q = ex.requestURI.query ?: ""
            when {
                "t=caps" in q -> ex.reply(200, caps)
                "t=music" in q || "t=search" in q -> ex.reply(200, rss(item("Band - Album [FLAC]", 3040, "$base/dl/1") + item("Something", null, "$base/dl/2")))
                else -> ex.reply(302, "", mapOf("Location" to "magnet:?xt=urn:btih:$hash"))
            }
        }
        val found = runBlocking { TorznabSource(TorznabConfig("Prowlarr · L", base, null)).search(MusicQuery(null, null, "band album")).toList() }
        assertEquals(listOf("Band - Album [FLAC]"), found.map { it.title })
    }

    @Test
    fun an_expired_link_is_reported() {
        val url = indexer { ex -> ex.reply(404, "") }
        val e = assertFailsWith<TorznabException> { TorznabSource(TorznabConfig("L", url, null)).fetchTorrent("$url/dl/1") }
        assertTrue("expired" in e.message!!)
    }

    @Test
    fun xxe_dtds_and_bombs_are_refused() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE r [<!ENTITY x SYSTEM "file:///etc/passwd">]><rss>&x;</rss>"""
        assertFailsWith<SafeXml.XmlRejected> { SafeXml(xxe).read {} }
        assertFailsWith<SafeXml.XmlRejected> { SafeXml("<a>&x;</a>").read {} }
        assertFailsWith<SafeXml.XmlRejected> { SafeXml("<a>".repeat(40) + "</a>".repeat(40)).read {} }
        assertFailsWith<SafeXml.XmlRejected> { SafeXml("<r>" + "<e/>".repeat(50_001) + "</r>").read {} }
        assertFailsWith<SafeXml.XmlRejected> { SafeXml("<r>" + "x".repeat(70_000) + "</r>").read {} }
        assertFailsWith<SafeXml.XmlRejected> { SafeXml("<r>" + "<a>".repeat(3)).read {} }
        val items = (1..1001).joinToString("") { "<item><title>t$it</title></item>" }
        assertFailsWith<TorznabException> { TorznabSource.parseItems(rss(items)) }
        val url = indexer { ex -> ex.reply(200, xxe) }
        assertEquals(TorznabException.Kind.BAD_RESPONSE, assertFailsWith<TorznabException> { runBlocking { TorznabSource(TorznabConfig("L", url, null)).capabilities() } }.kind)
    }

    @Test
    fun an_oversize_response_is_refused() {
        val url = indexer { ex -> ex.reply(200, "<rss>" + " ".repeat(TorznabSource.PAGE_LIMIT) + "</rss>") }
        assertFailsWith<TorznabException> { runBlocking { TorznabSource(TorznabConfig("L", url, null)).capabilities() } }
    }

    @Test
    fun redirects_never_carry_the_key_to_another_origin_and_never_leave_http() {
        val other = server { ex -> ex.reply(200, caps) }
        val url = indexer { ex -> ex.reply(302, "", mapOf("Location" to "http://127.0.0.1:${other.address.port}/api?t=caps&apikey=SECRETKEY")) }
        runBlocking { TorznabSource(TorznabConfig("L", url, "SECRETKEY")).capabilities() }
        val atOther = seen.single { it.startsWith("${other.address.port}") }
        assertFalse("SECRETKEY" in atOther, "the key never reaches another origin: $atOther")
        val ftp = indexer { ex -> ex.reply(302, "", mapOf("Location" to "ftp://127.0.0.1/x")) }
        assertFailsWith<TorznabException> { runBlocking { TorznabSource(TorznabConfig("L", ftp, null)).capabilities() } }
        val loop = indexer { ex -> ex.reply(302, "", mapOf("Location" to ex.requestURI.toString())) }
        assertTrue("redirects" in assertFailsWith<TorznabException> { runBlocking { TorznabSource(TorznabConfig("L", loop, null)).capabilities() } }.message!!)
    }

    @Test
    fun a_remote_indexer_may_not_redirect_to_a_private_or_loopback_address() {
        // indexer.example is remote (public address); its redirect to loopback is refused.
        val resolver: (String) -> List<InetAddress> = { h -> if (h == "indexer.example") listOf(InetAddress.getByName("93.184.216.34")) else InetAddress.getAllByName(h).toList() }
        val http = SafeHttp("indexer.example", configuredLocal = false, resolver = resolver)
        assertFailsWith<SafeHttp.Refused> { http.get("http://127.0.0.1:9/x".toHttpUrl(), 1000) }
        assertFailsWith<SafeHttp.Refused> { http.get("http://[::ffff:127.0.0.1]:9/x".toHttpUrl(), 1000) }
        assertFailsWith<SafeHttp.Refused> { http.get("http://10.0.0.5:9/x".toHttpUrl(), 1000) }
    }

    @Test
    fun dns_rebinding_cannot_move_a_pinned_host() {
        var n = 0
        val resolver: (String) -> List<InetAddress> = { if (n++ == 0) listOf(InetAddress.getByName("93.184.216.34")) else listOf(InetAddress.getByName("127.0.0.1")) }
        val http = SafeHttp("rebind.example", configuredLocal = false, resolver = resolver)
        assertEquals(listOf(InetAddress.getByName("93.184.216.34")), http.dns.lookup("rebind.example"))
        assertFailsWith<UnknownHostException> { http.dns.lookup("rebind.example") }
        // A mix of public and private answers refuses the host entirely.
        val mixed = SafeHttp("m.example", false, { listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("192.168.1.1")) })
        assertFailsWith<UnknownHostException> { mixed.dns.lookup("m.example") }
    }

    @Test
    fun plain_http_remote_with_a_key_needs_confirmation() {
        val resolver: (String) -> List<InetAddress> = { listOf(InetAddress.getByName("93.184.216.34")) }
        assertEquals(TorznabException.Kind.CONFIG, assertFailsWith<TorznabException> { TorznabSource(TorznabConfig("R", "http://remote.example/api", "k"), resolver) }.kind)
        TorznabSource(TorznabConfig("R", "http://remote.example/api", "k", insecureHttpConfirmed = true), resolver)
        TorznabSource(TorznabConfig("R", "https://remote.example/api", "k"), resolver)
        TorznabSource(TorznabConfig("L", "http://127.0.0.1:9117/api", "k")) // local: allowed silently
    }

    @Test
    fun address_classification() {
        fun c(s: String) = AddressPolicy.classify(InetAddress.getByName(s))
        for (r in listOf("127.0.0.1", "169.254.1.1", "0.0.0.0", "224.0.0.1", "::1", "fe80::1", "::ffff:127.0.0.1", "2001:db8::1")) assertEquals(AddressPolicy.Class.REFUSED, c(r), r)
        for (l in listOf("10.1.2.3", "172.20.0.1", "192.168.0.1", "100.64.1.1", "fd12::1", "::ffff:10.0.0.1")) assertEquals(AddressPolicy.Class.LOCAL, c(l), l)
        for (p in listOf("8.8.8.8", "2606:4700::1111")) assertEquals(AddressPolicy.Class.PUBLIC, c(p), p)
    }

    @Test
    fun key_redaction() {
        assertEquals("http://x/api?t=caps&apikey=REDACTED&q=1", SafeHttp.redact("http://x/api?t=caps&apikey=abc123&q=1"))
    }

    @Test
    fun manual_input_accepts_only_bittorrent_magnets_and_audio_torrents() {
        assertEquals("a".repeat(40), Magnet.parse("magnet:?xt=urn:btih:" + "A".repeat(40) + "&dn=Album")!!.infoHash)
        assertEquals(null, Magnet.parse("magnet:?xt=urn:ed2k:abc"))
        assertEquals(null, Magnet.parse("http://example.com/x.torrent"))
        assertFailsWith<IllegalArgumentException> { ManualSource.magnet("not a magnet") }
        assertFailsWith<IllegalArgumentException> { ManualSource.torrent(torrent("Film/movie.mkv")) }
        ManualSource.torrent(torrent("Album/01.flac"))
        assertFailsWith<TorrentFiles.BadTorrent> { TorrentFiles.list("d4:info".toByteArray() + "l".repeat(40).toByteArray()) }
    }
}
