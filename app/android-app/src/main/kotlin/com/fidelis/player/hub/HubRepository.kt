package com.fidelis.player.hub

import android.content.Context
import android.net.ConnectivityManager
import com.fidelis.codec.flac.ByteSource
import com.fidelis.hub.api.AlbumDto
import com.fidelis.hub.api.HubJson
import com.fidelis.hub.api.PairingLink
import com.fidelis.hub.api.TrackDto
import com.fidelis.hub.client.FileMirrorStore
import com.fidelis.hub.client.HubClient
import com.fidelis.hub.client.HubPairing
import com.fidelis.hub.client.OfflineStore
import com.fidelis.hub.client.PlaybackPolicy
import com.fidelis.hub.client.PlaybackResolver
import com.fidelis.hub.client.Resolution
import com.fidelis.hub.client.SyncClient
import com.fidelis.hub.client.asFetcher
import com.fidelis.hub.client.asSyncSource
import com.fidelis.playback.QueueItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

data class HubScreenState(
    val paired: HubPairing? = null,
    val albums: List<AlbumDto> = emptyList(),
    val singles: List<TrackDto> = emptyList(),
    val lastSync: Long? = null,
    val reachable: Boolean? = null,
    val busy: String? = null,
    val message: String? = null,
    /** fileId -> offline copy present */
    val offline: Set<Long> = emptySet(),
    val pinned: Set<Long> = emptySet(),
    val offlineBytes: Long = 0,
    val streamOnMetered: Boolean = false,
    val spotifyFallback: Boolean = false,
    /** The hub's acquisition queue; null until fetched (or when the hub is unreachable). */
    val downloads: List<com.fidelis.hub.api.DownloadDto>? = null,
)

/** Resolution refused playback: the engine reports it and moves on (nothing is spliced in). */
class NotPlayableHere(message: String) : Exception(message)

/**
 * The phone's view of the hub: pairing (pinned certificate), the synced catalog, offline copies,
 * and play-time resolution (device copy → hub stream if the network policy allows → Spotify only
 * as an explicit offer → unavailable). Works offline from the last mirror and pinned copies.
 */
