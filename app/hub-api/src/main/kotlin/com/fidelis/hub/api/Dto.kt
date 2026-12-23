package com.fidelis.hub.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Hub API v1 wire types (docs/architecture.md, Hub API v1). */
const val API_VERSION = 1

val HubJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/** Token scopes. A device gets exactly the scopes it was paired with. */
object Scopes {
    const val LIBRARY_READ = "library:read"
    const val AUDIO_STREAM = "audio:stream"
    const val DOWNLOADS_READ = "downloads:read"
    const val DOWNLOADS_CREATE = "downloads:create"
    const val DOWNLOADS_CANCEL = "downloads:cancel"
    const val SYNC_READ = "sync:read"
    const val DEVICE_MANAGE = "device:manage"
    val ALL = setOf(LIBRARY_READ, AUDIO_STREAM, DOWNLOADS_READ, DOWNLOADS_CREATE, DOWNLOADS_CANCEL, SYNC_READ, DEVICE_MANAGE)
    /** What a phone gets by default: everything except managing other devices. */
    val PHONE = ALL - DEVICE_MANAGE
}

@Serializable data class Health(val status: String, val version: String, val apiVersion: Int = API_VERSION, val diskFreeBytes: Long? = null, val problems: List<String> = emptyList())

@Serializable data class PairRequest(val code: String, val deviceName: String)
@Serializable data class PairResponse(val deviceId: String, val token: String, val scopes: List<String>, val hubName: String)

@Serializable data class DeviceInfo(val id: String, val name: String, val scopes: List<String>, val createdAt: Long, val lastSeenAt: Long?, val revoked: Boolean)

@Serializable data class AudioFormat(val sampleRate: Int, val bitsPerSample: Int, val channels: Int)

@Serializable data class FileDto(
    val id: Long,
    val format: AudioFormat,
    val sizeBytes: Long,
    val durationMs: Long,
    val sha256: String? = null,
    val streaminfoMd5: String? = null,
    val containerValid: Boolean? = null,
    val suspiciousTranscode: String? = null,
    val sourceAuthenticity: String,
    val mastering: String? = null,
    val state: String,
    /** FLAC, WAV, AIFF or DSD (older hubs omit it: FLAC). */
    val codec: String = "FLAC",
    /** PENDING | VERIFIED | DAMAGED | NOT_APPLICABLE (older hubs omit it). */
    val verificationState: String? = null,
)

@Serializable data class TrackDto(
    val recordingId: Long,
    val title: String,
    val artist: String,
    val artistId: Long,
    val durationMs: Long? = null,
    val kind: String,
    val mbid: String? = null,
    val isrc: String? = null,
    val files: List<FileDto> = emptyList(),
)

@Serializable data class AlbumTrackDto(val disc: Int, val position: Int, val resolution: String, val track: TrackDto)
@Serializable data class AlbumDto(val id: Long, val title: String, val artist: String, val artistId: Long, val year: Int? = null, val mbid: String? = null, val tracks: List<AlbumTrackDto> = emptyList())
@Serializable data class ArtistDto(val id: Long, val name: String, val sortName: String, val mbid: String? = null)

/** GET /library: the whole catalog in one document (albums carry their tracks). */
@Serializable data class LibraryDto(val artists: List<ArtistDto>, val albums: List<AlbumDto>, val singles: List<TrackDto>, val cursor: Long)

@Serializable data class ChangeDto(val seq: Long, val entity: String, val id: Long, val op: String)
@Serializable data class ChangesDto(val changes: List<ChangeDto>, val cursor: Long, val more: Boolean)

/** GET /sync/snapshot: library + the cursor to continue from. */
@Serializable data class SnapshotDto(val library: LibraryDto, val cursor: Long)

// ---- downloads ----------------------------------------------------------------------------------

@Serializable data class DownloadRequest(
    val artist: String,
    val title: String,
    val album: String? = null,
    val durationMs: Long? = null,
    /** MusicBrainz recording id when the user picked one (identity never comes from Spotify data). */
    val mbRecordingId: String? = null,
)

