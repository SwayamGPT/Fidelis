package com.fidelis.acquisition

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Album covers from the Cover Art Archive, found through MusicBrainz. Plain HttpURLConnection,
 * so it runs on Android and the desktop. MusicBrainz asks for at most one request per second.
 */
class CoverArt(
    private val mbBase: String = "https://musicbrainz.org/ws/2",
    private val caaBase: String = "https://coverartarchive.org",
    private val userAgent: String = "Fidelis/1.0 ( https://github.com/SwayamGPT/Fidelis )",
    private val minIntervalMs: Long = 1100,
) {
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var lastMb = 0L

    @Serializable data class Credit(val name: String = "")
    @Serializable data class Group(val id: String, val score: Int = 0, val title: String = "", @SerialName("artist-credit") val credit: List<Credit> = emptyList())
    @Serializable data class GroupSearch(@SerialName("release-groups") val groups: List<Group> = emptyList())

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 8_000; readTimeout = 15_000; instanceFollowRedirects = true
        setRequestProperty("User-Agent", userAgent)
    }

    @Synchronized private fun mbGet(path: String): String? {
        val wait = lastMb + minIntervalMs - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        lastMb = System.currentTimeMillis()
        val c = open(mbBase + path).apply { setRequestProperty("Accept", "application/json") }
        return try { if (c.responseCode == 200) c.inputStream.bufferedReader().use { it.readText() } else null } finally { c.disconnect() }
    }

    /** Image bytes, or null when there is no art (404) or the network fails. Follows CAA's redirect to archive.org. */
    fun image(url: String, maxBytes: Int = 8 shl 20): ByteArray? = runCatching {
        var c = open(url)
        // HttpURLConnection does not follow redirects that change host+protocol pairs it dislikes; do it by hand.
        repeat(4) {
            val code = c.responseCode
            if (code in 301..308) { val loc = c.getHeaderField("Location") ?: return null; c.disconnect(); c = open(URL(URL(url), loc).toString()) } else return@repeat
        }
        try {
            if (c.responseCode != 200) null
            else c.inputStream.use { input -> input.readNBytes(maxBytes + 1).takeIf { it.size in 1..maxBytes } }
        } finally { c.disconnect() }
    }.getOrNull()

    private fun norm(s: String) = Ranking.normalize(s)

    /** The MusicBrainz release group (album) for an artist and album name, when the match is clear. */
    fun releaseGroup(artist: String, album: String): String? = runCatching {
        val q = "releasegroup:\"${lucene(album)}\" AND artist:\"${lucene(artist)}\""
        val body = mbGet("/release-group/?fmt=json&limit=5&query=" + URLEncoder.encode(q, Charsets.UTF_8)) ?: return null
        val groups = json.decodeFromString(GroupSearch.serializer(), body).groups
        groups.firstOrNull { g ->
            g.score >= 85 && norm(g.title) == norm(album) && g.credit.any { norm(it.name) == norm(artist) || norm(artist).contains(norm(it.name)) }
        }?.id ?: groups.firstOrNull { it.score >= 95 }?.id
    }.getOrNull()

    fun releaseFrontUrl(releaseMbid: String, size: Int = 500) = "$caaBase/release/$releaseMbid/front-$size"
    fun groupFrontUrl(groupMbid: String, size: Int = 250) = "$caaBase/release-group/$groupMbid/front-$size"

    /** A front cover for an import: the identified release first, else the album by name. */
    fun frontFor(releaseMbid: String?, artist: String?, album: String?, size: Int = 500): ByteArray? =
        releaseMbid?.let { image(releaseFrontUrl(it, size)) }
            ?: if (artist != null && album != null) releaseGroup(artist, album)?.let { image(groupFrontUrl(it, size)) } else null

    private fun lucene(s: String) = s.replace(Regex("([+\\-!(){}\\[\\]^\"~*?:\\\\/]|&&|\\|\\|)"), "\\\\$1")
}

/**
 * Thumbnails for Soulseek search results and the downloads list: artist + album → a Cover Art
 * Archive URL, cached in memory and in [cacheFile] so each album is looked up once.
 */
class AlbumArtLookup(private val art: CoverArt = CoverArt(), private val cacheFile: File? = null) {
    private val none = ""
    private val cache = ConcurrentHashMap<String, String>()

    init {
        runCatching { cacheFile?.takeIf { it.isFile }?.readLines()?.forEach { l -> l.split('\t', limit = 2).takeIf { it.size == 2 }?.let { cache[it[0]] = it[1] } } }
    }

    private fun key(artist: String, album: String) = Ranking.normalize("$artist|$album")

    /** Cached answer, without a network call: null = unknown, "" = no art. */
    fun cached(artist: String, album: String): String? = cache[key(artist, album)]

    /** Blocking (call off the UI thread): the 250-px cover URL, or null when there is none. */
    fun thumbnailUrl(artist: String, album: String): String? {
        val k = key(artist, album)
        cache[k]?.let { return it.ifEmpty { null } }
        val url = art.releaseGroup(artist, album)?.let { art.groupFrontUrl(it, 250) } ?: none
        cache[k] = url
        runCatching { cacheFile?.appendText("$k\t$url\n") }
        return url.ifEmpty { null }
    }

    fun image(url: String): ByteArray? = art.image(url)
}