class HubRepository(private val ctx: Context) {
    private val dir = File(ctx.filesDir, "hub").apply { mkdirs() }
    private val pairingFile = File(dir, "pairing.json")
    private val prefs = ctx.getSharedPreferences("hub", Context.MODE_PRIVATE)
    private val mirror = FileMirrorStore(File(dir, "mirror.json"))
    val offline = OfflineStore(File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "offline")).also { it.reconcile() }
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-hub").apply { isDaemon = true } }
    private val downloads = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-hub-download").apply { isDaemon = true } }
    @Volatile private var client: HubClient? = null
    @Volatile private var reachable = false

    private val _ui = MutableStateFlow(HubScreenState())
    val ui: StateFlow<HubScreenState> = _ui.asStateFlow()

    private val resolver = PlaybackResolver(offline, { client }, { reachable })

    init {
        loadPairing()?.let { client = HubClient(it) }
        _ui.update { it.copy(paired = loadPairing(), streamOnMetered = prefs.getBoolean("streamOnMetered", false), spotifyFallback = prefs.getBoolean("spotifyFallback", false)) }
        publishMirror(); publishOffline()
    }

    private fun loadPairing(): HubPairing? =
        if (pairingFile.isFile) runCatching { HubJson.decodeFromString(HubPairing.serializer(), pairingFile.readText()) }.getOrNull() else null

    private fun savePairing(p: HubPairing) {
        val tmp = File(dir, "pairing.json.tmp")
        tmp.writeText(HubJson.encodeToString(HubPairing.serializer(), p))
        Files.move(tmp.toPath(), pairingFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun publishMirror() {
        val m = mirror.load()
        _ui.update { it.copy(albums = m?.library?.albums.orEmpty(), singles = m?.library?.singles.orEmpty(), lastSync = m?.syncedAt) }
    }

    private fun publishOffline() {
        val c = offline.copies()
        _ui.update { it.copy(offline = c.map { x -> x.fileId }.toSet(), pinned = c.filter { x -> x.pinned }.map { x -> x.fileId }.toSet(), offlineBytes = offline.bytesUsed()) }
    }

    fun pair(linkText: String) = exec.execute {
        val link = PairingLink.parse(linkText)
        if (link == null) { _ui.update { it.copy(message = "That is not a Fidelis pairing link (run `fidelis-hub pair` on the PC)") }; return@execute }
        _ui.update { it.copy(busy = "Pairing…", message = null) }
        val r = runCatching { HubClient.pair(link, android.os.Build.MODEL ?: "Android") }
        r.onSuccess { p -> savePairing(p); client = HubClient(p); _ui.update { it.copy(paired = p, busy = null) }; syncNow() }
            .onFailure { e -> _ui.update { it.copy(busy = null, message = "Pairing failed: ${e.message}") } }
    }

    fun unpair() = exec.execute {
        pairingFile.delete(); client = null; reachable = false
        _ui.update { it.copy(paired = null, reachable = null) }
    }

    fun syncNow() = exec.execute {
        val c = client ?: return@execute
        _ui.update { it.copy(busy = "Syncing…") }
        val r = runCatching { SyncClient(c.asSyncSource(), mirror).sync() }
        reachable = r.isSuccess
        publishMirror()
        _ui.update { it.copy(busy = null, reachable = r.isSuccess,
            message = r.exceptionOrNull()?.let { e -> if (e is javax.net.ssl.SSLException) "The hub's certificate changed: pair again if you reinstalled the hub" else "Hub offline: playing from this phone (${e.message})" }
) }
    }

    fun setStreamOnMetered(v: Boolean) { prefs.edit().putBoolean("streamOnMetered", v).apply(); _ui.update { it.copy(streamOnMetered = v) } }
    fun setSpotifyFallback(v: Boolean) { prefs.edit().putBoolean("spotifyFallback", v).apply(); _ui.update { it.copy(spotifyFallback = v) } }

    private fun policy(): PlaybackPolicy {
        val metered = ctx.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true
        return PlaybackPolicy(hubStreaming = !metered || _ui.value.streamOnMetered, spotifyFallback = _ui.value.spotifyFallback)
    }

    /** Resolved when the engine opens the track, so a copy that appeared meanwhile is used. */
    fun queueItem(t: TrackDto, album: String): QueueItem = QueueItem("hub:${t.recordingId}", t.title, t.artist, album) { open(t) }

    private fun open(t: TrackDto): ByteSource = when (val r = resolver.resolve(t, policy())) {
        is Resolution.Local -> r.open()
        is Resolution.Streaming -> throw NotPlayableHere("Not in your library. Search Spotify for “${r.query}” to play it there.")
        is Resolution.Unavailable -> throw NotPlayableHere(r.reason)
    }

    /** Downloads the album's best files and pins them (kept until unpinned). */
    fun pinAlbum(a: AlbumDto, pin: Boolean) {
        val files = a.tracks.mapNotNull { at -> at.track.files.filter { it.state == "OK" }.maxByOrNull { it.format.bitsPerSample * 1_000_000 + it.format.sampleRate } }
        if (!pin) { files.forEach { offline.setPinned(it.id, false) }; publishOffline(); return }
        val c = client ?: return
        downloads.execute {
            files.forEachIndexed { i, f ->
                _ui.update { it.copy(busy = "Downloading ${a.title} (${i + 1}/${files.size})") }
                runCatching { offline.download(f, c.asFetcher(), pinned = true) }
                    .onFailure { e -> _ui.update { it.copy(message = "Download failed: ${e.message}") } }
                publishOffline()
            }
            _ui.update { it.copy(busy = null) }
        }
    }

    // ---- acquisition: the phone asks, the hub searches, verifies and imports ---------------------
    fun refreshDownloads() = exec.execute {
        val c = client ?: return@execute
        runCatching { c.downloads() }.onSuccess { l -> _ui.update { it.copy(downloads = l) } }
            .onFailure { e -> _ui.update { it.copy(downloads = null, message = "Hub: ${e.message}") } }
    }

    private fun downloadAction(block: (HubClient) -> Unit) = exec.execute {
        val c = client ?: return@execute
        runCatching { block(c) }.onFailure { e -> _ui.update { it.copy(message = e.message) } }
            .onSuccess { _ui.update { it.copy(message = null) } }
        runCatching { c.downloads() }.onSuccess { l -> _ui.update { it.copy(downloads = l) } }
    }

    fun requestDownload(artist: String, title: String, album: String?) = downloadAction {
        it.requestDownload(com.fidelis.hub.api.DownloadRequest(artist.trim(), title.trim(), album?.trim()?.ifBlank { null }))
    }
    fun selectCandidate(downloadId: String, candidateId: String) = downloadAction { it.selectCandidate(downloadId, candidateId) }
    fun cancelDownload(downloadId: String) = downloadAction { it.cancelDownload(downloadId) }

    fun close() { exec.shutdownNow(); downloads.shutdownNow() }
}