@Serializable data class DownloadDto(
    val id: String,
    val state: String,
    val artist: String,
    val title: String,
    val album: String? = null,
    val error: String? = null,
    val attempts: Int = 0,
    val candidates: List<CandidateDto> = emptyList(),
    val createdAt: Long,
    val updatedAt: Long,
    /** Transfer progress while Downloading (absent from older hubs). */
    val bytes: Long = 0,
    val sizeBytes: Long? = null,
    /** Where the file comes from: "user · file name". */
    val source: String? = null,
    /** The authenticity inspection's short label once verified ("Verified 24-bit / 96 kHz", "Likely lossy source"). */
    val quality: String? = null,
    /** Which provider fetches it: "soulseek" or "torrent" (absent from older hubs). */
    val provider: String? = null,
    /** The claimed codec of the chosen file (FLAC, WAV, AIFF); the actual file decides after download. */
    val format: String? = null,
)

@Serializable data class CandidateDto(val id: String, val user: String, val filename: String, val sizeBytes: Long, val score: Double, val format: String? = null, val durationMs: Long? = null, val reasons: List<String> = emptyList())
@Serializable data class SelectCandidate(val candidateId: String)

@Serializable sealed interface HubEvent {
    @Serializable @SerialName("download") data class Download(val download: DownloadDto) : HubEvent
    @Serializable @SerialName("library") data class Library(val cursor: Long) : HubEvent
}

@Serializable data class ApiError(val error: String, val detail: String? = null)

// ---- local control pipe (desktop app ↔ service) ---------------------------------------------------

@Serializable data class PipeRequest(val id: Int, val method: String, val params: kotlinx.serialization.json.JsonObject? = null)
@Serializable data class PipeResponse(val id: Int, val result: kotlinx.serialization.json.JsonElement? = null, val error: String? = null)

@Serializable data class HubStatus(
    val name: String,
    val version: String,
    val port: Int,
    val certificateSha256: String,
    val addresses: List<String>,
    val library: LibraryStats,
    val devices: Int,
    val downloadsActive: Int,
    val acquisition: String,
    val problems: List<String>,
)
@Serializable data class LibraryStats(val files: Long, val problemFiles: Long, val recordings: Long, val releases: Long, val artists: Long, val bytes: Long)

@Serializable data class PairingCode(val code: String, val expiresAt: Long, val certificateSha256: String, val addresses: List<String>, val port: Int)

@Serializable data class PlaybackDeviceStatus(val sessionId: String?, val device: String?, val mode: String?, val verification: String?, val format: String?, val updatedAt: Long?)
@Serializable data class DesktopSession(val sessionId: String, val user: String, val pid: Long)

/**
 * Everything a phone needs to pair, in one pasteable link printed by `fidelis-hub pair`:
 * fidelis-pair:?code=…&fp=<cert SHA-256>&a=host:port,host:port
 * The certificate fingerprint is pinned: the phone trusts only that certificate.
 */
data class PairingLink(val code: String, val certificateSha256: String, val addresses: List<String>) {
    fun format(): String = "fidelis-pair:?code=" + enc(code) + "&fp=" + enc(certificateSha256) + "&a=" + enc(addresses.joinToString(","))

    companion object {
        private fun enc(s: String) = java.net.URLEncoder.encode(s, Charsets.UTF_8)
        fun parse(link: String): PairingLink? {
            val t = link.trim()
            if (!t.startsWith("fidelis-pair:")) return null
            val q = t.substringAfter('?', "").split('&').filter { '=' in it }.associate {
                it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
            }
            val code = q["code"]?.takeIf { it.isNotBlank() } ?: return null
            val fp = q["fp"]?.uppercase()?.takeIf { Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}").matches(it) } ?: return null
            val addrs = q["a"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (addrs.isEmpty()) return null
            return PairingLink(code, fp, addrs)
        }
    }
}
