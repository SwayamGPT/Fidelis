package com.fidelis.torrent.discovery

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress

/** One user-configured Torznab endpoint (e.g. a local Jackett or Prowlarr). Never bundled. */
data class TorznabConfig(
    val name: String,
    val url: String,
    /** Stored by the app with DPAPI / the Android Keystore; only passed in here. */
    val apiKey: String?,
    /** The user confirmed a plain-HTTP remote endpoint with a key (shown with a warning). */
    val insecureHttpConfirmed: Boolean = false,
) {
    companion object {
        private val LOCAL = Regex("""^http://(localhost|127\.|10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|\[::1]|\[f[cd])""", RegexOption.IGNORE_CASE)
        /**
         * What the settings form asks about before saving: a plain-HTTP address that is not on this network, so a key
         * would cross the internet unencrypted. (The client checks the resolved addresses again when it connects.)
         */
        fun remotePlainHttp(url: String): Boolean = url.trim().startsWith("http://", ignoreCase = true) && !LOCAL.containsMatchIn(url.trim())

        /**
         * What is probably wrong with an indexer address, in words, or null when it looks like a Torznab feed.
         * The common mistake is a Prowlarr or Jackett server address (http://192.168.1.10) instead of one
         * indexer's feed (http://192.168.1.10:9696/1/api).
         */
        fun addressHint(url: String): String? {
            val u = url.trim().toHttpUrlOrNull() ?: return null
            val noPath = u.encodedPath.trim('/').isEmpty()
            val defaultPort = u.port == 80 || u.port == 443
            return when {
                noPath && defaultPort -> "This is a server address, not an indexer's feed. For Prowlarr use Import from Prowlarr with http://${u.host}:9696; for Jackett copy an indexer's Torznab feed link (port 9117)."
                noPath -> "This is a server address, not an indexer's feed. For Prowlarr use Import from Prowlarr with this address; for Jackett copy an indexer's Torznab feed link."
                else -> null
            }
        }
    }
}

class TorznabException(message: String, val kind: Kind, val magnet: String? = null) : Exception(message) {
    enum class Kind { CONFIG, NETWORK, AUTH, UNSUPPORTED, BAD_RESPONSE }
}

/**
 * Torznab: `t=caps` first; music search when the indexer offers it, else `t=search&q=`; no
 * hard-coded categories. Every field, URL, magnet and file name is untrusted.
 */
