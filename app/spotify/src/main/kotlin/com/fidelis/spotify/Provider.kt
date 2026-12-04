package com.fidelis.spotify

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** What a streaming backend can do. Spotify audio never enters the Fidelis audio engine. */
data class StreamingCapabilities(
    val backend: String,
    val controlsPlayback: Boolean,
    val canSeek: Boolean,
    val canSearch: Boolean,
    val requiresPremium: Boolean = true,
    val audioPassesThroughFidelis: Boolean = false,
)

/**
 * A Spotify item as shown while it plays. Held in memory only (Terms IV.3): it carries what
 * Policy II.4/II.5 require on screen: cover art, metadata, attribution and a link back.
 */
data class SpotifyItem(
    val uri: String,
    val title: String,
    val artists: List<String>,
    val album: String,
    val coverUrl: String?,
    val durationMs: Long,
    /** Link back to the item on Spotify. */
    val link: String,
) {
    val attribution: String get() = "Content supplied and made available by Spotify"

    companion object {
        fun from(t: TrackObject) = SpotifyItem(
            t.uri, t.name, t.artists.map { it.name }, t.album?.name.orEmpty(),
            t.album?.images?.sortedByDescending { it.width ?: 0 }?.firstOrNull()?.url, t.duration_ms,
            t.external_urls.spotify ?: t.album?.external_urls?.spotify ?: openUrl(t.uri),
        )

        /** spotify:track:ID -> https://open.spotify.com/track/ID */
        fun openUrl(uri: String): String {
            val p = uri.split(':')
            return if (p.size == 3 && p[0] == "spotify") "https://open.spotify.com/${p[1]}/${p[2]}" else "https://open.spotify.com"
        }
    }
}

data class StreamingState(
    val connected: Boolean = false,
    val playing: Boolean = false,
    val item: SpotifyItem? = null,
    val positionMs: Long = 0,
    val device: String? = null,
    val error: String? = null,
)

interface StreamingProvider : AutoCloseable {
    val capabilities: StreamingCapabilities
    val state: StateFlow<StreamingState>
    fun play(uri: String)
    fun pause()
    fun resume()
    fun seek(ms: Long)
    fun next()
    fun previous()
    /** Re-reads the player state now. */
    fun refresh()
    /** Pauses, then returns true only once Spotify reports it is not playing (false after [timeoutMs]). */
    fun pauseAndConfirm(timeoutMs: Long = 8000): Boolean
}

/** In-memory cache with a short lifetime: Spotify metadata is never persisted (Terms IV.3.2). */
class TtlCache<K, V>(private val ttlMs: Long = 10 * 60_000, private val max: Int = 200, private val clock: () -> Long = System::currentTimeMillis) {
    private val map = object : LinkedHashMap<K, Pair<Long, V>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Pair<Long, V>>?) = size > max
    }
    @Synchronized fun get(k: K): V? = map[k]?.let { (at, v) -> if (clock() - at > ttlMs) { map.remove(k); null } else v }
    @Synchronized fun put(k: K, v: V) { map[k] = clock() to v }
    @Synchronized fun clear() = map.clear()
    @Synchronized fun size() = map.size
}

/**
 * Spotify Connect over the Web API: controls a Spotify app (desktop or phone) that plays the audio.
 * [pickDevice] chooses where playback starts when no device is active (e.g. "Computer" on desktop).
 */
