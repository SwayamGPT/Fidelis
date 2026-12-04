package com.fidelis.spotify

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URLEncoder

@Serializable data class Device(
    val id: String? = null,
    val is_active: Boolean = false,
    val is_restricted: Boolean = false,
    val name: String = "",
    val type: String = "",
)
@Serializable internal data class Devices(val devices: List<Device> = emptyList())
@Serializable data class ExternalUrls(val spotify: String? = null)
@Serializable data class Image(val url: String, val width: Int? = null, val height: Int? = null)
@Serializable data class ArtistRef(val name: String = "", val uri: String? = null)
@Serializable data class AlbumRef(val name: String = "", val uri: String? = null, val images: List<Image> = emptyList(), val external_urls: ExternalUrls = ExternalUrls())
@Serializable data class TrackObject(
    val uri: String = "",
    val name: String = "",
    val duration_ms: Long = 0,
    val artists: List<ArtistRef> = emptyList(),
    val album: AlbumRef? = null,
    val external_urls: ExternalUrls = ExternalUrls(),
    val type: String = "track",
)
@Serializable data class PlaybackState(
    val device: Device? = null,
    val is_playing: Boolean = false,
    val progress_ms: Long? = null,
    val item: TrackObject? = null,
    val currently_playing_type: String? = null,
)
@Serializable internal data class TrackPage(val items: List<TrackObject> = emptyList())
@Serializable internal data class SearchResponse(val tracks: TrackPage? = null)
@Serializable private data class TransferBody(val device_ids: List<String>, val play: Boolean)
@Serializable private data class PlayBody(val uris: List<String>? = null, val position_ms: Long? = null)

class WebApiException(val status: Int, val reason: String?, message: String) : RuntimeException(message) {
    val premiumRequired get() = status == 403 && (reason == "PREMIUM_REQUIRED" || reason == null)
}

/**
 * The Spotify Web API endpoints Fidelis uses: Connect playback control and live search.
 * Audio never passes through Fidelis. Development-mode limits (Feb 2026 migration guide):
 * search returns at most [SEARCH_LIMIT_MAX] items; batch endpoints are gone.
 */
class SpotifyWebApi(
    private val token: () -> String,
    private val http: HttpTransport = UrlConnectionTransport,
    private val apiBase: String = "https://api.spotify.com",
    private val maxRetries: Int = 3,
    private val sleeper: (Long) -> Unit = Thread::sleep,
) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = false }
    @Volatile var rateLimitedRetries = 0; private set

    private fun call(method: String, path: String, body: String? = null): HttpResult {
        var attempt = 0
        while (true) {
            val headers = buildMap {
                put("Authorization", "Bearer ${token()}")
                if (body != null) put("Content-Type", "application/json")
            }
            val r = http.send(method, apiBase + path, headers, body)
            if (r.status == 429 && attempt < maxRetries) {
                val wait = r.header("Retry-After")?.toLongOrNull()?.coerceIn(0, 60) ?: 1
                rateLimitedRetries++; attempt++
                sleeper(wait * 1000)
                continue
            }
            if (r.status !in 200..299) {
                val reason = Regex("\"reason\"\\s*:\\s*\"([A-Z_]+)\"").find(r.body)?.groupValues?.get(1)
                throw WebApiException(r.status, reason, "$method $path -> HTTP ${r.status}" + (reason?.let { " ($it)" } ?: ""))
            }
            return r
        }
    }

    private fun q(vararg p: Pair<String, String?>) = p.filter { it.second != null }
        .joinToString("&", prefix = "?") { (k, v) -> k + "=" + URLEncoder.encode(v, Charsets.UTF_8) }
        .let { if (it == "?") "" else it }

    fun devices(): List<Device> = json.decodeFromString(Devices.serializer(), call("GET", "/v1/me/player/devices").body).devices

    /** Null when nothing is playing on any device (HTTP 204). */
    fun playback(): PlaybackState? {
        val r = call("GET", "/v1/me/player")
        return if (r.status == 204 || r.body.isBlank()) null else json.decodeFromString(PlaybackState.serializer(), r.body)
    }

    fun transfer(deviceId: String, play: Boolean = false) =
        call("PUT", "/v1/me/player", json.encodeToString(TransferBody.serializer(), TransferBody(listOf(deviceId), play))).let { }

    fun play(deviceId: String? = null, uris: List<String>? = null) =
        call("PUT", "/v1/me/player/play" + q("device_id" to deviceId), if (uris != null) json.encodeToString(PlayBody.serializer(), PlayBody(uris)) else "{}").let { }

    fun pause(deviceId: String? = null) = call("PUT", "/v1/me/player/pause" + q("device_id" to deviceId)).let { }
    fun seek(positionMs: Long, deviceId: String? = null) = call("PUT", "/v1/me/player/seek" + q("position_ms" to positionMs.toString(), "device_id" to deviceId)).let { }
    fun next(deviceId: String? = null) = call("POST", "/v1/me/player/next" + q("device_id" to deviceId)).let { }
    fun previous(deviceId: String? = null) = call("POST", "/v1/me/player/previous" + q("device_id" to deviceId)).let { }

    /** One track (single-item endpoint; batch fetches are gone in development mode). */
    fun track(id: String): TrackObject = json.decodeFromString(TrackObject.serializer(), call("GET", "/v1/tracks/" + URLEncoder.encode(id, Charsets.UTF_8)).body)

    fun searchTracks(query: String, limit: Int = SEARCH_LIMIT_MAX): List<TrackObject> =
        json.decodeFromString(SearchResponse.serializer(),
            call("GET", "/v1/search" + q("q" to query, "type" to "track", "limit" to limit.coerceIn(1, SEARCH_LIMIT_MAX).toString())).body).tracks?.items.orEmpty()

    companion object {
        /** Development mode: "limit maximum | 50 | 10" (February 2026 migration guide). */
        const val SEARCH_LIMIT_MAX = 10
    }
}