class TorznabSource(
    private val config: TorznabConfig,
    resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val fetchFiles: Boolean = true,
) : DiscoverySource, TorrentFetcher {
    private val base: HttpUrl = runCatching { config.url.toHttpUrl() }.getOrElse { throw TorznabException("not an http(s) URL", TorznabException.Kind.CONFIG) }
    /** Whether the configured host itself resolves to a local address (then it may stay local). */
    private val configuredLocal: Boolean = runCatching { resolver(base.host).all { AddressPolicy.classify(it) != AddressPolicy.Class.PUBLIC } }.getOrDefault(false)
    private val http = SafeHttp(base.host, configuredLocal, resolver)

    override val id = "torznab:${base.host}${base.encodedPath}"
    override val displayName = config.name

    init {
        // A remote indexer with a key must use HTTPS, unless the user explicitly confirmed it.
        if (base.scheme == "http" && config.apiKey != null && !configuredLocal && !config.insecureHttpConfirmed)
            throw TorznabException("a remote indexer with an API key must use HTTPS (or be confirmed)", TorznabException.Kind.CONFIG)
    }

    private fun api(vararg params: Pair<String, String?>): HttpUrl {
        val b = base.newBuilder()
        if (!base.encodedPath.trimEnd('/').endsWith("/api")) b.addPathSegment("api")
        params.forEach { (k, v) -> if (v != null) b.addQueryParameter(k, v) }
        config.apiKey?.let { b.addQueryParameter("apikey", it) }
        return b.build()
    }

    private fun fetchXml(url: HttpUrl): String {
        val r = try { http.get(url, PAGE_LIMIT) } catch (e: java.io.IOException) {
            throw TorznabException(com.fidelis.torrent.SearchErrors.describe(e), TorznabException.Kind.NETWORK).apply { initCause(e) }
        }
        if (r.code == 401 || r.code == 403) throw TorznabException("authentication failed", TorznabException.Kind.AUTH)
        if (r.code !in 200..299) throw TorznabException("indexer answered HTTP ${r.code}", TorznabException.Kind.NETWORK)
        val text = r.body.toString(Charsets.UTF_8)
        // Torznab errors: <error code="100" description="Incorrect user credentials"/>
        var err: Pair<Int, String>? = null
        try { SafeXml(text).read { e -> if (e is SafeXml.Event.Start && e.name == "error") err = (e.attrs["code"]?.toIntOrNull() ?: 0) to (e.attrs["description"] ?: "") } }
        catch (e: SafeXml.XmlRejected) { throw TorznabException("unacceptable response: ${e.message}", TorznabException.Kind.BAD_RESPONSE) }
        err?.let { (code, desc) ->
            throw TorznabException(SafeHttp.redact(desc.ifEmpty { "indexer error $code" }), if (code in 100..199) TorznabException.Kind.AUTH else if (code in 200..299) TorznabException.Kind.UNSUPPORTED else TorznabException.Kind.BAD_RESPONSE)
        }
        return text
    }

    @Volatile private var caps: DiscoveryCaps? = null

    override suspend fun capabilities(): DiscoveryCaps = caps ?: parseCaps(fetchXml(api("t" to "caps"))).also { caps = it }

    /** The "Test" button: connectivity, authentication and capabilities. */
    suspend fun test(): Result<DiscoveryCaps> = runCatching { caps = null; capabilities() }

    override fun search(query: MusicQuery): Flow<DiscoveryResult> = flow {
        val c = capabilities()
        val url = if (c.musicSearch) api("t" to "music",
            "artist" to query.artist?.takeIf { "artist" in c.musicParams },
            "album" to query.album?.takeIf { "album" in c.musicParams },
            "q" to (query.text ?: if ("artist" !in c.musicParams) query.free else null))
        else api("t" to "search", "q" to query.free)
        for (item in parseItems(fetchXml(url))) {
            val cat = RelevanceFilter.category(item.categories, c.audioCategories)
            var files = item.files
            var decision = RelevanceFilter.decide(cat, files)
            if (decision == RelevanceFilter.Decision.NEEDS_FILES && fetchFiles && item.torrentUrl != null) {
                // A link that answers with a magnet gives no file list before its metadata arrives: not provably music.
                files = runCatching { (fetch(item.torrentUrl) as? Fetched.Torrent)?.let { TorrentFiles.list(it.bytes) } }.getOrNull()
                decision = if (files == null) RelevanceFilter.Decision.DROP else RelevanceFilter.decide(cat, files)
            }
            if (decision != RelevanceFilter.Decision.KEEP) continue
            emit(DiscoveryResult(item.title, item.magnet, item.torrentUrl, item.size, item.seeders, item.peers, item.categories, files,
                if (cat == RelevanceFilter.Category.AUDIO) Relevance.AUDIO else Relevance.UNKNOWN_WITH_AUDIO_FILES,
                Provenance(config.name, item.guid, item.infoHash)))
        }
    }.flowOn(Dispatchers.IO)

    /** A result's download: Prowlarr may answer the link with a redirect to a magnet; that is returned, checked. */
    override fun fetch(url: String): Fetched = try { Fetched.Torrent(fetchTorrent(url)) } catch (e: TorznabException) {
        val m = e.magnet ?: throw e
        if (Magnet.parse(m) == null) throw TorznabException("the indexer answered with an unusable magnet link", TorznabException.Kind.BAD_RESPONSE)
        Fetched.Magnet(m)
    }

    /** Downloads a result's `.torrent` (2 MB cap) through the same safe client. */
    override fun fetchTorrent(url: String): ByteArray {
        val u = runCatching { url.toHttpUrl() }.getOrElse { throw TorznabException("not an http(s) link", TorznabException.Kind.BAD_RESPONSE) }
        val r = try { http.get(u, TORRENT_LIMIT) }
            catch (e: SafeHttp.MagnetRedirect) { throw TorznabException("the indexer answered with a magnet link", TorznabException.Kind.UNSUPPORTED, magnet = e.uri) }
            catch (e: java.io.IOException) { throw TorznabException(com.fidelis.torrent.SearchErrors.describe(e), TorznabException.Kind.NETWORK).apply { initCause(e) } }
        if (r.code == 404 || r.code == 410) throw TorznabException("the link has expired", TorznabException.Kind.NETWORK)
        if (r.code !in 200..299) throw TorznabException("HTTP ${r.code}", TorznabException.Kind.NETWORK)
        return r.body
    }

    data class Item(val title: String, val guid: String?, val torrentUrl: String?, val magnet: String?, val size: Long?, val seeders: Int?, val peers: Int?,
                    val categories: Set<Int>, val infoHash: String?, val files: List<String>?)

    companion object {
        const val PAGE_LIMIT = 5 * 1024 * 1024
        const val TORRENT_LIMIT = 2 * 1024 * 1024
        const val MAX_ITEMS = 1000

        fun parseCaps(xml: String): DiscoveryCaps {
            var music = false; var params = emptySet<String>(); var max: Int? = null
            val audio = HashSet<Int>()
            var inAudio = false
            try {
                SafeXml(xml).read { e ->
                    when (e) {
                        is SafeXml.Event.Start -> when (e.name) {
                            "music-search", "audio-search" -> if (e.attrs["available"] == "yes") { music = true; params = params + (e.attrs["supportedParams"] ?: "q").split(',').map { it.trim() } }
                            "limits" -> max = e.attrs["max"]?.toIntOrNull()
                            "category" -> { val id = e.attrs["id"]?.toIntOrNull(); inAudio = id != null && id in 3000..3999; if (inAudio) audio += id!! }
                            "subcat" -> if (inAudio) e.attrs["id"]?.toIntOrNull()?.let { audio += it }
                        }
                        is SafeXml.Event.End -> if (e.name == "category") inAudio = false
                        else -> {}
                    }
                }
            } catch (x: SafeXml.XmlRejected) { throw TorznabException("unacceptable caps: ${x.message}", TorznabException.Kind.BAD_RESPONSE) }
            return DiscoveryCaps(music, params, audio, max)
        }

        fun parseItems(xml: String): List<Item> {
            val items = ArrayList<Item>()
            var cur: MutableMap<String, Any?>? = null
            var field: String? = null
            try {
                SafeXml(xml).read { e ->
                    when (e) {
                        is SafeXml.Event.Start -> when {
                            e.name == "item" -> { if (items.size >= MAX_ITEMS) throw SafeXml.XmlRejected("more than $MAX_ITEMS items"); cur = mutableMapOf("cats" to mutableSetOf<Int>()) }
                            cur == null -> {}
                            e.name == "enclosure" -> cur!!["enclosure"] = e.attrs["url"]
                            e.name.endsWith(":attr") || e.name == "attr" -> {
                                val n = e.attrs["name"]; val v = e.attrs["value"]
                                if (n == "category") v?.toIntOrNull()?.let { @Suppress("UNCHECKED_CAST") (cur!!["cats"] as MutableSet<Int>) += it }
                                else if (n != null) cur!!["attr:$n"] = v
                            }
                            else -> field = e.name
                        }
                        is SafeXml.Event.Text -> { val c = cur; val f = field; if (c != null && f != null) {
                            if (f == "category") e.text.trim().toIntOrNull()?.let { @Suppress("UNCHECKED_CAST") (c["cats"] as MutableSet<Int>) += it }
                            else c[f] = ((c[f] as? String) ?: "") + e.text
                        } }
                        is SafeXml.Event.End -> {
                            if (e.name == "item") cur?.let { items += toItem(it) }.also { cur = null }
                            field = null
                        }
                    }
                }
            } catch (x: SafeXml.XmlRejected) { throw TorznabException("unacceptable results: ${x.message}", TorznabException.Kind.BAD_RESPONSE) }
            return items
        }

        @Suppress("UNCHECKED_CAST")
        private fun toItem(m: Map<String, Any?>): Item {
            fun s(k: String) = (m[k] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val link = s("enclosure") ?: s("link")
            val magnet = s("attr:magneturl") ?: link?.takeIf { it.startsWith("magnet:") }
            val torrentUrl = link?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            return Item(
                title = s("title") ?: "(untitled)", guid = s("guid"), torrentUrl = torrentUrl,
                magnet = magnet?.takeIf { Magnet.parse(it) != null },
                size = s("size")?.toLongOrNull() ?: s("attr:size")?.toLongOrNull(),
                seeders = s("attr:seeders")?.toIntOrNull(), peers = s("attr:peers")?.toIntOrNull(),
                categories = m["cats"] as Set<Int>, infoHash = s("attr:infohash")?.lowercase()?.takeIf { Regex("[0-9a-f]{40}").matches(it) },
                files = null,
            )
        }
    }
}

/** Magnet links: only BitTorrent info-hashes (v1 hex or base32, v2 multihash) are accepted. */
object Magnet {
    data class Parsed(val infoHash: String, val name: String?)
    fun parse(s: String): Parsed? {
        if (!s.startsWith("magnet:?") || s.length > 8192) return null
        val params = s.removePrefix("magnet:?").split('&').mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to java.net.URLDecoder.decode(it[1], "UTF-8") } }
        val xt = params.firstOrNull { it.first == "xt" && (it.second.startsWith("urn:btih:") || it.second.startsWith("urn:btmh:")) }?.second ?: return null
        val h = xt.substringAfterLast(':')
        val ok = Regex("[0-9a-fA-F]{40}").matches(h) || Regex("[A-Za-z2-7]{32}").matches(h) || (xt.startsWith("urn:btmh:") && Regex("1220[0-9a-fA-F]{64}").matches(h))
        return if (ok) Parsed(h.lowercase(), params.firstOrNull { it.first == "dn" }?.second) else null
    }
}

/** Manual input: a pasted magnet or an opened `.torrent` file. */
object ManualSource {
    sealed interface Input { data class MagnetLink(val uri: String, val parsed: Magnet.Parsed) : Input; data class TorrentFile(val bytes: ByteArray, val files: List<String>) : Input }

    fun magnet(text: String): Input = Magnet.parse(text.trim())?.let { Input.MagnetLink(text.trim(), it) } ?: throw IllegalArgumentException("not a BitTorrent magnet link")

    fun torrent(bytes: ByteArray): Input {
        val files = TorrentFiles.list(bytes)
        if (!RelevanceFilter.hasAudio(files)) throw IllegalArgumentException("this torrent has no audio files")
        return Input.TorrentFile(bytes, files)
    }
}
