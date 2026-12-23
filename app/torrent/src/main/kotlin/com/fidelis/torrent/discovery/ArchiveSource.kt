package com.fidelis.torrent.discovery

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress

/**
 * The built-in discovery source: the Internet Archive (archive.org), through its documented public
 * Advanced Search API. Only legal music: live recordings from bands that allow taping (`etree`),
 * netlabels, `opensource_audio`, and Creative Commons or public-domain audio. Each item has an official
 * `.torrent` (`/download/<id>/<id>_archive.torrent`), seeded by the Archive. Fidelis asks only what the
 * user searched (no crawling), identifies itself, and keeps requests small.
 */
class ArchiveSource(
    private val base: HttpUrl = "https://archive.org".toHttpUrl(),
    resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    /** Lossy items are offered only when the user allows lossy as a last resort. */
    private val allowLossy: () -> Boolean = { false },
    /** Tests only: a local fixture server counts as the configured host. */
    testLocal: Boolean = false,
) : DiscoverySource, TorrentFetcher {
    private val http = SafeHttp(base.host, testLocal, resolver, userAgent = USER_AGENT)
    override val id = "archive.org"
    override val displayName = "Internet Archive"

    override suspend fun capabilities() = DiscoveryCaps(musicSearch = true, musicParams = setOf("q", "artist", "album"), audioCategories = emptySet(), maxResults = MAX_RESULTS)

    /** The Advanced Search query: audio items in legal-music collections or with an open licence. */
    fun searchUrl(q: MusicQuery): HttpUrl {
        fun quote(s: String) = "\"" + s.replace("\\", " ").replace("\"", " ").trim() + "\""
        val terms = listOfNotNull(q.artist?.takeIf { it.isNotBlank() }?.let { "creator:(${quote(it)})" },
            q.album?.takeIf { it.isNotBlank() }?.let { "title:(${quote(it)})" },
            q.text?.takeIf { it.isNotBlank() }?.let { "(${quote(it)})" })
        require(terms.isNotEmpty()) { "nothing to search for" }
        val query = terms.joinToString(" AND ") + " AND mediatype:audio AND " + LEGAL
        return base.newBuilder().addPathSegment("advancedsearch.php")
            .addQueryParameter("q", query)
            .apply { FIELDS.forEach { addQueryParameter("fl[]", it) } }
            .addQueryParameter("rows", MAX_RESULTS.toString())
            .addQueryParameter("output", "json").build()
    }

    override fun search(query: MusicQuery): Flow<DiscoveryResult> = flow {
        val r = try { http.get(searchUrl(query), PAGE_LIMIT) } catch (e: java.io.IOException) {
            throw TorznabException(e.message ?: "network error", TorznabException.Kind.NETWORK)
        }
        if (r.code !in 200..299) throw TorznabException("the Internet Archive answered HTTP ${r.code}", TorznabException.Kind.NETWORK)
        for (item in parse(r.body.toString(Charsets.UTF_8))) {
            if (!item.lossless && !(allowLossy() && item.lossy)) continue
            emit(DiscoveryResult(
                title = listOfNotNull(item.creator, item.title, item.date?.take(10)).joinToString(" – "),
                magnet = null, torrentUrl = torrentUrl(item.identifier).toString(), size = item.size, seeders = null, peers = null,
                categories = emptySet(), files = null, relevance = Relevance.AUDIO,
                provenance = Provenance(displayName, item.identifier, null), licence = item.licence))
        }
    }.flowOn(Dispatchers.IO)

    fun torrentUrl(identifier: String): HttpUrl = base.newBuilder().addPathSegment("download").addPathSegment(identifier).addPathSegment("${identifier}_archive.torrent").build()

    override fun fetchTorrent(url: String): ByteArray {
        val u = url.toHttpUrl()
        require(u.host == base.host && u.encodedPath.startsWith("/download/")) { "not an Internet Archive torrent link" }
        val r = try { http.get(u, TorznabSource.TORRENT_LIMIT) } catch (e: java.io.IOException) {
            throw TorznabException(e.message ?: "network error", TorznabException.Kind.NETWORK)
        }
        if (r.code == 404) throw TorznabException("this item has no torrent", TorznabException.Kind.NETWORK)
        if (r.code !in 200..299) throw TorznabException("HTTP ${r.code}", TorznabException.Kind.NETWORK)
        return r.body
    }

    data class Item(val identifier: String, val title: String?, val creator: String?, val date: String?, val size: Long?,
                    val collections: List<String>, val licence: String?, val lossless: Boolean, val lossy: Boolean)

    companion object {
        const val USER_AGENT = "Fidelis (+https://github.com/SwayamGPT/Fidelis)"
        const val MAX_RESULTS = 50
        const val PAGE_LIMIT = 5 * 1024 * 1024
        private val FIELDS = listOf("identifier", "title", "creator", "date", "collection", "licenseurl", "item_size", "format")
        private const val LEGAL = "(collection:etree OR collection:netlabels OR collection:opensource_audio OR licenseurl:*creativecommons* OR licenseurl:*publicdomain*)"
        private val LOSSLESS = setOf("flac", "24bit flac", "wave", "aiff", "shorten")
        private val LOSSY = setOf("vbr mp3", "128kbps mp3", "64kbps mp3", "ogg vorbis", "mp3")
        private val ID = Regex("[A-Za-z0-9._-]{1,100}")
        private val json = Json { ignoreUnknownKeys = true }

        private fun strings(e: JsonElement?): List<String> = when (e) {
            is JsonArray -> e.mapNotNull { (it as? JsonPrimitive)?.content }
            is JsonPrimitive -> listOf(e.content)
            else -> emptyList()
        }

        /** Parses an Advanced Search response (bounded; malformed input is refused). */
        fun parse(body: String): List<Item> {
            val root = try { json.parseToJsonElement(body).jsonObject } catch (e: Exception) {
                throw TorznabException("unacceptable response from the Internet Archive", TorznabException.Kind.BAD_RESPONSE)
            }
            val docs = (root["response"] as? JsonObject)?.get("docs") as? JsonArray
                ?: throw TorznabException("unacceptable response from the Internet Archive", TorznabException.Kind.BAD_RESPONSE)
            return docs.take(MAX_RESULTS).mapNotNull { d ->
                val o = d as? JsonObject ?: return@mapNotNull null
                val id = strings(o["identifier"]).firstOrNull()?.takeIf { ID.matches(it) } ?: return@mapNotNull null
                val formats = strings(o["format"]).map { it.lowercase() }
                val collections = strings(o["collection"])
                val licenceUrl = strings(o["licenseurl"]).firstOrNull()
                Item(id, strings(o["title"]).firstOrNull()?.take(300), strings(o["creator"]).firstOrNull()?.take(200), strings(o["date"]).firstOrNull(),
                    (o["item_size"] as? JsonPrimitive)?.longOrNull, collections, licence(licenceUrl, collections),
                    formats.any { it in LOSSLESS }, formats.any { it in LOSSY })
            }
        }

        /** What the user is told about an item's licence. */
        fun licence(url: String?, collections: List<String>): String? = when {
            url == null -> if ("etree" in collections) "Live recording shared with the band's permission" else null
            "publicdomain" in url -> "Public domain"
            "creativecommons.org/licenses/" in url -> "CC " + url.substringAfter("/licenses/").trim('/').replace('/', ' ').uppercase()
            else -> url
        }
    }
}
