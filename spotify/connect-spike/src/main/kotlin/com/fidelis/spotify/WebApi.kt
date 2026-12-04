package com.fidelis.spotify

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Serializable
data class Device(
    val id: String? = null,
    val is_active: Boolean = false,
    val is_restricted: Boolean = false,
    val name: String = "",
    val type: String = "",
    val volume_percent: Int? = null,
)

@Serializable
data class Devices(val devices: List<Device> = emptyList())

@Serializable
data class Artist(val name: String = "")

@Serializable
data class Item(val uri: String = "", val name: String = "", val duration_ms: Long = 0, val artists: List<Artist> = emptyList())

@Serializable
data class PlaybackState(
    val device: Device? = null,
    val is_playing: Boolean = false,
    val progress_ms: Long? = null,
    val item: Item? = null,
)

@Serializable
private data class TransferBody(val device_ids: List<String>, val play: Boolean)

@Serializable
private data class PlayBody(val uris: List<String>? = null, val position_ms: Long? = null)

class WebApiException(val status: Int, message: String) : RuntimeException(message)

/**
 * Spotify Web API player endpoints. Fidelis only *controls* Spotify (Connect); audio never passes
 * through Fidelis. [token] supplies a fresh access token per call (refreshing as needed).
 */
class SpotifyWebApi(
    private val token: () -> String,
    private val apiBase: String = "https://api.spotify.com",
    private val maxRetries: Int = 3,
    private val sleeper: (Long) -> Unit = Thread::sleep,
) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = false }
    var rateLimitedRetries = 0; private set

    private fun call(method: String, path: String, body: String? = null): HttpResponse<String> {
        var attempt = 0
        while (true) {
            val b = HttpRequest.newBuilder(URI.create(apiBase + path)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer ${token()}")
            if (body != null) b.header("Content-Type", "application/json")
            val req = b.method(method, if (body != null) HttpRequest.BodyPublishers.ofString(body) else HttpRequest.BodyPublishers.noBody()).build()
            val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
            if (resp.statusCode() == 429 && attempt < maxRetries) {
                val wait = resp.headers().firstValue("Retry-After").map { it.toLongOrNull() ?: 1 }.orElse(1).coerceIn(0, 60)
                rateLimitedRetries++; attempt++
                sleeper(wait * 1000)
                continue
            }
            if (resp.statusCode() !in 200..299) {
                throw WebApiException(resp.statusCode(), "$method $path -> HTTP ${resp.statusCode()}: ${resp.body().take(200)}")
            }
            return resp
        }
    }

    private fun q(vararg p: Pair<String, String?>) = p.filter { it.second != null }
        .joinToString("&", prefix = "?") { (k, v) -> k + "=" + URLEncoder.encode(v, Charsets.UTF_8) }
        .let { if (it == "?") "" else it }

    fun devices(): List<Device> = json.decodeFromString<Devices>(call("GET", "/v1/me/player/devices").body()).devices

    /** Null when nothing is playing on any device (HTTP 204). */
    fun playback(): PlaybackState? {
        val r = call("GET", "/v1/me/player")
        return if (r.statusCode() == 204 || r.body().isBlank()) null else json.decodeFromString(r.body())
    }

    fun transfer(deviceId: String, play: Boolean = false) {
        call("PUT", "/v1/me/player", json.encodeToString(TransferBody(listOf(deviceId), play)))
    }

    fun play(deviceId: String? = null, uris: List<String>? = null) {
        call("PUT", "/v1/me/player/play" + q("device_id" to deviceId), if (uris != null) json.encodeToString(PlayBody(uris)) else "{}")
    }

    fun pause(deviceId: String? = null) { call("PUT", "/v1/me/player/pause" + q("device_id" to deviceId)) }

    fun seek(positionMs: Long, deviceId: String? = null) {
        call("PUT", "/v1/me/player/seek" + q("position_ms" to positionMs.toString(), "device_id" to deviceId))
    }
}
