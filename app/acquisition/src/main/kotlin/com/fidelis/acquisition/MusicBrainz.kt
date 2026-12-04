package com.fidelis.acquisition

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The identity of what is being acquired. Comes from MusicBrainz, never from Spotify data. */
@Serializable
data class Identity(
    val recordingId: String? = null,
    val title: String,
    val artist: String,
    val artistId: String? = null,
    val lengthMs: Long? = null,
    val album: String? = null,
    val albumArtist: String? = null,
    val releaseId: String? = null,
    val releaseTrackId: String? = null,
    val trackNumber: Int? = null,
    val trackCount: Int? = null,
    val disc: Int? = null,
    val date: String? = null,
    val isrc: String? = null,
    /** 0..1: how sure we are this is the recording the user meant. */
    val confidence: Double,
    val source: String,
)

fun interface IdentityResolver {
    /** Looks up [mbid] if given; otherwise searches by artist and title. Null = nothing trustworthy. */
    fun resolve(artist: String, title: String, durationMs: Long?, mbid: String?): Identity?
}

/** MusicBrainz web service v2 (JSON). Respects the 1 request/second rule and sends an identifying User-Agent. */
class MusicBrainzClient(
    private val base: String = "https://musicbrainz.org/ws/2",
    private val userAgent: String = "Fidelis/1.0 ( https://github.com/SwayamGPT/Fidelis )",
    private val minIntervalMs: Long = 1100,
) : IdentityResolver {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val json = Json { ignoreUnknownKeys = true }
    private var last = 0L

    @Serializable data class ArtistCredit(val name: String, val joinphrase: String = "", val artist: Artist? = null)
    @Serializable data class Artist(val id: String, val name: String)
    @Serializable data class Track(val id: String? = null, val number: String? = null, val position: Int? = null, val title: String? = null)
    @Serializable data class Media(val position: Int? = null, @SerialName("track-count") val trackCount: Int? = null, val track: List<Track> = emptyList(), val tracks: List<Track> = emptyList())
    @Serializable data class ReleaseGroup(@SerialName("primary-type") val primaryType: String? = null, @SerialName("secondary-types") val secondaryTypes: List<String> = emptyList())
    @Serializable data class Release(
        val id: String, val title: String, val status: String? = null, val date: String? = null,
        @SerialName("artist-credit") val artistCredit: List<ArtistCredit> = emptyList(),
        val media: List<Media> = emptyList(),
        @SerialName("release-group") val releaseGroup: ReleaseGroup? = null,
    )
    @Serializable data class Recording(
        val id: String, val title: String, val length: Long? = null, val score: Int? = null, val disambiguation: String? = null,
        @SerialName("artist-credit") val artistCredit: List<ArtistCredit> = emptyList(),
        val releases: List<Release> = emptyList(),
        val isrcs: List<String> = emptyList(),
    )
    @Serializable data class RecordingSearch(val recordings: List<Recording> = emptyList())

    @Synchronized private fun get(path: String): String? {
        val wait = last + minIntervalMs - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        last = System.currentTimeMillis()
        val req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20))
            .header("User-Agent", userAgent).header("Accept", "application/json").GET().build()
        val r = http.send(req, HttpResponse.BodyHandlers.ofString())
        return when (r.statusCode()) {
            200 -> r.body()
            404 -> null
            503 -> { Thread.sleep(2000); null } // rate limited: caller retries later
            else -> error("MusicBrainz HTTP ${r.statusCode()}")
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
    private fun luceneEscape(s: String) = s.replace(Regex("([+\\-!(){}\\[\\]^\"~*?:\\\\/]|&&|\\|\\|)"), "\\\\$1")

    override fun resolve(artist: String, title: String, durationMs: Long?, mbid: String?): Identity? {
        if (mbid != null) {
            val body = get("/recording/${enc(mbid)}?inc=artist-credits+releases+media+isrcs&fmt=json") ?: return null
            return toIdentity(json.decodeFromString(Recording.serializer(), body), 1.0)
        }
        val q = "recording:\"${luceneEscape(title)}\" AND artist:\"${luceneEscape(artist)}\""
        val body = get("/recording?query=${enc(q)}&limit=10&fmt=json") ?: return null
        val recs = json.decodeFromString(RecordingSearch.serializer(), body).recordings
        return pick(recs, artist, title, durationMs)
    }

    /** Picks a studio recording whose title/artist match and whose length agrees; null when unsure. */
    fun pick(recs: List<Recording>, artist: String, title: String, durationMs: Long?): Identity? {
        val a = Ranking.normalize(artist); val t = Ranking.normalize(title)
        val good = recs.filter { r ->
            (r.score ?: 0) >= 85 &&
                Ranking.normalize(r.title) == t &&
                Ranking.normalize(r.artistCredit.joinToString("") { it.name + it.joinphrase }).contains(a) &&
                r.disambiguation.isNullOrBlank() // "live", "demo", "remix" versions carry a disambiguation
        }
        val timed = if (durationMs != null) good.filter { it.length == null || kotlin.math.abs(it.length - durationMs) <= 3000 } else good
        val best = timed.maxByOrNull { (it.score ?: 0) * 10 + it.releases.count { r -> r.status == "Official" } } ?: return null
        val conf = when {
            durationMs != null && best.length != null -> 0.9
            timed.size == 1 -> 0.8
            else -> 0.7
        }
        return toIdentity(best, conf)
    }

    private fun toIdentity(r: Recording, confidence: Double): Identity {
        // Prefer an official album release; otherwise any release.
        val rel = r.releases.sortedWith(compareBy(
            { if (it.status == "Official") 0 else 1 },
            { if (it.releaseGroup?.primaryType == "Album" && it.releaseGroup.secondaryTypes.isEmpty()) 0 else 1 },
            { it.date ?: "9999" },
        )).firstOrNull()
        val medium = rel?.media?.firstOrNull()
        val track = medium?.let { it.track.firstOrNull() ?: it.tracks.firstOrNull() }
        return Identity(
            recordingId = r.id,
            title = r.title,
            artist = r.artistCredit.joinToString("") { it.name + it.joinphrase }.ifBlank { "Unknown artist" },
            artistId = r.artistCredit.firstOrNull()?.artist?.id,
            lengthMs = r.length,
            album = rel?.title,
            albumArtist = rel?.artistCredit?.joinToString("") { it.name + it.joinphrase }?.ifBlank { null },
            releaseId = rel?.id,
            releaseTrackId = track?.id,
            trackNumber = track?.number?.toIntOrNull() ?: track?.position,
            trackCount = medium?.trackCount,
            disc = medium?.position,
            date = rel?.date,
            isrc = r.isrcs.firstOrNull(),
            confidence = confidence,
            source = "musicbrainz",
        )
    }
}
