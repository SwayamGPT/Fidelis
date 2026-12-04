package com.fidelis.hub.client

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.hub.api.FileDto
import com.fidelis.hub.api.TrackDto

enum class LocalSource { DEVICE_STORAGE, HUB_STREAM }

sealed interface Resolution {
    data class Local(val recordingId: Long, val fileId: Long, val source: LocalSource, val open: () -> ByteSource) : Resolution
    /**
     * Not in the library, and the user allowed Spotify for missing tracks. Carries a search the
     * user confirms: nothing is matched against or stored from Spotify, and nothing is spliced
     * into the local queue (Policy III.5 / III.7, decision 8).
     */
    data class Streaming(val provider: String, val query: String) : Resolution
    data class Unavailable(val reason: String) : Resolution
}

data class PlaybackPolicy(
    /** e.g. false on a metered (cellular) network. */
    val hubStreaming: Boolean = true,
    /** Offer Spotify for tracks with no playable copy. Off by default; the user opts in. */
    val spotifyFallback: Boolean = false,
)

/**
 * Architecture "Playback resolution": first that applies of (1) a valid device copy, (2) a valid
 * hub copy if the policy allows, (3) Spotify if allowed, (4) unavailable. Resolved at play time,
 * so a newly acquired or downloaded FLAC takes effect on the next play request.
 */
class PlaybackResolver(
    private val offline: OfflineStore,
    private val hub: () -> HubClient?,
    private val hubReachable: () -> Boolean,
) {
    fun resolve(t: TrackDto, policy: PlaybackPolicy): Resolution {
        val playable = t.files.filter { it.state == "OK" }.sortedWith(compareByDescending<FileDto> { it.format.bitsPerSample }.thenByDescending { it.format.sampleRate })
        for (f in playable) offline.valid(f)?.let { file -> return Resolution.Local(t.recordingId, f.id, LocalSource.DEVICE_STORAGE) { ChannelSource.open(file) } }
        val client = hub()
        val best = playable.firstOrNull()
        val reason = when {
            best == null -> "No verified copy of this recording"
            client == null -> "Not paired with a hub, and no copy on this device"
            !policy.hubStreaming -> "Hub streaming is off on this network, and no copy on this device"
            !hubReachable() -> "Hub unreachable, and no copy on this device"
            else -> return Resolution.Local(t.recordingId, best.id, LocalSource.HUB_STREAM) {
                HubStreamSource(best.sizeBytes, HubStreamSource.reader(client, best.id))
            }
        }
        if (policy.spotifyFallback) return Resolution.Streaming("spotify", "${t.artist} ${t.title}")
        return Resolution.Unavailable(reason)
    }
}
