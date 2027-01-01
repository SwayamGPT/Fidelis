package com.fidelis.torrent.discovery

import com.fidelis.torrent.TorrentSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress

/**
 * "Import from Prowlarr": reads the indexers of a Prowlarr the user runs (`GET /api/v1/indexer`, API key in the
 * `X-Api-Key` header) and turns each enabled torrent indexer that carries music into a Torznab indexer
 * (`<base>/<id>/api`, the same key). Fidelis only talks Torznab to them afterwards; it holds no indexer of its own.
 */
class ProwlarrImport(
    private val baseUrl: String,
    private val apiKey: String,
    private val insecureHttpConfirmed: Boolean = false,
    resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
) {
    private val base: HttpUrl = runCatching { baseUrl.trim().trimEnd('/').toHttpUrl() }
        .getOrElse { throw TorznabException("not an http(s) address", TorznabException.Kind.CONFIG) }
    private val local = runCatching { resolver(base.host).all { AddressPolicy.classify(it) != AddressPolicy.Class.PUBLIC } }.getOrDefault(false)
    private val http = SafeHttp(base.host, local, resolver)

    init {
        if (apiKey.isBlank()) throw TorznabException("Prowlarr needs its API key (Settings → General)", TorznabException.Kind.CONFIG)
        if (base.scheme == "http" && !local && !insecureHttpConfirmed)
            throw TorznabException("a remote Prowlarr over plain HTTP would send its API key unencrypted: use HTTPS (or confirm)", TorznabException.Kind.CONFIG)
    }

    /** One of Prowlarr's indexers, and whether it is imported. */
    data class Found(val id: Int, val name: String, val skipped: String?)

    data class Result(val indexers: List<TorrentSettings.Indexer>, val found: List<Found>) {
        /** What happened, in words: "Added 3 indexers; skipped 2 (1 usenet, 1 without music)." */
        fun summary(added: Int): String {
            val skipped = found.mapNotNull { it.skipped }.groupingBy { it }.eachCount()
            val s = if (skipped.isEmpty()) "" else "; skipped " + skipped.entries.joinToString(", ") { (why, n) -> "$n $why" }
            return (if (added == 1) "Added 1 indexer" else "Added $added indexers") + s + "."
        }
    }

    /**
     * Prowlarr's indexers as Torznab indexers, each with [keyRef] (the key is stored once by the app). Those whose
     * URL is already in [existing] are reported, not repeated.
     */
    fun read(keyRef: String?, existing: List<TorrentSettings.Indexer> = emptyList()): Result {
        val url = base.newBuilder().addPathSegments("api/v1/indexer").build()
        val r = try { http.get(url, LIST_LIMIT, headers = mapOf("X-Api-Key" to apiKey, "Accept" to "application/json")) }
            catch (e: java.io.IOException) { throw TorznabException(com.fidelis.torrent.SearchErrors.describe(e), TorznabException.Kind.NETWORK).apply { initCause(e) } }
        if (r.code == 401 || r.code == 403) throw TorznabException("Prowlarr refused the API key", TorznabException.Kind.AUTH)
        if (r.code == 404) throw TorznabException("no Prowlarr API at this address (is it Prowlarr, and the right port?)", TorznabException.Kind.UNSUPPORTED)
        if (r.code !in 200..299) throw TorznabException("Prowlarr answered HTTP ${r.code}", TorznabException.Kind.NETWORK)
        val list = try { json.parseToJsonElement(r.body.toString(Charsets.UTF_8)) as? JsonArray }
            catch (e: Exception) { null } ?: throw TorznabException("Prowlarr's answer was not an indexer list", TorznabException.Kind.BAD_RESPONSE)
        val have = existing.map { it.url.trimEnd('/') }.toSet()
        val found = ArrayList<Found>(); val out = ArrayList<TorrentSettings.Indexer>()
        for (e in list.take(MAX_INDEXERS)) {
            val o = e as? JsonObject ?: continue
            val id = o["id"]?.jsonPrimitive?.intOrNull ?: continue
            val name = o["name"]?.jsonPrimitive?.content?.take(80)?.ifBlank { null } ?: "Indexer $id"
            val torznab = base.newBuilder().addPathSegment(id.toString()).addPathSegment("api").build().toString()
            val why = when {
                o["enable"]?.jsonPrimitive?.booleanOrNull == false -> "disabled"
                o["protocol"]?.jsonPrimitive?.content?.lowercase() != "torrent" -> "not BitTorrent"
                !carriesMusic(o) -> "without music"
                torznab.trimEnd('/') in have -> "already added"
                else -> null
            }
            found += Found(id, name, why)
            if (why == null) out += TorrentSettings.Indexer("Prowlarr · $name", torznab, keyRef, insecureHttpConfirmed && base.scheme == "http" && !local)
        }
        return Result(out, found)
    }

    /** Audio categories are 3000–3999 in Newznab/Torznab (and Prowlarr's capabilities). */
    private fun carriesMusic(o: JsonObject): Boolean {
        val cats = (o["capabilities"] as? JsonObject)?.get("categories") as? JsonArray ?: return false
        fun audio(c: JsonObject): Boolean = c["id"]?.jsonPrimitive?.intOrNull?.let { it in 3000..3999 } == true ||
            ((c["subCategories"] as? JsonArray)?.any { (it as? JsonObject)?.let(::audio) == true } == true)
        return cats.any { (it as? JsonObject)?.let(::audio) == true }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private const val LIST_LIMIT = 4 * 1024 * 1024
        private const val MAX_INDEXERS = 500
    }
}