class ConnectProvider(
    private val api: SpotifyWebApi,
    private val pickDevice: (List<Device>) -> Device?,
    private val pollMs: Long = 1000,
    private val confirmPollMs: Long = 300,
) : StreamingProvider {
    override val capabilities = StreamingCapabilities("Spotify Connect (Web API)", controlsPlayback = true, canSeek = true, canSearch = true)
    private val _state = MutableStateFlow(StreamingState())
    override val state: StateFlow<StreamingState> = _state.asStateFlow()
    private val searchCache = TtlCache<String, List<SpotifyItem>>()
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fidelis-spotify").apply { isDaemon = true } }
    private var poller: ScheduledFuture<*>? = null
    @Volatile private var deviceId: String? = null

    /** Polls while the Spotify surface is in use; [stopPolling] when it is not. */
    @Synchronized fun startPolling() { if (poller == null) poller = exec.scheduleWithFixedDelay({ refresh() }, 0, pollMs, TimeUnit.MILLISECONDS) }
    @Synchronized fun stopPolling() { poller?.cancel(false); poller = null }

    private inline fun guarded(block: () -> Unit) {
        try { block(); _state.update { it.copy(error = null) } }
        catch (e: WebApiException) { _state.update { it.copy(error = describe(e)) } }
        catch (e: Exception) { _state.update { it.copy(error = e.message ?: e.javaClass.simpleName) } }
    }

    override fun refresh() = guarded {
        val s = api.playback()
        deviceId = s?.device?.id ?: deviceId
        _state.value = StreamingState(
            connected = true,
            playing = s?.is_playing == true,
            item = s?.item?.takeIf { it.type == "track" }?.let(SpotifyItem::from),
            positionMs = s?.progress_ms ?: 0,
            device = s?.device?.name,
        )
    }

    override fun play(uri: String) = guarded {
        val active = api.devices().let { ds -> ds.firstOrNull { it.is_active && !it.is_restricted } ?: pickDevice(ds.filter { !it.is_restricted }) }
            ?: throw IllegalStateException("No Spotify device found: open the Spotify app first")
        if (!active.is_active) active.id?.let { api.transfer(it, play = false) }
        deviceId = active.id
        api.play(active.id, listOf(uri))
        refresh()
    }

    override fun pause() = guarded { api.pause(deviceId); refresh() }
    override fun resume() = guarded { api.play(deviceId); refresh() }
    override fun seek(ms: Long) = guarded { api.seek(ms.coerceAtLeast(0), deviceId); refresh() }
    override fun next() = guarded { api.next(deviceId); refresh() }
    override fun previous() = guarded { api.previous(deviceId); refresh() }

    override fun pauseAndConfirm(timeoutMs: Long): Boolean {
        val before = runCatching { api.playback() }.getOrElse { return false }
        if (before == null || !before.is_playing) return true
        runCatching { api.pause(before.device?.id) }
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            // A successful read showing nothing playing (204 or is_playing=false) is the confirmation.
            val read = runCatching { api.playback() }
            if (read.isSuccess && read.getOrNull()?.is_playing != true) { refresh(); return true }
            Thread.sleep(confirmPollMs)
        }
        return false
    }

    private val trackCache = TtlCache<String, SpotifyItem>()

    /** Metadata for a track URI (cover art for the Now Playing card), cached in memory only. */
    fun item(uri: String): SpotifyItem? {
        trackCache.get(uri)?.let { return it }
        val id = uri.removePrefix("spotify:track:").takeIf { it != uri } ?: return null
        return runCatching { SpotifyItem.from(api.track(id)) }.getOrNull()?.also { trackCache.put(uri, it) }
    }

    /** Live search, cached in memory for a few minutes. */
    fun search(query: String): List<SpotifyItem> {
        val key = query.trim().lowercase()
        if (key.isEmpty()) return emptyList()
        searchCache.get(key)?.let { return it }
        return api.searchTracks(query.trim()).map(SpotifyItem::from).also { searchCache.put(key, it) }
    }

    override fun close() { stopPolling(); exec.shutdownNow(); searchCache.clear(); trackCache.clear() }

    companion object {
        fun describe(e: WebApiException): String = when {
            e.status == 401 -> "Spotify login expired: connect again"
            e.premiumRequired -> "Spotify Premium is required to control playback"
            e.status == 404 -> "No active Spotify device: open Spotify and try again"
            e.status == 429 -> "Spotify rate limit reached: try again shortly"
            else -> e.message ?: "Spotify error ${e.status}"
        }
    }
}
