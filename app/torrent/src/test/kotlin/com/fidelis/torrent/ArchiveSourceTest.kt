package com.fidelis.torrent

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.library.Library
import com.fidelis.torrent.discovery.ArchiveSource
import com.fidelis.torrent.discovery.MusicQuery
import com.fidelis.torrent.discovery.TorznabException
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ArchiveSourceTest {
    private val seen = CopyOnWriteArrayList<String>()
    private var server: HttpServer? = null
    @AfterTest fun stop() { server?.stop(0) }

    private fun HttpExchange.reply(code: Int, body: ByteArray, headers: Map<String, String> = emptyMap()) {
        headers.forEach { (k, v) -> responseHeaders.add(k, v) }
        sendResponseHeaders(code, if (body.isEmpty()) -1 else body.size.toLong()); if (body.isNotEmpty()) responseBody.write(body)
    }

    private fun torrent(vararg files: String): ByteArray {
        val list = files.joinToString("") { f -> val p = f.split('/'); "d6:lengthi1e4:pathl" + p.joinToString("") { "${it.toByteArray().size}:$it" } + "ee" }
        return "d4:infod5:filesl${list}e4:name5:Album12:piece lengthi16384e6:pieces0:ee".toByteArray()
    }

    private val search = """{"responseHeader":{"status":0},"response":{"numFound":3,"start":0,"docs":[
        {"identifier":"band2001-05-01.flac16","title":"Live at the Hall","creator":"Band","date":"2001-05-01T00:00:00Z","collection":["etree","Band"],"item_size":512000000,"format":["Flac","VBR MP3","Text"]},
        {"identifier":"netlabel_ep","title":"An EP","creator":["Artist"],"collection":"netlabels","licenseurl":"https://creativecommons.org/licenses/by-nc-sa/3.0/","format":["VBR MP3","Ogg Vorbis"]},
        {"identifier":"bad id with spaces","title":"x","format":["Flac"]},
        {"identifier":"some_album_flac","title":"An Album","creator":"Somebody","collection":["opensource_audio","community"],"format":["Flac","Item Tile"]}]}}"""

    private fun source(handler: (HttpExchange) -> Unit, lossy: Boolean = false): ArchiveSource {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex -> seen += URLDecoder.decode(ex.requestURI.toString(), "UTF-8"); try { handler(ex) } finally { ex.close() } }
            start()
        }
        server = s
        return ArchiveSource("http://127.0.0.1:${s.address.port}".toHttpUrl(), allowLossy = { lossy }, testLocal = true)
    }

    @Test
    fun search_asks_for_audio_without_a_licence_requirement_and_keeps_lossless_items() = runBlocking {
        val src = source({ ex -> ex.reply(200, search.toByteArray()) })
        val r = src.search(MusicQuery("Band", null)).toList()
        assertEquals(listOf("band2001-05-01.flac16", "some_album_flac"), r.map { it.provenance.resultId }, "lossy-only and malformed items are dropped")
        assertEquals("Live recording shared with the band's permission", r[0].licence)
        assertEquals(null, r[1].licence, "an item without a stated licence is shown, with no licence")
        assertTrue(r[0].torrentUrl!!.endsWith("/download/band2001-05-01.flac16/band2001-05-01.flac16_archive.torrent"))
        val q = seen.single()
        assertTrue("mediatype:audio" in q && "creator:(\"Band\")" in q, q)
        val query = q.substringAfter("q=").substringBefore("&")
        assertTrue("mediatype:audio" in query && "licenseurl" !in query && "collection:" !in query, "audio only, no licence or collection requirement: $query")
    }

    @Test
    fun lossy_items_appear_only_when_lossy_is_allowed_and_licences_are_named() = runBlocking {
        val r = source({ ex -> ex.reply(200, search.toByteArray()) }, lossy = true).search(MusicQuery(null, null, "ep")).toList()
        assertEquals(3, r.size, "with lossy allowed, lossy items appear too (licensed or not)")
        assertEquals("CC BY-NC-SA 3.0", r[1].licence)
    }

    @Test
    fun malformed_oversize_and_failing_responses_are_refused() {
        assertEquals(TorznabException.Kind.BAD_RESPONSE, assertFailsWith<TorznabException> { runBlocking { source({ ex -> ex.reply(200, "<html>".toByteArray()) }).search(MusicQuery("a", null)).toList() } }.kind)
        stop()
        assertFailsWith<TorznabException> { runBlocking { source({ ex -> ex.reply(200, ByteArray(ArchiveSource.PAGE_LIMIT + 10) { ' '.code.toByte() }) }).search(MusicQuery("a", null)).toList() } }
        stop()
        assertFailsWith<TorznabException> { runBlocking { source({ ex -> ex.reply(503, ByteArray(0)) }).search(MusicQuery("a", null)).toList() } }
        stop()
        assertFailsWith<TorznabException> { runBlocking { source({ ex -> ex.reply(302, ByteArray(0), mapOf("Location" to "ftp://x/y")) }).search(MusicQuery("a", null)).toList() } }
        assertFailsWith<IllegalArgumentException> { source({}).searchUrl(MusicQuery(null, null, " ")) }
    }

    @Test
    fun only_archive_download_links_are_fetched_and_the_sheet_preselects_flac() {
        val tor = torrent("item/01.flac", "item/02.flac", "item/01.mp3", "item/02.mp3", "item/cover.jpg", "item/info.txt")
        val src = source({ ex -> if (ex.requestURI.path.startsWith("/download/")) ex.reply(200, tor) else ex.reply(404, ByteArray(0)) })
        assertFailsWith<IllegalArgumentException> { src.fetchTorrent("https://elsewhere.example/download/x/x_archive.torrent") }
        val bytes = src.fetchTorrent(src.torrentUrl("item").toString())
        val files = com.fidelis.torrent.discovery.TorrentFiles.list(bytes).mapIndexed { i, p -> TorrentFile(i, p, 1, false) }
        val sheet = AddSheet("g", "Live", files)
        val pre = sheet.preselected(listOf("FLAC", "WAV", "AIFF"), allowLossy = false)
        assertEquals(files.filter { it.path.endsWith(".flac") }.map { it.index }.toSet(), pre)
        assertEquals(5, sheet.selectable.size, "text files are not selectable")
        val mp3Only = AddSheet("g", null, files.filter { it.path.endsWith(".mp3") })
        assertEquals(emptySet(), mp3Only.preselected(listOf("FLAC"), allowLossy = false), "lossy is never preselected unless allowed")
        assertEquals(2, mp3Only.preselected(listOf("FLAC"), allowLossy = true).size)
    }

    @Test
    fun built_in_catalogue_is_allowlisted_and_legacy_archive_setting_migrates() {
        assertEquals(listOf("archive.org"), com.fidelis.torrent.discovery.BuiltInIndexerCatalog.providers.map { it.id })
        assertEquals(setOf("archive.org"), TorrentSettings().enabledBuiltInIndexerIds)
        assertEquals(emptySet(), TorrentSettings(archiveEnabled = false).enabledBuiltInIndexerIds)
        assertEquals(emptySet(), TorrentSettings(builtInIndexerIds = emptySet()).enabledBuiltInIndexerIds)
        assertEquals(null, com.fidelis.torrent.discovery.BuiltInIndexerCatalog.create("unknown", { ArchiveSource() }))
    }

    @Test
    fun settings_default_to_the_archive_and_old_settings_still_decode() {
        assertTrue(TorrentSettings().archiveEnabled)
        assertTrue(TorrentSettings.decode("""{"enabled":true,"port":51413}""").archiveEnabled, "settings saved before this feature")
        val dir = createTempDirectory("archive2").toFile()
        val payload = dir.resolve("p").apply { mkdirs() }
        val lib = Library.open(JdbcSqliteDriver("jdbc:sqlite:${dir.resolve("l.db").path}"))
        val off = TorrentService(lib.db, dir.resolve("s"), payload, TorrentSettings(enabled = true, archiveEnabled = false), openEngine = { FakeTorrentEngine(payload) })
        assertTrue(off.sources().isEmpty(), "switched off: no Archive requests")
        off.close()
    }
}
