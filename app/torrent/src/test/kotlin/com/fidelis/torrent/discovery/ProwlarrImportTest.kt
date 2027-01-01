package com.fidelis.torrent.discovery

import com.fidelis.torrent.TorrentSettings
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProwlarrImportTest {
    private val servers = mutableListOf<HttpServer>()
    private val keys = CopyOnWriteArrayList<String?>()
    @AfterTest fun stop() = servers.forEach { it.stop(0) }

    private fun prowlarr(code: Int = 200, body: String = INDEXERS): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex ->
            keys += ex.requestHeaders.getFirst("X-Api-Key")
            val b = if (ex.requestURI.path == "/api/v1/indexer") body.toByteArray() else ByteArray(0)
            ex.sendResponseHeaders(if (ex.requestURI.path == "/api/v1/indexer") code else 404, if (b.isEmpty()) -1 else b.size.toLong())
            if (b.isNotEmpty()) ex.responseBody.write(b); ex.close()
        }
        s.start(); servers += s
        return "http://127.0.0.1:${s.address.port}"
    }

    @Test fun enabled_torrent_indexers_with_music_become_torznab_indexers() {
        val base = prowlarr()
        val r = ProwlarrImport("$base/", "KEY123").read("ref-1")
        assertEquals(listOf("Prowlarr · Music One", "Prowlarr · Music Two"), r.indexers.map { it.name })
        assertEquals(listOf("$base/1/api", "$base/4/api"), r.indexers.map { it.url })
        assertTrue(r.indexers.all { it.keyRef == "ref-1" && !it.insecureHttpConfirmed })
        assertEquals(mapOf(2 to "disabled", 3 to "not BitTorrent", 5 to "without music"), r.found.filter { it.skipped != null }.associate { it.id to it.skipped })
        assertEquals("Added 2 indexers; skipped 1 disabled, 1 not BitTorrent, 1 without music.", r.summary(2))
        assertEquals(listOf<String?>("KEY123"), keys.distinct(), "the key goes in the header")
        // A second import adds only what is new.
        val again = ProwlarrImport(base, "KEY123").read("ref-1", r.indexers)
        assertTrue(again.indexers.isEmpty()); assertEquals(2, again.found.count { it.skipped == "already added" })
        // The Torznab client takes the imported URL as is (a local Prowlarr: no HTTPS needed for the key).
        assertEquals("torznab:127.0.0.1/1/api", TorznabSource(TorznabConfig("x", r.indexers[0].url, "KEY123")).id)
    }

    @Test fun errors_are_said_in_words() {
        assertEquals(TorznabException.Kind.AUTH, assertFailsWith<TorznabException> { ProwlarrImport(prowlarr(401, ""), "bad").read(null) }.kind)
        assertEquals(TorznabException.Kind.BAD_RESPONSE, assertFailsWith<TorznabException> { ProwlarrImport(prowlarr(200, "<html>not json</html>"), "k").read(null) }.kind)
        assertEquals(TorznabException.Kind.BAD_RESPONSE, assertFailsWith<TorznabException> { ProwlarrImport(prowlarr(200, "{\"id\":1}"), "k").read(null) }.kind)
        assertEquals(TorznabException.Kind.CONFIG, assertFailsWith<TorznabException> { ProwlarrImport("ftp://x", "k") }.kind)
        assertEquals(TorznabException.Kind.CONFIG, assertFailsWith<TorznabException> { ProwlarrImport(prowlarr(), " ") }.kind)
        // An oversized answer is refused, not read into memory.
        val huge = "[" + (1..60_000).joinToString(",") { """{"id":$it,"name":"${"x".repeat(60)}"}""" } + "]"
        assertEquals(TorznabException.Kind.NETWORK, assertFailsWith<TorznabException> { ProwlarrImport(prowlarr(200, huge), "k").read(null) }.kind)
    }

    @Test fun a_server_address_instead_of_a_feed_is_pointed_out() {
        assertTrue(TorznabConfig.addressHint("http://10.230.180.2")!!.contains("http://10.230.180.2:9696"))
        assertTrue(TorznabConfig.addressHint("http://10.230.180.2:9696/")!!.contains("Import from Prowlarr"))
        assertEquals(null, TorznabConfig.addressHint("http://10.230.180.2:9696/1/api"))
        assertEquals(null, TorznabConfig.addressHint("https://indexer.example/api/v2.0/indexers/all/results/torznab"))
    }

    @Test fun home_network_addresses_are_not_asked_about() {
        for (u in listOf("http://192.168.1.10:9696", "http://10.0.0.5:9696", "http://172.20.1.2:9696", "http://127.0.0.1:9117", "http://localhost:9696", "https://prowlarr.example.com"))
            assertFalse(TorznabConfig.remotePlainHttp(u), u)
        for (u in listOf("http://prowlarr.example.com", "http://172.32.0.1", "http://8.8.8.8:9696"))
            assertTrue(TorznabConfig.remotePlainHttp(u), u)
    }

    @Test fun a_remote_prowlarr_over_plain_http_needs_confirmation() {
        val public = { _: String -> listOf(java.net.InetAddress.getByName("93.184.216.34")) }
        val e = assertFailsWith<TorznabException> { ProwlarrImport("http://prowlarr.example.com", "k", resolver = public) }
        assertEquals(TorznabException.Kind.CONFIG, e.kind)
        assertFalse("k" == e.message)
        ProwlarrImport("http://prowlarr.example.com", "k", insecureHttpConfirmed = true, resolver = public) // accepted once confirmed
        ProwlarrImport("https://prowlarr.example.com", "k", resolver = public)
    }

    companion object {
        private val INDEXERS = """[
          {"id":1,"name":"Music One","enable":true,"protocol":"torrent","capabilities":{"categories":[{"id":3000,"name":"Audio","subCategories":[{"id":3040}]}]},"extra":{"x":1}},
          {"id":2,"name":"Off","enable":false,"protocol":"torrent","capabilities":{"categories":[{"id":3000}]}},
          {"id":3,"name":"News","enable":true,"protocol":"usenet","capabilities":{"categories":[{"id":3000}]}},
          {"id":4,"name":"Music Two","enable":true,"protocol":"torrent","capabilities":{"categories":[{"id":8000,"subCategories":[{"id":3010}]}]}},
          {"id":5,"name":"Films","enable":true,"protocol":"torrent","capabilities":{"categories":[{"id":2000}]}},
          "not an object"
        ]"""
    }
}
